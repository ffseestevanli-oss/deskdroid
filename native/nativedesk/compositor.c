/*
 * nativedesk compositor: the test bed for a native DeskDroid desktop (no proot,
 * no Linux libc, no GPU forwarding). Loaded into the app by NativeDesk.kt as
 * libnativedesk.so.
 *
 * Draws app windows into the activity's Surface with the phone's own EGL/GLES
 * driver. Apps (testclient.c) are separate processes that render into
 * AHardwareBuffers and share them over protocol.h; the compositor samples them
 * directly as EGLImages, waiting on the apps' native fences on the GPU. This is
 * the path KWin's Android backend would use; the window management here
 * (title-bar drag, click to raise) is just enough to measure it.
 */
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <stddef.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>

#include "protocol.h"

#define TAG "nativedesk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_CLIENTS 8
#define TITLE_H 36
#define INPUT_QUEUE 256

struct buffer {
    AHardwareBuffer *ahb;
    EGLImageKHR image;
    GLuint tex;
    uint32_t width, height;
};

struct client {
    int fd;
    uint32_t window;
    char title[NDESK_TITLE_MAX];
    float x, y;
    uint32_t w, h;
    struct buffer buf[NDESK_MAX_BUFFERS];
    int current;            /* buffer on screen, -1 before the first commit */
    bool y_invert;
    int to_release[NDESK_MAX_BUFFERS];
    int n_release;
    bool wants_frame;       /* owed a FRAME once its queue has room */
    /* Commits not on screen yet, oldest first: one is latched per frame. */
    struct { int id; bool y_invert; } queue[2];
    int n_queue;
    unsigned commits, commits_last;
    float color[3];
    bool desktop;           /* fills the screen, no title bar (HELLO 0x0) */
};

struct input {
    enum { IN_POINTER, IN_KEY, IN_SCROLL, IN_TEXT, IN_TOUCH, IN_RELATIVE } type;
    float x, y;     /* pointer position, or scroll amount */
    int buttons;    /* or, scrolling: 1 for wheel steps */
    int keycode, unicode, down; /* IN_TOUCH: keycode the NDESK_TOUCH_* kind, unicode the finger */
    struct ndesk_msg text; /* IN_TEXT: the TEXT packet, ready to send */
};

static struct {
    JavaVM *vm;     /* for NativeDesk.onIme from the loop thread */
    jclass cls;
    pthread_t thread;
    bool running;
    ANativeWindow *window;
    int wake, listen_fd;

    EGLDisplay dpy;
    EGLSurface surf;
    EGLContext ctx;
    EGLConfig cfg;
    GLuint prog_tex, prog_solid, vbo;
    GLint tex_rect, tex_screen, tex_flip, solid_rect, solid_screen, solid_color;

    struct client *clients[MAX_CLIENTS];
    int order[MAX_CLIENTS];   /* indexes into clients, bottom to top */
    int n_order;
    uint32_t next_window;
    uint32_t screen_w, screen_h; /* the surface size the last frame was drawn at */
    bool resized;                /* set by nativeResized: draw a frame to pick up the new size */
    float new_scale;             /* set by nativeSetScale: for the desktops, then 0 */
    float safe[7];               /* nativeSetSafeArea: left, top, right, bottom, screen pixels; nativeSetKeyboard: the keyboard's height; then bar_left, bar_right */
    bool safe_changed;           /* send safe to the desktops */
    uint32_t action;             /* nativeAction: for the desktops, then 0 */
    bool sleeping;               /* nativeSetSleeping: the phone's screen is off, frames at 1 a second */
    uint32_t frame_cap;          /* nativeSetFrameCap: frames a second at most (power profile), 0 for the screen's rate */
    uint32_t cap_applied;        /* the cap the window was last told about (ANativeWindow_setFrameRate) */
    /* Swapping the window (the activity went to the background and came
     * back): nativeStart/nativeDetach ask, the loop does it under C.lock. */
    ANativeWindow *pending_window;
    unsigned window_asked, window_done;

    pthread_mutex_t lock;     /* guards input and stats */
    struct input input[INPUT_QUEUE];
    int n_input;
    char stats[512];

    float px, py;
    int buttons;
    int grab;                 /* client index being dragged, -1 if none */
    int focus;                /* client index under a held button, -1 if none */
    float grab_dx, grab_dy;
    int touch;                /* client index the fingers went down on, -1 if none */
    int fingers;              /* fingers down on it */
    bool dirty;
    bool dirty_next;          /* draw again next loop */
} C = { .listen_fd = -1, .wake = -1, .grab = -1, .focus = -1, .touch = -1, .lock = PTHREAD_MUTEX_INITIALIZER };

static PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC pGetNativeClientBuffer;
static PFNEGLCREATEIMAGEKHRPROC pCreateImage;
static PFNEGLDESTROYIMAGEKHRPROC pDestroyImage;
static PFNEGLCREATESYNCKHRPROC pCreateSync;
static PFNEGLWAITSYNCKHRPROC pWaitSync;
static PFNEGLDESTROYSYNCKHRPROC pDestroySync;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC pImageTargetTexture;

static uint64_t clock_ns(clockid_t id)
{
    struct timespec t;
    clock_gettime(id, &t);
    return (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec;
}

static uint64_t now_ns(void) { return clock_ns(CLOCK_MONOTONIC); }

/* ---- GL ---- */

static const char *VS =
    "attribute vec2 corner;\n"
    "uniform vec4 rect;\n"      /* x, y, w, h in pixels, y down */
    "uniform vec2 screen;\n"
    "uniform float flip;\n"    /* 1 for y_invert buffers */
    "varying vec2 uv;\n"
    "void main() {\n"
    "  vec2 p = (rect.xy + corner * rect.zw) / screen;\n"
    "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);\n"
    "  uv = vec2(corner.x, mix(corner.y, 1.0 - corner.y, flip));\n"
    "}\n";
static const char *FS_TEX =
    "#extension GL_OES_EGL_image_external : require\n"
    "precision mediump float;\n"
    "uniform samplerExternalOES tex;\n"
    "varying vec2 uv;\n"
    "void main() { gl_FragColor = texture2D(tex, uv); }\n";
static const char *FS_SOLID =
    "precision mediump float;\n"
    "uniform vec4 color;\n"
    "varying vec2 uv;\n"
    "void main() { gl_FragColor = color; }\n";

static GLuint shader(GLenum type, const char *src)
{
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof log, NULL, log);
        LOGE("shader: %s", log);
    }
    return s;
}

static GLuint program(const char *fs)
{
    GLuint p = glCreateProgram();
    glAttachShader(p, shader(GL_VERTEX_SHADER, VS));
    glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs));
    glBindAttribLocation(p, 0, "corner");
    glLinkProgram(p);
    return p;
}

static bool egl_init(void)
{
    C.dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!eglInitialize(C.dpy, NULL, NULL)) return false;
    const EGLint cfg_attr[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE
    };
    EGLint n;
    if (!eglChooseConfig(C.dpy, cfg_attr, &C.cfg, 1, &n) || n < 1) return false;
    EGLConfig cfg = C.cfg;
    const EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    C.ctx = eglCreateContext(C.dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    C.surf = eglCreateWindowSurface(C.dpy, cfg, C.window, NULL);
    if (C.ctx == EGL_NO_CONTEXT || C.surf == EGL_NO_SURFACE) return false;
    if (!eglMakeCurrent(C.dpy, C.surf, C.surf, C.ctx)) return false;
    eglSwapInterval(C.dpy, 1);

    pGetNativeClientBuffer = (void *)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    pCreateImage = (void *)eglGetProcAddress("eglCreateImageKHR");
    pDestroyImage = (void *)eglGetProcAddress("eglDestroyImageKHR");
    pCreateSync = (void *)eglGetProcAddress("eglCreateSyncKHR");
    pWaitSync = (void *)eglGetProcAddress("eglWaitSyncKHR");
    pDestroySync = (void *)eglGetProcAddress("eglDestroySyncKHR");
    pImageTargetTexture = (void *)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    if (!pGetNativeClientBuffer || !pCreateImage || !pImageTargetTexture) {
        LOGE("driver lacks EGL_ANDROID_get_native_client_buffer or EGL images");
        return false;
    }
    LOGI("GL: %s / %s", glGetString(GL_VENDOR), glGetString(GL_RENDERER));

    C.prog_tex = program(FS_TEX);
    C.tex_rect = glGetUniformLocation(C.prog_tex, "rect");
    C.tex_screen = glGetUniformLocation(C.prog_tex, "screen");
    C.tex_flip = glGetUniformLocation(C.prog_tex, "flip");
    C.prog_solid = program(FS_SOLID);
    C.solid_rect = glGetUniformLocation(C.prog_solid, "rect");
    C.solid_screen = glGetUniformLocation(C.prog_solid, "screen");
    C.solid_color = glGetUniformLocation(C.prog_solid, "color");
    static const float quad[] = { 0, 0, 1, 0, 0, 1, 1, 1 };
    glGenBuffers(1, &C.vbo);
    glBindBuffer(GL_ARRAY_BUFFER, C.vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof quad, quad, GL_STATIC_DRAW);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, 0);
    glEnableVertexAttribArray(0);
    return true;
}

static void egl_fini(void)
{
    if (C.dpy == EGL_NO_DISPLAY) return;
    eglMakeCurrent(C.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (C.surf != EGL_NO_SURFACE) eglDestroySurface(C.dpy, C.surf);
    if (C.ctx != EGL_NO_CONTEXT) eglDestroyContext(C.dpy, C.ctx);
    eglTerminate(C.dpy);
    C.dpy = EGL_NO_DISPLAY;
    C.surf = EGL_NO_SURFACE;
    C.ctx = EGL_NO_CONTEXT;
}

/* ---- clients ---- */

static void send_msg(struct client *cl, const struct ndesk_msg *m)
{
    if (send(cl->fd, m, sizeof *m, MSG_NOSIGNAL | MSG_DONTWAIT) < 0 && errno != EAGAIN)
        LOGE("send to window %u: %s", cl->window, strerror(errno));
}

static void free_buffer(struct buffer *b)
{
    if (b->tex) glDeleteTextures(1, &b->tex);
    if (b->image) pDestroyImage(C.dpy, b->image);
    if (b->ahb) AHardwareBuffer_release(b->ahb);
    memset(b, 0, sizeof *b);
}

static void drop_client(int i)
{
    struct client *cl = C.clients[i];
    LOGI("window %u (%s) closed", cl->window, cl->title);
    for (int b = 0; b < NDESK_MAX_BUFFERS; b++) free_buffer(&cl->buf[b]);
    close(cl->fd);
    free(cl);
    C.clients[i] = NULL;
    int k = 0;
    for (int j = 0; j < C.n_order; j++)
        if (C.order[j] != i) C.order[k++] = C.order[j];
    C.n_order = k;
    if (C.grab == i) C.grab = -1;
    if (C.focus == i) C.focus = -1;
    if (C.touch == i) C.touch = -1, C.fingers = 0;
    C.dirty = true;
}

static void accept_client(void)
{
    int fd = accept4(C.listen_fd, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) return;
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (C.clients[i]) continue;
        struct client *cl = calloc(1, sizeof *cl);
        cl->fd = fd;
        cl->current = -1;
        cl->window = ++C.next_window;
        /* Cascade new windows and give each a title-bar colour. */
        cl->x = 60 + 70 * (cl->window % 6);
        cl->y = 60 + 60 * (cl->window % 6);
        static const float palette[][3] = {
            { 0.95f, 0.36f, 0.62f }, { 0.25f, 0.78f, 0.92f }, { 0.98f, 0.66f, 0.20f },
            { 0.62f, 0.45f, 0.96f }, { 0.40f, 0.85f, 0.48f },
        };
        memcpy(cl->color, palette[cl->window % 5], sizeof cl->color);
        C.clients[i] = cl;
        C.order[C.n_order++] = i;
        return;
    }
    LOGE("too many windows");
    close(fd);
}

/* The phone's on-screen keyboard, shown or hidden by the app (NativeDesk.onIme),
 * with the kind of text field it is for. */
static void ime(bool show, uint32_t purpose, uint32_t hints)
{
    JNIEnv *env;
    if (!C.vm || !C.cls) return;
    if ((*C.vm)->GetEnv(C.vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK
        && (*C.vm)->AttachCurrentThread(C.vm, &env, NULL) != JNI_OK) return;
    jmethodID m = (*env)->GetStaticMethodID(env, C.cls, "onIme", "(ZII)V");
    if (m) (*env)->CallStaticVoidMethod(env, C.cls, m, (jboolean)show, (jint)purpose, (jint)hints);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

/* The focused text field's text, from the desktop (TEXT SURROUNDING), for
 * NativeDesk.onSurrounding; pieces gather here until the last one. */
static void surrounding(const struct ndesk_msg *m)
{
    static char buf[16384];
    static size_t len;
    size_t n = m->text.len < NDESK_TEXT_CHUNK ? m->text.len : NDESK_TEXT_CHUNK;
    if (len + n <= sizeof buf) {
        memcpy(buf + len, m->text.text, n);
        len += n;
    }
    if (m->text.more) return;
    JNIEnv *env;
    if (C.vm && C.cls
        && ((*C.vm)->GetEnv(C.vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK
            || (*C.vm)->AttachCurrentThread(C.vm, &env, NULL) == JNI_OK)) {
        jmethodID id = (*env)->GetStaticMethodID(env, C.cls, "onSurrounding", "([BII)V");
        jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
        if (id && bytes) {
            (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)buf);
            (*env)->CallStaticVoidMethod(env, C.cls, id, bytes, (jint)m->text.a, (jint)m->text.b);
        }
        if (bytes) (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    len = 0;
}

/* Calls a static NativeDesk method from the loop thread (attaching it once). */
static JNIEnv *java_env(void)
{
    JNIEnv *env;
    if (!C.vm || !C.cls) return NULL;
    if ((*C.vm)->GetEnv(C.vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK
        && (*C.vm)->AttachCurrentThread(C.vm, &env, NULL) != JNI_OK) return NULL;
    return env;
}

/*
 * The shared clipboard (CLIP): a pipe from the desktop for NativeDesk.onClipboard,
 * which takes the fd over (and closes it). DESKTOP: read the copied text from
 * it; PASTE: write the phone's text into it.
 */
static void clipboard(uint32_t kind, int fd)
{
    JNIEnv *env = java_env();
    jmethodID id = env ? (*env)->GetStaticMethodID(env, C.cls, "onClipboard", "(II)V") : NULL;
    if (!id) {
        if (env && (*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        close(fd);
        return;
    }
    (*env)->CallStaticVoidMethod(env, C.cls, id, (jint)kind, (jint)fd);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

/* Desktop media players playing or not (PLAYING), for NativeDesk.onDesktopMedia. */
static void playing(uint32_t state)
{
    JNIEnv *env = java_env();
    jmethodID id = env ? (*env)->GetStaticMethodID(env, C.cls, "onDesktopMedia", "(I)V") : NULL;
    if (id) (*env)->CallStaticVoidMethod(env, C.cls, id, (jint)state);
    if (env && (*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

/* What a finger landed on (TOUCHED), for NativeDesk.onTouched. */
static void touched(uint32_t on_window)
{
    JNIEnv *env = java_env();
    jmethodID id = env ? (*env)->GetStaticMethodID(env, C.cls, "onTouched", "(I)V") : NULL;
    if (id) (*env)->CallStaticVoidMethod(env, C.cls, id, (jint)on_window);
    if (env && (*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

/* Reads one packet; returns false when the client is gone. */
static bool read_client(int i)
{
    struct client *cl = C.clients[i];
    struct ndesk_msg m;
    char ctrl[CMSG_SPACE(sizeof(int))];
    struct iovec iov = { &m, sizeof m };
    struct msghdr h = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = ctrl, .msg_controllen = sizeof ctrl };
    ssize_t n = recvmsg(cl->fd, &h, MSG_CMSG_CLOEXEC);
    if (n <= 0) return false;
    int fence = -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&h); c; c = CMSG_NXTHDR(&h, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
            memcpy(&fence, CMSG_DATA(c), sizeof fence);
    if (n != sizeof m) {
        if (fence >= 0) close(fence);
        return false;
    }

    switch (m.op) {
    case NDESK_HELLO: {
        if (m.hello.version != NDESK_VERSION) return false;
        cl->w = m.hello.width;
        cl->h = m.hello.height;
        if (cl->w == 0 || cl->h == 0) {
            cl->desktop = true;
            cl->x = cl->y = 0;
            /* In the background there's no window: the size it last had. */
            cl->w = C.window ? (uint32_t)ANativeWindow_getWidth(C.window) : C.screen_w;
            cl->h = C.window ? (uint32_t)ANativeWindow_getHeight(C.window) : C.screen_h;
        }
        memcpy(cl->title, m.hello.title, NDESK_TITLE_MAX);
        cl->title[NDESK_TITLE_MAX - 1] = 0;
        LOGI("window %u: %s, %ux%u", cl->window, cl->title, cl->w, cl->h);
        struct ndesk_msg r = { .op = NDESK_CONFIGURE, .configure = { cl->window, cl->w, cl->h } };
        send_msg(cl, &r);
        if (cl->desktop) {
            pthread_mutex_lock(&C.lock);
            struct ndesk_msg s = { .op = NDESK_SAFE, .safe = { C.safe[0], C.safe[1], C.safe[2], C.safe[3], C.safe[4], C.safe[5], C.safe[6] } };
            pthread_mutex_unlock(&C.lock);
            send_msg(cl, &s);
        }
        break;
    }
    case NDESK_BUFFER: {
        uint32_t id = m.buffer.id;
        if (id >= NDESK_MAX_BUFFERS) return false;
        struct buffer *b = &cl->buf[id];
        free_buffer(b);
        if (AHardwareBuffer_recvHandleFromUnixSocket(cl->fd, &b->ahb) != 0) return false;
        AHardwareBuffer_Desc d;
        AHardwareBuffer_describe(b->ahb, &d);
        b->width = d.width;
        b->height = d.height;
        const EGLint attr[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
        b->image = pCreateImage(C.dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                                pGetNativeClientBuffer(b->ahb), attr);
        if (b->image == EGL_NO_IMAGE_KHR) {
            LOGE("window %u: can't import buffer %u (0x%x)", cl->window, id, eglGetError());
            return false;
        }
        glGenTextures(1, &b->tex);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, b->tex);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        pImageTargetTexture(GL_TEXTURE_EXTERNAL_OES, b->image);
        break;
    }
    case NDESK_COMMIT: {
        uint32_t id = m.commit.id;
        if (id >= NDESK_MAX_BUFFERS || !cl->buf[id].image) {
            if (fence >= 0) close(fence);
            return false;
        }
        if (fence >= 0) {
            /* The GPU waits for the app's rendering; this thread doesn't. */
            const EGLint attr[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, fence, EGL_NONE };
            EGLSyncKHR s = pCreateSync && pWaitSync ? pCreateSync(C.dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, attr) : EGL_NO_SYNC_KHR;
            if (s != EGL_NO_SYNC_KHR) {
                pWaitSync(C.dpy, s, 0);
                pDestroySync(C.dpy, s);
            } else {
                close(fence);
                glFinish();
            }
        }
        if (cl->n_queue == 2) { /* the app didn't wait for FRAME: drop its oldest */
            if (cl->n_release < NDESK_MAX_BUFFERS) cl->to_release[cl->n_release++] = cl->queue[0].id;
            cl->queue[0] = cl->queue[1];
            cl->n_queue = 1;
        }
        cl->queue[cl->n_queue].id = id;
        cl->queue[cl->n_queue].y_invert = m.commit.y_invert;
        cl->n_queue++;
        /* With room for one more, the app renders its next frame while this
         * one waits for the compositor: a frame of slack, like triple buffering.
         * In the background the loop's pace hands out FRAMEs instead, or the
         * apps would draw as fast as they can with nobody looking. */
        if (cl->n_queue < 2 && C.surf != EGL_NO_SURFACE) {
            struct ndesk_msg f = { .op = NDESK_FRAME, .frame = { now_ns() } };
            send_msg(cl, &f);
        } else {
            cl->wants_frame = true;
        }
        cl->commits++;
        C.dirty = true;
        break;
    }
    case NDESK_IME:
        ime(m.ime.show != 0, m.ime.purpose, m.ime.hints);
        break;
    case NDESK_TEXT:
        if (m.text.kind == NDESK_TEXT_SURROUNDING) surrounding(&m);
        break;
    case NDESK_CLIP:
        if (fence >= 0 && cl->desktop && (m.clip.kind == NDESK_CLIP_DESKTOP || m.clip.kind == NDESK_CLIP_PASTE))
            clipboard(m.clip.kind, fence); /* Java owns the fd now */
        else if (fence >= 0)
            close(fence);
        break;
    case NDESK_PLAYING:
        if (cl->desktop) playing(m.playing.state);
        break;
    case NDESK_TOUCHED:
        if (cl->desktop) touched(m.touched.on_window);
        break;
    default:
        if (fence >= 0) close(fence);
        return false;
    }
    return true;
}

/* ---- input ---- */

static int client_at(float x, float y, bool *title)
{
    for (int j = C.n_order - 1; j >= 0; j--) {
        struct client *cl = C.clients[C.order[j]];
        const float top = cl->desktop ? cl->y : cl->y - TITLE_H;
        if (x >= cl->x && x < cl->x + cl->w && y >= top && y < cl->y + cl->h) {
            *title = y < cl->y;
            return C.order[j];
        }
    }
    return -1;
}

static void raise_client(int i)
{
    int k = 0;
    for (int j = 0; j < C.n_order; j++)
        if (C.order[j] != i) C.order[k++] = C.order[j];
    C.order[k] = i;
    C.dirty = true;
}

static void send_pointer(int i, bool inside)
{
    struct client *cl = C.clients[i];
    struct ndesk_msg m = { .op = NDESK_POINTER,
        .pointer = { C.px - cl->x, C.py - cl->y, (uint32_t)C.buttons, inside } };
    send_msg(cl, &m);
}

/*
 * Direct touch: the fingers go to the window the first one landed on, all of
 * them until the last lifts, as on Wayland. Only a desktop (KWin) knows
 * TOUCH; the native test windows get the first finger as the mouse.
 */
static void handle_touch(const struct input *in)
{
    const int kind = in->keycode;
    if (kind == NDESK_TOUCH_DOWN && C.fingers == 0) {
        bool title = false;
        C.touch = client_at(in->x, in->y, &title);
        if (C.touch >= 0) raise_client(C.touch);
    }
    const int i = C.touch;
    if (kind == NDESK_TOUCH_DOWN) C.fingers++;
    else if (kind == NDESK_TOUCH_UP && C.fingers > 0) C.fingers--;
    else if (kind == NDESK_TOUCH_CANCEL) C.fingers = 0;
    /* The last lift's FRAME (or a CANCEL) ends the touch. */
    if (C.fingers == 0 && (kind == NDESK_TOUCH_FRAME || kind == NDESK_TOUCH_CANCEL)) C.touch = -1;
    if (i < 0) return;
    struct client *cl = C.clients[i];
    if (cl->desktop) {
        struct ndesk_msg m = { .op = NDESK_TOUCH,
            .touch = { (uint32_t)kind, in->unicode, in->x - cl->x, in->y - cl->y } };
        send_msg(cl, &m);
        return;
    }
    if (kind == NDESK_TOUCH_FRAME || in->unicode != 0) return;
    if (kind == NDESK_TOUCH_DOWN || kind == NDESK_TOUCH_MOTION) {
        C.px = in->x;
        C.py = in->y;
    }
    C.buttons = kind == NDESK_TOUCH_UP || kind == NDESK_TOUCH_CANCEL ? 0 : 1;
    send_pointer(i, true);
}

static void handle_input(const struct input *in)
{
    if (in->type == IN_RELATIVE) {
        /* The game controls' mouse: a desktop takes it as relative motion. The
         * position follows, so a SCROLL afterwards happens where the cursor is. */
        if (C.screen_w) {
            const float x = C.px + in->x, y = C.py + in->y, w = (float)C.screen_w - 1, h = (float)C.screen_h - 1;
            C.px = x < 0 ? 0 : x > w ? w : x;
            C.py = y < 0 ? 0 : y > h ? h : y;
        }
        C.buttons = in->buttons;
        for (int i = 0; i < MAX_CLIENTS; i++) {
            struct client *cl = C.clients[i];
            if (!cl || !cl->desktop) continue;
            struct ndesk_msg m = { .op = NDESK_RELATIVE, .relative = { in->x, in->y, (uint32_t)in->buttons } };
            send_msg(cl, &m);
        }
        return;
    }
    if (in->type == IN_TOUCH) {
        handle_touch(in);
        return;
    }
    if (in->type == IN_SCROLL) {
        bool title;
        int i = client_at(C.px, C.py, &title);
        if (i < 0 || title) return;
        send_pointer(i, true); /* where the scroll happens */
        struct ndesk_msg m = { .op = NDESK_SCROLL, .scroll = { in->x, in->y, (uint32_t)in->buttons } };
        send_msg(C.clients[i], &m);
        return;
    }
    if (in->type == IN_KEY) {
        int i = C.n_order ? C.order[C.n_order - 1] : -1; /* keyboard goes to the top window */
        if (i < 0) return;
        struct ndesk_msg m = { .op = NDESK_KEY, .key = { in->keycode, in->unicode, (uint32_t)in->down } };
        send_msg(C.clients[i], &m);
        return;
    }
    if (in->type == IN_TEXT && in->text.op == NDESK_CLIPBOARD) { /* the phone's clipboard: every desktop */
        for (int i = 0; i < MAX_CLIENTS; i++)
            if (C.clients[i] && C.clients[i]->desktop) send_msg(C.clients[i], &in->text);
        return;
    }
    if (in->type == IN_TEXT) { /* text goes where keys go */
        int i = C.n_order ? C.order[C.n_order - 1] : -1;
        if (i >= 0) send_msg(C.clients[i], &in->text);
        return;
    }
    bool pressed = in->buttons && !C.buttons;
    C.px = in->x;
    C.py = in->y;
    C.buttons = in->buttons;
    if (pressed) {
        bool title = false;
        int i = client_at(C.px, C.py, &title);
        if (i >= 0) {
            raise_client(i);
            if (title) {
                C.grab = i;
                C.grab_dx = C.px - C.clients[i]->x;
                C.grab_dy = C.py - C.clients[i]->y;
            } else {
                C.focus = i;
            }
        }
    }
    if (C.grab >= 0) {
        C.clients[C.grab]->x = C.px - C.grab_dx;
        C.clients[C.grab]->y = C.py - C.grab_dy;
        C.dirty = true;
    } else if (C.focus >= 0) {
        send_pointer(C.focus, true); /* a held button keeps the window that got the press */
    } else {
        bool title;
        int i = client_at(C.px, C.py, &title);
        if (i >= 0 && !title) send_pointer(i, true);
    }
    if (!C.buttons) C.grab = C.focus = -1;
}

/* ---- frame ---- */

static void solid(float x, float y, float w, float h, float r, float g, float b, float a, int sw, int sh)
{
    glUniform4f(C.solid_rect, x, y, w, h);
    glUniform2f(C.solid_screen, sw, sh);
    glUniform4f(C.solid_color, r, g, b, a);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

static void draw(void)
{
    EGLint sw, sh;
    eglQuerySurface(C.dpy, C.surf, EGL_WIDTH, &sw);
    eglQuerySurface(C.dpy, C.surf, EGL_HEIGHT, &sh);
    glViewport(0, 0, sw, sh);
    /* The screen turned: desktops (HELLO 0x0) get the new size, as on HELLO. */
    if ((uint32_t)sw != C.screen_w || (uint32_t)sh != C.screen_h) {
        bool first = C.screen_w == 0;
        C.screen_w = sw;
        C.screen_h = sh;
        for (int i = 0; !first && i < MAX_CLIENTS; i++) {
            struct client *cl = C.clients[i];
            if (!cl || !cl->desktop) continue;
            struct ndesk_msg r = { .op = NDESK_CONFIGURE, .configure = { cl->window, (uint32_t)sw, (uint32_t)sh } };
            send_msg(cl, &r);
            LOGI("window %u: screen now %dx%d", cl->window, sw, sh);
        }
    }
    glClearColor(0.06f, 0.07f, 0.14f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);

    int top = C.n_order ? C.order[C.n_order - 1] : -1;
    for (int j = 0; j < C.n_order; j++) {
        struct client *cl = C.clients[C.order[j]];
        if (cl->current < 0) continue;
        float dim = C.order[j] == top ? 1.0f : 0.55f;
        if (!cl->desktop) {
            glUseProgram(C.prog_solid);
            solid(cl->x + 8, cl->y - TITLE_H + 10, cl->w, cl->h + TITLE_H, 0, 0, 0, 0.35f, sw, sh); /* shadow */
            solid(cl->x, cl->y - TITLE_H, cl->w, TITLE_H,
                  cl->color[0] * dim, cl->color[1] * dim, cl->color[2] * dim, 1, sw, sh);
        }
        struct buffer *b = &cl->buf[cl->current];
        glUseProgram(C.prog_tex);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, b->tex);
        glUniform4f(C.tex_rect, cl->x, cl->y, cl->w, cl->h);
        glUniform2f(C.tex_screen, sw, sh);
        glUniform1f(C.tex_flip, cl->y_invert ? 1.0f : 0.0f);
        glDisable(GL_BLEND);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glEnable(GL_BLEND);
    }
    /* Pointer, so mouse and touch are visible; a desktop on top draws its own. */
    if (top < 0 || !C.clients[top]->desktop) {
        glUseProgram(C.prog_solid);
        solid(C.px - 6, C.py - 6, 12, 12, 1, 1, 1, 0.9f, sw, sh);
    }
}

/*
 * Tells apps whose queue was full that this frame took a commit from it, so
 * they can start another. Sent as soon as the frame is recorded, before the
 * swap, so the app renders while the compositor waits for vsync.
 */
static void send_frames(void)
{
    uint64_t t = now_ns();
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct client *cl = C.clients[i];
        if (!cl || !cl->wants_frame || cl->n_queue >= 2) continue;
        struct ndesk_msg m = { .op = NDESK_FRAME, .frame = { t } };
        send_msg(cl, &m);
        cl->wants_frame = false;
    }
}

/* Puts each app's oldest queued commit on screen for this frame. */
static void latch_commits(void)
{
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct client *cl = C.clients[i];
        if (!cl || !cl->n_queue) continue;
        int id = cl->queue[0].id;
        if (cl->current >= 0 && cl->current != id && cl->n_release < NDESK_MAX_BUFFERS)
            cl->to_release[cl->n_release++] = cl->current;
        cl->current = id;
        cl->y_invert = cl->queue[0].y_invert;
        cl->w = cl->buf[id].width;
        cl->h = cl->buf[id].height;
        cl->queue[0] = cl->queue[1];
        if (--cl->n_queue) C.dirty_next = true; /* another commit waits for the next frame */
    }
}

/* Buffers replaced in a frame that is now queued for display go back to their apps. */
static void send_releases(void)
{
    for (int i = 0; i < MAX_CLIENTS; i++) {
        struct client *cl = C.clients[i];
        if (!cl) continue;
        for (int r = 0; r < cl->n_release; r++) {
            struct ndesk_msg m = { .op = NDESK_RELEASE, .release = { (uint32_t)cl->to_release[r] } };
            send_msg(cl, &m);
        }
        cl->n_release = 0;
    }
}

static void update_stats(unsigned frames, double secs, double draw_ms)
{
    char s[512];
    int n = snprintf(s, sizeof s, "Compositor: %.0f fps, %.2f ms CPU per frame, GPU %s\n",
                     frames / secs, draw_ms, (const char *)glGetString(GL_RENDERER));
    for (int i = 0; i < MAX_CLIENTS && n < (int)sizeof s; i++) {
        struct client *cl = C.clients[i];
        if (!cl) continue;
        n += snprintf(s + n, sizeof s - n, "%s: %.0f fps\n", cl->title,
                      (cl->commits - cl->commits_last) / secs);
        cl->commits_last = cl->commits;
    }
    pthread_mutex_lock(&C.lock);
    memcpy(C.stats, s, sizeof s);
    pthread_mutex_unlock(&C.lock);
}

/*
 * The activity's surface comes and goes (Home, app switching) while the
 * desktop keeps running: without a window the context stays current with no
 * surface and nothing is drawn, but apps still get their buffers back and
 * frame events, so KWin, Plasma and the apps carry on.
 */
static void swap_window(void)
{
    pthread_mutex_lock(&C.lock);
    if (C.window_done == C.window_asked) {
        pthread_mutex_unlock(&C.lock);
        return;
    }
    ANativeWindow *next = C.pending_window;
    C.pending_window = NULL;
    eglMakeCurrent(C.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, C.ctx);
    if (C.surf != EGL_NO_SURFACE) eglDestroySurface(C.dpy, C.surf);
    C.surf = EGL_NO_SURFACE;
    if (C.window) ANativeWindow_release(C.window);
    C.window = next;
    if (next) {
        C.surf = eglCreateWindowSurface(C.dpy, C.cfg, next, NULL);
        if (C.surf == EGL_NO_SURFACE || !eglMakeCurrent(C.dpy, C.surf, C.surf, C.ctx))
            LOGE("can't draw to the new window (0x%x)", eglGetError());
        eglSwapInterval(C.dpy, 1);
        C.cap_applied = 0; /* a new window: tell it the cap again */
        LOGI("window back: %dx%d", ANativeWindow_getWidth(next), ANativeWindow_getHeight(next));
    } else {
        LOGI("window gone: running in the background");
    }
    C.dirty = true;
    C.window_done = C.window_asked;
    pthread_mutex_unlock(&C.lock);
}

/* Least time between frames the power profile allows (nativeSetFrameCap); 0: no limit. */
static uint64_t cap_gap(void)
{
    uint32_t fps = __atomic_load_n(&C.frame_cap, __ATOMIC_ACQUIRE);
    return fps ? 1000000000u / fps : 0;
}

/* Time between frames with no window: 20 a second (or the profile's cap if
 * lower), or 1 with the phone asleep. */
static uint64_t hidden_gap(void)
{
    if (__atomic_load_n(&C.sleeping, __ATOMIC_ACQUIRE)) return 1000000000u;
    uint64_t cap = cap_gap();
    return cap > 50000000u ? cap : 50000000u;
}

/*
 * Tells Android the rate the window draws at (Android 11+), so a 90 or 120 Hz
 * screen may drop to the profile's rate instead of refreshing for nothing.
 * 0 gives the choice back to Android.
 */
static void tell_frame_rate(void)
{
    typedef int32_t (*set_rate_fn)(ANativeWindow *, float, int8_t);
    static set_rate_fn set_rate;
    static bool looked;
    uint32_t fps = __atomic_load_n(&C.frame_cap, __ATOMIC_ACQUIRE);
    if (!C.window || fps == C.cap_applied) return;
    if (!looked) {
        looked = true;
        void *lib = dlopen("libnativewindow.so", RTLD_NOW);
        if (lib) set_rate = (set_rate_fn)dlsym(lib, "ANativeWindow_setFrameRate");
    }
    C.cap_applied = fps;
    if (set_rate) {
        int32_t r = set_rate(C.window, (float)fps, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */);
        LOGI("frame rate: %s%u (%d)", fps ? "" : "screen's own, was ", fps, r);
    }
}

/* Some app waits for a FRAME to draw its next frame. */
static bool frames_owed(void)
{
    for (int i = 0; i < MAX_CLIENTS; i++)
        if (C.clients[i] && C.clients[i]->wants_frame && C.clients[i]->n_queue < 2) return true;
    return false;
}

static void *loop(void *unused)
{
    (void)unused;
    if (!egl_init()) {
        LOGE("EGL setup failed (0x%x)", eglGetError());
        egl_fini();
        return NULL;
    }
    C.dirty = true;
    uint64_t stat_start = now_ns();
    uint64_t last_hidden_frame = 0;
    uint64_t last_shown_frame = 0;
    unsigned frames = 0;
    double draw_total = 0;

    while (__atomic_load_n(&C.running, __ATOMIC_ACQUIRE)) {
        struct pollfd p[2 + MAX_CLIENTS];
        int idx[2 + MAX_CLIENTS], n = 0;
        p[n++] = (struct pollfd){ C.wake, POLLIN, 0 };
        p[n++] = (struct pollfd){ C.listen_fd, POLLIN, 0 };
        for (int i = 0; i < MAX_CLIENTS; i++)
            if (C.clients[i]) {
                idx[n] = i;
                p[n++] = (struct pollfd){ C.clients[i]->fd, POLLIN, 0 };
            }
        /* Idle until something happens; once dirty, the swap paces the loop.
         * In the background, with no swap, frames come at most 20 a second,
         * and with the phone asleep (nativeSetSleeping) one a second: KWin,
         * Plasma and the apps follow the FRAMEs, so they draw that little too. */
        bool shown = C.surf != EGL_NO_SURFACE;
        int timeout = 1000;
        if (shown) {
            /* The power profile's cap: the next frame waits for its turn. */
            uint64_t gap = cap_gap(), since = now_ns() - last_shown_frame;
            if (C.dirty) timeout = !gap || since >= gap ? 0 : (int)((gap - since + 999999) / 1000000);
        } else if (C.dirty || frames_owed()) {
            uint64_t gap = hidden_gap(), since = now_ns() - last_hidden_frame;
            timeout = since >= gap ? 0 : (int)((gap - since + 999999) / 1000000);
        }
        if (poll(p, n, timeout) < 0 && errno != EINTR) break;
        if (p[0].revents) {
            uint64_t v;
            read(C.wake, &v, sizeof v);
        }
        if (p[1].revents & POLLIN) accept_client();
        for (int k = 2; k < n; k++)
            if (p[k].revents && C.clients[idx[k]] && !read_client(idx[k])) drop_client(idx[k]);

        struct input in[INPUT_QUEUE];
        pthread_mutex_lock(&C.lock);
        int n_in = C.n_input;
        memcpy(in, C.input, n_in * sizeof in[0]);
        C.n_input = 0;
        pthread_mutex_unlock(&C.lock);
        for (int k = 0; k < n_in; k++) handle_input(&in[k]);
        if (n_in) C.dirty = true;
        if (__atomic_exchange_n(&C.resized, false, __ATOMIC_ACQ_REL)) C.dirty = true;
        pthread_mutex_lock(&C.lock);
        float scale = C.new_scale;
        C.new_scale = 0;
        bool safe_changed = C.safe_changed;
        C.safe_changed = false;
        uint32_t action = C.action;
        C.action = 0;
        struct ndesk_msg safe = { .op = NDESK_SAFE, .safe = { C.safe[0], C.safe[1], C.safe[2], C.safe[3], C.safe[4], C.safe[5], C.safe[6] } };
        pthread_mutex_unlock(&C.lock);
        for (int i = 0; action && i < MAX_CLIENTS; i++) {
            struct client *cl = C.clients[i];
            if (!cl || !cl->desktop) continue;
            struct ndesk_msg r = { .op = NDESK_ACTION, .action = { action } };
            send_msg(cl, &r);
        }
        for (int i = 0; safe_changed && i < MAX_CLIENTS; i++) {
            struct client *cl = C.clients[i];
            if (cl && cl->desktop) send_msg(cl, &safe);
        }
        for (int i = 0; scale > 0 && i < MAX_CLIENTS; i++) {
            struct client *cl = C.clients[i];
            if (!cl || !cl->desktop) continue;
            struct ndesk_msg r = { .op = NDESK_SCALE, .scale = { scale } };
            send_msg(cl, &r);
            LOGI("window %u: scale %.2f", cl->window, scale);
        }
        swap_window();
        tell_frame_rate();

        /* In the background, a frame only once its turn comes (see above);
         * shown, once the power profile's cap allows. */
        bool turn = true;
        if (C.surf != EGL_NO_SURFACE) {
            uint64_t gap = cap_gap();
            if (gap && C.dirty) {
                turn = now_ns() - last_shown_frame >= gap;
                if (turn) last_shown_frame = now_ns();
            }
        } else {
            turn = (C.dirty || frames_owed()) && now_ns() - last_hidden_frame >= hidden_gap();
            if (turn) {
                last_hidden_frame = now_ns();
                C.dirty = true;
            }
        }

        if (C.dirty && turn) {
            /* Thread CPU time, so waiting for a free screen buffer or vsync doesn't count. */
            uint64_t t0 = clock_ns(CLOCK_THREAD_CPUTIME_ID);
            latch_commits();
            if (C.surf != EGL_NO_SURFACE) {
                draw();
                send_frames();
                if (!eglSwapBuffers(C.dpy, C.surf)) LOGE("swap failed (0x%x)", eglGetError());
            } else {
                send_frames();
            }
            send_releases();
            draw_total += (clock_ns(CLOCK_THREAD_CPUTIME_ID) - t0) / 1e6;
            C.dirty = C.dirty_next;
            C.dirty_next = false;
            frames++;
        }
        uint64_t t = now_ns();
        if (t - stat_start >= 1000000000u) {
            double secs = (t - stat_start) / 1e9;
            update_stats(frames, secs, frames ? draw_total / frames : 0);
            stat_start = t;
            frames = 0;
            draw_total = 0;
        }
    }

    for (int i = 0; i < MAX_CLIENTS; i++)
        if (C.clients[i]) drop_client(i);
    egl_fini();
    JNIEnv *env;
    if (C.vm && (*C.vm)->GetEnv(C.vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
        (*C.vm)->DetachCurrentThread(C.vm); /* attached by ime() */
    return NULL;
}

/* ---- JNI: io.deskdroid.app.NativeDesk ---- */

static void wake(void);

static int listen_socket(void)
{
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    size_t len = strlen(NDESK_SOCKET);
    memcpy(a.sun_path + 1, NDESK_SOCKET, len); /* abstract namespace */
    socklen_t alen = offsetof(struct sockaddr_un, sun_path) + 1 + len;
    if (fd < 0 || bind(fd, (struct sockaddr *)&a, alen) < 0 || listen(fd, 8) < 0) {
        LOGE("socket: %s", strerror(errno));
        if (fd >= 0) close(fd);
        return -1;
    }
    return fd;
}

JNIEXPORT jboolean JNICALL
Java_io_deskdroid_app_NativeDesk_nativeStart(JNIEnv *env, jclass cls, jobject surface)
{
    (void)cls;
    if (C.running) {
        /* Back from the background: draw into the new window. */
        ANativeWindow *w = ANativeWindow_fromSurface(env, surface);
        if (!w) return JNI_FALSE;
        pthread_mutex_lock(&C.lock);
        if (C.pending_window) ANativeWindow_release(C.pending_window);
        C.pending_window = w;
        C.window_asked++;
        pthread_mutex_unlock(&C.lock);
        wake();
        return JNI_TRUE;
    }
    if (!C.vm) {
        (*env)->GetJavaVM(env, &C.vm);
        C.cls = (*env)->NewGlobalRef(env, cls);
    }
    C.window = ANativeWindow_fromSurface(env, surface);
    C.listen_fd = listen_socket();
    C.wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (!C.window || C.listen_fd < 0 || C.wake < 0) goto fail;
    C.dpy = EGL_NO_DISPLAY;
    C.running = true;
    if (pthread_create(&C.thread, NULL, loop, NULL) == 0) return JNI_TRUE;
    C.running = false;
fail:
    if (C.window) ANativeWindow_release(C.window);
    if (C.listen_fd >= 0) close(C.listen_fd);
    if (C.wake >= 0) close(C.wake);
    C.window = NULL;
    C.listen_fd = C.wake = -1;
    return JNI_FALSE;
}

static void wake(void)
{
    uint64_t one = 1;
    if (C.wake >= 0) write(C.wake, &one, sizeof one);
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeStop(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    if (!C.running) return;
    __atomic_store_n(&C.running, false, __ATOMIC_RELEASE);
    wake();
    pthread_join(C.thread, NULL);
    close(C.listen_fd);
    close(C.wake);
    if (C.window) ANativeWindow_release(C.window);
    C.window = NULL;
    if (C.pending_window) ANativeWindow_release(C.pending_window);
    C.pending_window = NULL;
    C.window_asked = C.window_done = 0;
    C.listen_fd = C.wake = -1;
    C.n_input = 0;
    C.stats[0] = 0;
    C.screen_w = C.screen_h = 0;
    __atomic_store_n(&C.sleeping, false, __ATOMIC_RELEASE);
}

static void queue(struct input in)
{
    pthread_mutex_lock(&C.lock);
    /* Text and touches mustn't be lost (a lost lift leaves a finger down):
     * wait for the loop to take what's queued. */
    for (int tries = 0; (in.type == IN_TEXT || in.type == IN_TOUCH) && C.n_input >= INPUT_QUEUE && tries < 100; tries++) {
        pthread_mutex_unlock(&C.lock);
        wake();
        usleep(2000);
        pthread_mutex_lock(&C.lock);
    }
    /* Mouse look: moves with the same buttons add up while the loop is busy. */
    if (in.type == IN_RELATIVE && C.n_input > 0 && C.input[C.n_input - 1].type == IN_RELATIVE &&
            C.input[C.n_input - 1].buttons == in.buttons) {
        C.input[C.n_input - 1].x += in.x;
        C.input[C.n_input - 1].y += in.y;
    } else if (C.n_input < INPUT_QUEUE) C.input[C.n_input++] = in;
    else if (in.type == IN_POINTER) C.input[INPUT_QUEUE - 1] = in; /* keep the latest position */
    pthread_mutex_unlock(&C.lock);
    wake();
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativePointerRaw(JNIEnv *env, jclass cls, jfloat x, jfloat y, jint buttons)
{
    (void)env; (void)cls;
    queue((struct input){ .type = IN_POINTER, .x = x, .y = y, .buttons = buttons });
}

/* The game controls' look area: the mouse moved by dx, dy screen pixels, with these buttons held. */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeRelative(JNIEnv *env, jclass cls, jfloat dx, jfloat dy, jint buttons)
{
    (void)env; (void)cls;
    queue((struct input){ .type = IN_RELATIVE, .x = dx, .y = dy, .buttons = buttons });
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeKey(JNIEnv *env, jclass cls, jint keycode, jint unicode, jboolean down)
{
    (void)env; (void)cls;
    queue((struct input){ .type = IN_KEY, .keycode = keycode, .unicode = unicode, .down = down });
}

/*
 * Text from the phone's keyboard (protocol.h's TEXT), in UTF-8: kind is
 * NDESK_TEXT_*, a the preedit's cursor in characters. Sent in pieces of whole
 * characters; an empty text is one empty packet (an empty preedit clears it).
 */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeText(JNIEnv *env, jclass cls, jint kind, jbyteArray utf8, jint a)
{
    (void)cls;
    const size_t len = utf8 ? (size_t)(*env)->GetArrayLength(env, utf8) : 0;
    unsigned char *u = malloc(len + 1);
    if (!u) return;
    if (len) (*env)->GetByteArrayRegion(env, utf8, 0, (jsize)len, (jbyte *)u);
    size_t off = 0;
    do {
        size_t piece = len - off;
        if (piece > NDESK_TEXT_CHUNK) {
            piece = NDESK_TEXT_CHUNK;
            while (piece > 1 && (u[off + piece] & 0xC0) == 0x80) piece--; /* whole characters */
        }
        struct input in = { .type = IN_TEXT };
        in.text.op = NDESK_TEXT;
        in.text.text.kind = (uint8_t)kind;
        in.text.text.more = off + piece < len;
        in.text.text.len = (uint16_t)piece;
        in.text.text.a = a;
        memcpy(in.text.text.text, u + off, piece);
        queue(in);
        off += piece;
    } while (off < len);
    free(u);
}

/* The phone's clipboard has new text (protocol.h's CLIPBOARD): desktops ask for it on paste. */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeClipboardChanged(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    struct input in = { .type = IN_TEXT };
    in.text.op = NDESK_CLIPBOARD;
    in.text.clip.kind = NDESK_CLIP_PHONE;
    queue(in);
}

/* Direct touch: one finger's change (NDESK_TOUCH_*), in screen pixels. */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeTouch(JNIEnv *env, jclass cls, jint kind, jint id, jfloat x, jfloat y)
{
    (void)env; (void)cls;
    queue((struct input){ .type = IN_TOUCH, .keycode = kind, .unicode = id, .x = x, .y = y });
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeScroll(JNIEnv *env, jclass cls, jfloat dx, jfloat dy, jboolean wheel)
{
    (void)env; (void)cls;
    queue((struct input){ .type = IN_SCROLL, .x = dx, .y = dy, .buttons = wheel ? 1 : 0 });
}

/*
 * The activity's surface is going away (Home, app switching): stop drawing
 * to it before Android takes it back, and keep everything else running.
 */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeDetach(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    if (!C.running) return;
    pthread_mutex_lock(&C.lock);
    if (C.pending_window) ANativeWindow_release(C.pending_window);
    C.pending_window = NULL;
    unsigned asked = ++C.window_asked;
    pthread_mutex_unlock(&C.lock);
    wake();
    for (int i = 0; i < 500; i++) { /* up to a second */
        pthread_mutex_lock(&C.lock);
        bool done = (int)(C.window_done - asked) >= 0;
        pthread_mutex_unlock(&C.lock);
        if (done) return;
        usleep(2000);
    }
    LOGE("the compositor didn't let go of the window in time");
}

/* The surface changed size (the phone turned): the next frame notices. */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeResized(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    __atomic_store_n(&C.resized, true, __ATOMIC_RELEASE);
    wake();
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetScale(JNIEnv *env, jclass cls, jfloat scale)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&C.lock);
    C.new_scale = scale;
    pthread_mutex_unlock(&C.lock);
    wake();
}

JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetSafeArea(JNIEnv *env, jclass cls, jfloat l, jfloat t, jfloat r, jfloat b, jfloat bl, jfloat br)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&C.lock);
    if (C.safe[0] != l || C.safe[1] != t || C.safe[2] != r || C.safe[3] != b || C.safe[5] != bl || C.safe[6] != br) {
        C.safe[0] = l; C.safe[1] = t; C.safe[2] = r; C.safe[3] = b; C.safe[5] = bl; C.safe[6] = br;
        C.safe_changed = true;
    }
    pthread_mutex_unlock(&C.lock);
    wake();
}

/* The phone's on-screen keyboard covers this many screen pixels at the bottom (0: down). */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetKeyboard(JNIEnv *env, jclass cls, jfloat height)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&C.lock);
    if (C.safe[4] != height) {
        C.safe[4] = height;
        C.safe_changed = true;
    }
    pthread_mutex_unlock(&C.lock);
    wake();
}

/*
 * The phone's screen went off with nothing else showing the desktop (true),
 * or came back (false): see hidden_gap. The window is gone by then anyway;
 * on wake the loop goes back to its usual pace at once.
 */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetSleeping(JNIEnv *env, jclass cls, jboolean sleeping)
{
    (void)env; (void)cls;
    if (!C.running) return;
    __atomic_store_n(&C.sleeping, (bool)sleeping, __ATOMIC_RELEASE);
    wake();
}

/*
 * The power profile's frame cap: at most fps frames a second, shown or not
 * (0: the screen's own rate). KWin, Plasma and the apps draw when the
 * compositor hands them a frame, so they all follow it.
 */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetFrameCap(JNIEnv *env, jclass cls, jint fps)
{
    (void)env; (void)cls;
    __atomic_store_n(&C.frame_cap, (uint32_t)(fps > 0 ? fps : 0), __ATOMIC_RELEASE);
    if (C.running) wake();
}

/*
 * Which CPU cores a thread of DeskDroid's may run on (bit n: core n). Allowed
 * without root for threads of the app's own user; Android's own placement
 * (cpusets) still bounds it. Returns 0, or the errno.
 */
JNIEXPORT jint JNICALL
Java_io_deskdroid_app_NativeDesk_nativeSetAffinity(JNIEnv *env, jclass cls, jint tid, jlong mask)
{
    (void)env; (void)cls;
    uint64_t set = (uint64_t)mask; /* the kernel's CPU mask: an array of longs, bit n for core n */
    return syscall(__NR_sched_setaffinity, (pid_t)tid, sizeof set, &set) == 0 ? 0 : errno;
}

/* The cores a thread may run on now (bit n: core n), or -1. */
JNIEXPORT jlong JNICALL
Java_io_deskdroid_app_NativeDesk_nativeGetAffinity(JNIEnv *env, jclass cls, jint tid)
{
    (void)env; (void)cls;
    uint64_t set = 0;
    if (syscall(__NR_sched_getaffinity, (pid_t)tid, sizeof set, &set) < 0) return -1;
    return (jlong)set;
}

/* A desktop action (NDESK_ACTION_*), such as Home showing the desktop. */
JNIEXPORT void JNICALL
Java_io_deskdroid_app_NativeDesk_nativeAction(JNIEnv *env, jclass cls, jint action)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&C.lock);
    C.action = (uint32_t)action;
    pthread_mutex_unlock(&C.lock);
    wake();
}

JNIEXPORT jstring JNICALL
Java_io_deskdroid_app_NativeDesk_nativeStats(JNIEnv *env, jclass cls)
{
    (void)cls;
    char s[512];
    pthread_mutex_lock(&C.lock);
    memcpy(s, C.stats, sizeof s);
    pthread_mutex_unlock(&C.lock);
    return (*env)->NewStringUTF(env, s);
}
