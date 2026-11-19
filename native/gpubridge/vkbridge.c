/*
 * DeskDroid GPU bridge (libdd_vkbridge.so): sits between Zink (Mesa's
 * OpenGL-on-Vulkan driver, in the GPU server) and the phone's own Vulkan
 * driver, and smooths over what that driver gets wrong or lacks, the way
 * DXVK and Proton carry per-driver workarounds.
 *
 * Zink loads it instead of the system loader (ZINK_VULKAN_LIB, Mesa patch
 * 0002). It opens the real loader ($DD_VK_REAL, default libvulkan.so) and
 * hands Zink the real functions except for a few it wraps:
 *
 *   - what the driver says it supports (features, extensions, formats) is
 *     filtered through the GPU quirks file, so Zink takes its fallback path
 *     for anything listed there instead of hitting a driver bug;
 *   - failures that otherwise vanish inside Zink (a pipeline the driver's
 *     compiler refused, a lost device, an out-of-memory submit) are logged
 *     with the GPU's name, once each, as "[gpubridge]" lines in the app log.
 *
 * Quirks file ($DD_GPU_QUIRKS, ':'-separated, later files add to earlier):
 *
 *   [PowerVR]                     a section; its lines apply when it matches
 *   match-vendor = 0x1010         PCI vendor id (PowerVR 0x1010, Adreno 0x5143, Mali 0x13b5)
 *   match-name = PowerVR          or a piece of the device name (any case)
 *   hide-extension = VK_EXT_foo   Zink never sees this device extension
 *   disable-feature = wideLines   a VkPhysicalDeviceFeatures member, reported off
 *   disable-format = 131          a VkFormat number (or a name below): no support
 *   env = NAME=value              read by the app for the server's environment, ignored here
 *
 * A section named [*] always matches. Unknown keys are ignored, so older
 * builds read newer files.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <vulkan/vulkan.h>

#define EXPORT __attribute__((visibility("default")))
#define MAX_RULES 256

/* ---------------------------------------------------------------- log */

static void blog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void blog(const char *fmt, ...)
{
    char line[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    /* The server's stdout and stderr go to the app's log (NativeDesk.kt). */
    fprintf(stderr, "[gpubridge] %s\n", line);
}

/* Logs a message once per distinct key (a call and its result). */
static int once(const char *key)
{
    static char seen[64][96];
    static int n;
    static pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER;
    int first = 1;
    pthread_mutex_lock(&m);
    for (int i = 0; i < n; i++)
        if (!strcmp(seen[i], key)) { first = 0; break; }
    if (first && n < 64)
        snprintf(seen[n++], sizeof seen[0], "%s", key);
    pthread_mutex_unlock(&m);
    return first;
}

/* ------------------------------------------------------------- quirks */

enum { R_HIDE_EXT, R_FEATURE, R_FORMAT };

struct rule {
    char section[64];
    int kind;
    char text[128];   /* extension or feature name */
    int number;       /* format */
};

struct section {
    char name[64];
    unsigned vendor;  /* 0: any */
    char match[64];   /* "": any */
};

static struct rule rules[MAX_RULES];
static int nrules;
static struct section sections[64];
static int nsections;

/* VkPhysicalDeviceFeatures, member names in declaration order (all VkBool32). */
static const char *const feature_names[] = {
    "robustBufferAccess", "fullDrawIndexUint32", "imageCubeArray", "independentBlend",
    "geometryShader", "tessellationShader", "sampleRateShading", "dualSrcBlend", "logicOp",
    "multiDrawIndirect", "drawIndirectFirstInstance", "depthClamp", "depthBiasClamp",
    "fillModeNonSolid", "depthBounds", "wideLines", "largePoints", "alphaToOne",
    "multiViewport", "samplerAnisotropy", "textureCompressionETC2",
    "textureCompressionASTC_LDR", "textureCompressionBC", "occlusionQueryPrecise",
    "pipelineStatisticsQuery", "vertexPipelineStoresAndAtomics",
    "fragmentStoresAndAtomics", "shaderTessellationAndGeometryPointSize",
    "shaderImageGatherExtended", "shaderStorageImageExtendedFormats",
    "shaderStorageImageMultisample", "shaderStorageImageReadWithoutFormat",
    "shaderStorageImageWriteWithoutFormat", "shaderUniformBufferArrayDynamicIndexing",
    "shaderSampledImageArrayDynamicIndexing", "shaderStorageBufferArrayDynamicIndexing",
    "shaderStorageImageArrayDynamicIndexing", "shaderClipDistance", "shaderCullDistance",
    "shaderFloat64", "shaderInt64", "shaderInt16", "shaderResourceResidency",
    "shaderResourceMinLod", "sparseBinding", "sparseResidencyBuffer",
    "sparseResidencyImage2D", "sparseResidencyImage3D", "sparseResidency2Samples",
    "sparseResidency4Samples", "sparseResidency8Samples", "sparseResidency16Samples",
    "sparseResidencyAliased", "variableMultisampleRate", "inheritedQueries",
};
_Static_assert(sizeof feature_names / sizeof *feature_names ==
               sizeof(VkPhysicalDeviceFeatures) / sizeof(VkBool32), "feature list");

/* Format names a quirks file is likely to need; any other by number. */
static const struct { const char *name; int value; } format_names[] = {
    { "R16_UNORM", 70 }, { "R16_SNORM", 71 }, { "R16G16_UNORM", 77 }, { "R16G16_SNORM", 78 },
    { "R16G16B16_UNORM", 84 }, { "R16G16B16A16_UNORM", 91 }, { "R16G16B16A16_SNORM", 92 },
    { "R8G8B8_UNORM", 23 }, { "B8G8R8_UNORM", 30 }, { "R16G16B16_SFLOAT", 90 },
    { "R32G32B32_SFLOAT", 106 }, { "R64_SFLOAT", 112 },
    { "A2R10G10B10_UNORM_PACK32", 58 }, { "A2B10G10R10_UNORM_PACK32", 64 },
    { "B10G11R11_UFLOAT_PACK32", 122 }, { "E5B9G9R9_UFLOAT_PACK32", 123 },
    { "D16_UNORM_S8_UINT", 128 }, { "D24_UNORM_S8_UINT", 129 }, { "D32_SFLOAT_S8_UINT", 130 },
    { "X8_D24_UNORM_PACK32", 125 },
    { "BC1_RGB_UNORM_BLOCK", 131 }, { "BC1_RGBA_UNORM_BLOCK", 133 }, { "BC2_UNORM_BLOCK", 135 },
    { "BC3_UNORM_BLOCK", 137 }, { "BC4_UNORM_BLOCK", 139 }, { "BC5_UNORM_BLOCK", 141 },
    { "BC6H_UFLOAT_BLOCK", 143 }, { "BC7_UNORM_BLOCK", 145 },
};

static char *trim(char *s)
{
    while (isspace((unsigned char)*s)) s++;
    char *e = s + strlen(s);
    while (e > s && isspace((unsigned char)e[-1])) *--e = 0;
    return s;
}

static int parse_format(const char *v)
{
    if (isdigit((unsigned char)*v)) return atoi(v);
    if (!strncasecmp(v, "VK_FORMAT_", 10)) v += 10;
    for (size_t i = 0; i < sizeof format_names / sizeof *format_names; i++)
        if (!strcasecmp(v, format_names[i].name)) return format_names[i].value;
    return -1;
}

static struct section *find_section(const char *name)
{
    for (int i = 0; i < nsections; i++)
        if (!strcmp(sections[i].name, name)) return &sections[i];
    if (nsections == 64) return NULL;
    struct section *s = &sections[nsections++];
    memset(s, 0, sizeof *s);
    snprintf(s->name, sizeof s->name, "%s", name);
    return s;
}

static void load_file(const char *path)
{
    FILE *f = fopen(path, "r");
    if (!f) return;
    char line[512], cur[64] = "";
    int lines = 0;
    while (fgets(line, sizeof line, f)) {
        char *hash = strchr(line, '#');
        if (hash) *hash = 0;
        char *l = trim(line);
        if (!*l) continue;
        if (*l == '[') {
            char *end = strchr(l, ']');
            if (!end) continue;
            *end = 0;
            snprintf(cur, sizeof cur, "%s", trim(l + 1));
            find_section(cur);
            continue;
        }
        char *eq = strchr(l, '=');
        if (!eq || !*cur) continue;
        *eq = 0;
        char *k = trim(l), *v = trim(eq + 1);
        struct section *s = find_section(cur);
        if (!s) continue;
        if (!strcmp(k, "match-vendor")) {
            s->vendor = (unsigned)strtoul(v, NULL, 0);
        } else if (!strcmp(k, "match-name")) {
            snprintf(s->match, sizeof s->match, "%s", v);
        } else if (nrules < MAX_RULES &&
                   (!strcmp(k, "hide-extension") || !strcmp(k, "disable-feature") || !strcmp(k, "disable-format"))) {
            struct rule *r = &rules[nrules];
            memset(r, 0, sizeof *r);
            snprintf(r->section, sizeof r->section, "%s", cur);
            snprintf(r->text, sizeof r->text, "%s", v);
            if (!strcmp(k, "hide-extension")) r->kind = R_HIDE_EXT;
            else if (!strcmp(k, "disable-feature")) r->kind = R_FEATURE;
            else {
                r->kind = R_FORMAT;
                r->number = parse_format(v);
                if (r->number < 0) { blog("quirks: unknown format %s", v); continue; }
            }
            nrules++;
            lines++;
        }
    }
    fclose(f);
    blog("quirks: %d rules from %s", lines, path);
}

/* Which sections apply, decided once the device's name and vendor are known. */
static int section_on[64];
static int profile_ready;
static pthread_mutex_t profile_lock = PTHREAD_MUTEX_INITIALIZER;

static int contains_nocase(const char *hay, const char *needle)
{
    size_t n = strlen(needle);
    for (; *hay; hay++)
        if (!strncasecmp(hay, needle, n)) return 1;
    return 0;
}

static void choose_profile(const VkPhysicalDeviceProperties *p)
{
    pthread_mutex_lock(&profile_lock);
    if (!profile_ready) {
        char on[256] = "";
        for (int i = 0; i < nsections; i++) {
            struct section *s = &sections[i];
            int match = !strcmp(s->name, "*") ||
                        (s->vendor && s->vendor == p->vendorID) ||
                        (*s->match && contains_nocase(p->deviceName, s->match));
            if (getenv("DD_GPU_QUIRKS_FORCE") && contains_nocase(getenv("DD_GPU_QUIRKS_FORCE"), s->name))
                match = 1;
            section_on[i] = match;
            if (match) {
                strncat(on, on[0] ? ", " : "", sizeof on - strlen(on) - 1);
                strncat(on, s->name, sizeof on - strlen(on) - 1);
            }
        }
        blog("%s (vendor 0x%04x, Vulkan %u.%u, driver 0x%x): quirks %s", p->deviceName, p->vendorID,
             VK_API_VERSION_MAJOR(p->apiVersion), VK_API_VERSION_MINOR(p->apiVersion),
             p->driverVersion, on[0] ? on : "none");
        profile_ready = 1;
    }
    pthread_mutex_unlock(&profile_lock);
}

static int rule_on(const struct rule *r)
{
    if (!profile_ready) return 0;
    for (int i = 0; i < nsections; i++)
        if (section_on[i] && !strcmp(sections[i].name, r->section)) return 1;
    return 0;
}

static int hidden_extension(const char *name)
{
    for (int i = 0; i < nrules; i++)
        if (rules[i].kind == R_HIDE_EXT && rule_on(&rules[i]) && !strcmp(rules[i].text, name)) return 1;
    return 0;
}

static int disabled_format(VkFormat f)
{
    for (int i = 0; i < nrules; i++)
        if (rules[i].kind == R_FORMAT && rule_on(&rules[i]) && rules[i].number == (int)f) return 1;
    return 0;
}

static void apply_features(VkPhysicalDeviceFeatures *f)
{
    VkBool32 *b = (VkBool32 *)f;
    for (int i = 0; i < nrules; i++) {
        if (rules[i].kind != R_FEATURE || !rule_on(&rules[i])) continue;
        for (size_t j = 0; j < sizeof feature_names / sizeof *feature_names; j++)
            if (!strcmp(feature_names[j], rules[i].text)) b[j] = VK_FALSE;
    }
}

/* ------------------------------------------------------- real loader */

static void *real_lib;
static PFN_vkGetInstanceProcAddr real_gipa;

static void init(void)
{
    const char *path = getenv("DD_VK_REAL");
    if (!path || !*path) path = "libvulkan.so";
    real_lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!real_lib) { blog("couldn't open %s: %s", path, dlerror()); return; }
    real_gipa = (PFN_vkGetInstanceProcAddr)dlsym(real_lib, "vkGetInstanceProcAddr");
    const char *q = getenv("DD_GPU_QUIRKS");
    if (q) {
        char *copy = strdup(q), *save = NULL;
        for (char *p = strtok_r(copy, ":", &save); p; p = strtok_r(NULL, ":", &save)) load_file(p);
        free(copy);
    }
}

static pthread_once_t init_once = PTHREAD_ONCE_INIT;

/* Real functions the wrappers call, filled as Zink asks for them. One
 * instance and device at a time is all the GPU server makes. */
static PFN_vkGetDeviceProcAddr real_gdpa;
static PFN_vkGetPhysicalDeviceProperties real_props;
static PFN_vkGetPhysicalDeviceProperties2 real_props2;
static PFN_vkGetPhysicalDeviceFeatures real_feat;
static PFN_vkGetPhysicalDeviceFeatures2 real_feat2;
static PFN_vkEnumerateDeviceExtensionProperties real_enum_ext;
static PFN_vkGetPhysicalDeviceFormatProperties real_fmt;
static PFN_vkGetPhysicalDeviceFormatProperties2 real_fmt2;
static PFN_vkGetPhysicalDeviceImageFormatProperties real_ifmt;
static PFN_vkGetPhysicalDeviceImageFormatProperties2 real_ifmt2;
static PFN_vkCreateDevice real_create_device;
static PFN_vkCreateGraphicsPipelines real_gfx_pipe;
static PFN_vkCreateComputePipelines real_cs_pipe;
static PFN_vkQueueSubmit real_submit;
static PFN_vkQueueSubmit2 real_submit2;
static PFN_vkAllocateMemory real_alloc;

static char device_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE] = "GPU";

static void learn(VkPhysicalDevice pd)
{
    if (profile_ready || !real_props) return;
    VkPhysicalDeviceProperties p;
    real_props(pd, &p);
    snprintf(device_name, sizeof device_name, "%s", p.deviceName);
    choose_profile(&p);
}

/* ---------------------------------------------------------- wrappers */

static VKAPI_ATTR void VKAPI_CALL w_props(VkPhysicalDevice pd, VkPhysicalDeviceProperties *p)
{
    real_props(pd, p);
    learn(pd);
}

static VKAPI_ATTR void VKAPI_CALL w_props2(VkPhysicalDevice pd, VkPhysicalDeviceProperties2 *p)
{
    real_props2(pd, p);
    learn(pd);
}

static VKAPI_ATTR void VKAPI_CALL w_feat(VkPhysicalDevice pd, VkPhysicalDeviceFeatures *f)
{
    learn(pd);
    real_feat(pd, f);
    apply_features(f);
}

static VKAPI_ATTR void VKAPI_CALL w_feat2(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *f)
{
    learn(pd);
    real_feat2(pd, f);
    apply_features(&f->features);
}

static VKAPI_ATTR VkResult VKAPI_CALL w_enum_ext(VkPhysicalDevice pd, const char *layer,
                                                 uint32_t *count, VkExtensionProperties *out)
{
    learn(pd);
    if (layer) return real_enum_ext(pd, layer, count, out);
    uint32_t n = 0;
    VkResult r = real_enum_ext(pd, NULL, &n, NULL);
    if (r != VK_SUCCESS) return r;
    VkExtensionProperties *all = calloc(n ? n : 1, sizeof *all);
    if (!all) return VK_ERROR_OUT_OF_HOST_MEMORY;
    r = real_enum_ext(pd, NULL, &n, all);
    if (r < 0) { free(all); return r; }
    uint32_t kept = 0;
    for (uint32_t i = 0; i < n; i++) {
        if (hidden_extension(all[i].extensionName)) {
            char key[96];
            snprintf(key, sizeof key, "hide %s", all[i].extensionName);
            if (once(key)) blog("hiding %s from Zink (quirks file)", all[i].extensionName);
            continue;
        }
        all[kept++] = all[i];
    }
    if (!out) {
        *count = kept;
        free(all);
        return VK_SUCCESS;
    }
    uint32_t give = *count < kept ? *count : kept;
    memcpy(out, all, give * sizeof *out);
    *count = give;
    free(all);
    return give < kept ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL w_fmt(VkPhysicalDevice pd, VkFormat f, VkFormatProperties *p)
{
    learn(pd);
    real_fmt(pd, f, p);
    if (disabled_format(f)) memset(p, 0, sizeof *p);
}

static VKAPI_ATTR void VKAPI_CALL w_fmt2(VkPhysicalDevice pd, VkFormat f, VkFormatProperties2 *p)
{
    learn(pd);
    real_fmt2(pd, f, p);
    if (!disabled_format(f)) return;
    memset(&p->formatProperties, 0, sizeof p->formatProperties);
    /* Zink reads the features from VkFormatProperties3 when it's chained
     * (build 1125: BC textures still looked supported, image creation then
     * failed and SuperTuxKart's race crashed the server), and modifier lists
     * would offer the format too. */
    for (VkBaseOutStructure *n = (VkBaseOutStructure *)p->pNext; n; n = n->pNext) {
        if (n->sType == VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3) {
            VkFormatProperties3 *p3 = (VkFormatProperties3 *)n;
            p3->linearTilingFeatures = p3->optimalTilingFeatures = p3->bufferFeatures = 0;
        } else if (n->sType == VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT) {
            ((VkDrmFormatModifierPropertiesListEXT *)n)->drmFormatModifierCount = 0;
        } else if (n->sType == VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_2_EXT) {
            ((VkDrmFormatModifierPropertiesList2EXT *)n)->drmFormatModifierCount = 0;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL w_ifmt(VkPhysicalDevice pd, VkFormat f, VkImageType t, VkImageTiling til,
                                             VkImageUsageFlags u, VkImageCreateFlags fl, VkImageFormatProperties *p)
{
    learn(pd);
    if (disabled_format(f)) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    return real_ifmt(pd, f, t, til, u, fl, p);
}

static VKAPI_ATTR VkResult VKAPI_CALL w_ifmt2(VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *i,
                                              VkImageFormatProperties2 *p)
{
    learn(pd);
    if (disabled_format(i->format)) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    return real_ifmt2(pd, i, p);
}

static const char *result_name(VkResult r)
{
    switch (r) {
    case VK_ERROR_OUT_OF_HOST_MEMORY: return "out of host memory";
    case VK_ERROR_OUT_OF_DEVICE_MEMORY: return "out of GPU memory";
    case VK_ERROR_INITIALIZATION_FAILED: return "initialization failed";
    case VK_ERROR_DEVICE_LOST: return "device lost (the GPU driver reset or crashed)";
    case VK_ERROR_FEATURE_NOT_PRESENT: return "feature not present";
    case VK_ERROR_EXTENSION_NOT_PRESENT: return "extension not present";
    case VK_ERROR_TOO_MANY_OBJECTS: return "too many objects";
    case VK_ERROR_FORMAT_NOT_SUPPORTED: return "format not supported";
    case VK_ERROR_UNKNOWN: return "unknown error";
    default: return "error";
    }
}

static void report(const char *what, VkResult r)
{
    char key[96];
    snprintf(key, sizeof key, "%s %d", what, r);
    if (once(key)) blog("%s on %s failed: %s (%d). Later failures like it aren't logged.", what, device_name, result_name(r), r);
}

static VkInstance last_instance;

/* What the driver offers, for Save log's GPU section ($DD_GPU_REPORT): the
 * device, the extensions Zink was given, and which formats it can sample,
 * draw to and blend, so a GPU's real format support is on record. */
static void write_report(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci, VkResult r)
{
    const char *path = getenv("DD_GPU_REPORT");
    if (!path || !*path || !real_props || !last_instance) return;
    FILE *f = fopen(path, "w");
    if (!f) return;
    VkPhysicalDeviceProperties p;
    real_props(pd, &p);
    fprintf(f, "Vulkan device: %s, vendor 0x%04x, device 0x%04x, Vulkan %u.%u.%u, driver 0x%x\n", p.deviceName,
            p.vendorID, p.deviceID, VK_API_VERSION_MAJOR(p.apiVersion), VK_API_VERSION_MINOR(p.apiVersion),
            VK_API_VERSION_PATCH(p.apiVersion), p.driverVersion);
    fprintf(f, "Zink's device: %s, %u extensions enabled\n", r == VK_SUCCESS ? "created" : result_name(r),
            ci->enabledExtensionCount);
    int hidden = 0;
    for (int i = 0; i < nrules; i++) {
        if (!rule_on(&rules[i])) continue;
        fprintf(f, "%s quirk [%s]: %s\n", rules[i].kind == R_HIDE_EXT ? "hide-extension" :
                rules[i].kind == R_FEATURE ? "disable-feature" : "disable-format", rules[i].section, rules[i].text);
        hidden++;
    }
    if (!hidden) fprintf(f, "Quirks applied: none\n");
    PFN_vkGetPhysicalDeviceFormatProperties fmt = real_fmt ? real_fmt :
        (PFN_vkGetPhysicalDeviceFormatProperties)real_gipa(last_instance, "vkGetPhysicalDeviceFormatProperties");
    if (fmt) {
        fprintf(f, "Formats (s = sampled, f = filtered, c = colour target, b = blend, d = depth, x = storage):\n");
        int col = 0;
        for (int v = 1; v <= 184; v++) { /* VK_FORMAT_R4G4_UNORM_PACK8 .. ASTC_12x12_SRGB */
            VkFormatProperties fp;
            fmt(pd, (VkFormat)v, &fp);
            VkFormatFeatureFlags o = fp.optimalTilingFeatures;
            char flags[8], *q = flags;
            if (o & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) *q++ = 's';
            if (o & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) *q++ = 'f';
            if (o & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT) *q++ = 'c';
            if (o & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT) *q++ = 'b';
            if (o & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) *q++ = 'd';
            if (o & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) *q++ = 'x';
            *q = 0;
            if (disabled_format((VkFormat)v)) snprintf(flags, sizeof flags, "off");
            fprintf(f, "%4d:%-6s%s", v, flags[0] ? flags : "-", ++col % 8 ? " " : "\n");
        }
        fprintf(f, "\n");
    }
    fclose(f);
}

static VKAPI_ATTR VkResult VKAPI_CALL w_create_device(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci,
                                                      const VkAllocationCallbacks *a, VkDevice *d)
{
    learn(pd);
    VkResult r = real_create_device(pd, ci, a, d);
    if (r != VK_SUCCESS) report("vkCreateDevice", r);
    static int reported;
    if (!reported) { reported = 1; write_report(pd, ci, r); }
    return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL w_gfx_pipe(VkDevice d, VkPipelineCache c, uint32_t n,
                                                 const VkGraphicsPipelineCreateInfo *ci,
                                                 const VkAllocationCallbacks *a, VkPipeline *p)
{
    VkResult r = real_gfx_pipe(d, c, n, ci, a, p);
    if (r < 0) report("compiling a graphics pipeline (shader)", r);
    return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL w_cs_pipe(VkDevice d, VkPipelineCache c, uint32_t n,
                                                const VkComputePipelineCreateInfo *ci,
                                                const VkAllocationCallbacks *a, VkPipeline *p)
{
    VkResult r = real_cs_pipe(d, c, n, ci, a, p);
    if (r < 0) report("compiling a compute pipeline (shader)", r);
    return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL w_submit(VkQueue q, uint32_t n, const VkSubmitInfo *s, VkFence f)
{
    VkResult r = real_submit(q, n, s, f);
    if (r < 0) report("vkQueueSubmit", r);
    return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL w_submit2(VkQueue q, uint32_t n, const VkSubmitInfo2 *s, VkFence f)
{
    VkResult r = real_submit2(q, n, s, f);
    if (r < 0) report("vkQueueSubmit2", r);
    return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL w_alloc(VkDevice d, const VkMemoryAllocateInfo *i,
                                              const VkAllocationCallbacks *a, VkDeviceMemory *m)
{
    VkResult r = real_alloc(d, i, a, m);
    if (r < 0) report("vkAllocateMemory", r);
    return r;
}

/* --------------------------------------------------------- dispatch */

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL w_gdpa(VkDevice d, const char *name);

#define WRAP(fn, slot, wrapper)                                         \
    if (!strcmp(name, fn) || !strcmp(name, fn "KHR")) {                 \
        if (!real) return NULL;                                         \
        slot = (__typeof__(slot))real;                                  \
        return (PFN_vkVoidFunction)wrapper;                             \
    }

static PFN_vkVoidFunction wrap_device(const char *name, PFN_vkVoidFunction real)
{
    WRAP("vkCreateGraphicsPipelines", real_gfx_pipe, w_gfx_pipe);
    WRAP("vkCreateComputePipelines", real_cs_pipe, w_cs_pipe);
    WRAP("vkQueueSubmit", real_submit, w_submit);
    WRAP("vkQueueSubmit2", real_submit2, w_submit2);
    WRAP("vkAllocateMemory", real_alloc, w_alloc);
    return real;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL w_gdpa(VkDevice d, const char *name)
{
    if (!real_gdpa) return NULL;
    if (!strcmp(name, "vkGetDeviceProcAddr")) return (PFN_vkVoidFunction)w_gdpa;
    return wrap_device(name, real_gdpa(d, name));
}

EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance inst, const char *name)
{
    pthread_once(&init_once, init);
    if (!real_gipa || !name) return NULL;
    if (!strcmp(name, "vkGetInstanceProcAddr")) return (PFN_vkVoidFunction)vkGetInstanceProcAddr;
    PFN_vkVoidFunction real = real_gipa(inst, name);
    if (!strcmp(name, "vkGetDeviceProcAddr")) {
        if (!real) return NULL;
        real_gdpa = (PFN_vkGetDeviceProcAddr)real;
        return (PFN_vkVoidFunction)w_gdpa;
    }
    if (inst) {
        last_instance = inst;
        /* learn() needs the plain properties call even when Zink only asks for 2. */
        if (!real_props) real_props = (PFN_vkGetPhysicalDeviceProperties)real_gipa(inst, "vkGetPhysicalDeviceProperties");
    }
    WRAP("vkGetPhysicalDeviceProperties", real_props, w_props);
    WRAP("vkGetPhysicalDeviceProperties2", real_props2, w_props2);
    WRAP("vkGetPhysicalDeviceFeatures", real_feat, w_feat);
    WRAP("vkGetPhysicalDeviceFeatures2", real_feat2, w_feat2);
    WRAP("vkEnumerateDeviceExtensionProperties", real_enum_ext, w_enum_ext);
    WRAP("vkGetPhysicalDeviceFormatProperties", real_fmt, w_fmt);
    WRAP("vkGetPhysicalDeviceFormatProperties2", real_fmt2, w_fmt2);
    WRAP("vkGetPhysicalDeviceImageFormatProperties", real_ifmt, w_ifmt);
    WRAP("vkGetPhysicalDeviceImageFormatProperties2", real_ifmt2, w_ifmt2);
    WRAP("vkCreateDevice", real_create_device, w_create_device);
    return wrap_device(name, real);
}

EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice d, const char *name)
{
    pthread_once(&init_once, init);
    if (!real_gdpa && real_lib) real_gdpa = (PFN_vkGetDeviceProcAddr)dlsym(real_lib, "vkGetDeviceProcAddr");
    return w_gdpa(d, name);
}
