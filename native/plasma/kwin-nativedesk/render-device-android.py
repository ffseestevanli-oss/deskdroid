#!/usr/bin/env python3
"""KWin 6.8's GPU model on Android (build_kwin, Plasma 6.8).

KWin 6.8 composites only with a RenderDevice: a DRM render node (or udmabuf
with a software renderer), its EGL display and, if it can, a Vulkan device.
There's no QPainter fallback any more. An Android app can't open the GPU's
DRM node; it reaches the GPU through Android's EGL and allocates
AHardwareBuffers. This adds a RenderDevice for that, which the nativedesk
backend makes and hands to GpuManager:

- RenderDevice(allocator, display, deviceId, path, config): no DRM device,
  any GraphicsBufferAllocator (the backend's AHardwareBuffers are its own; the
  allocator is for KWin's internal windows, which draw in software here), and
  the EGLConfig contexts need on drivers without EGL_KHR_no_config_context.
- GpuManager copes without udev's monitor (Android has no uevents for apps)
  and maps a DRM-less GPU device's id to itself.
"""
import pathlib
import sys

kwin = pathlib.Path(sys.argv[1])


def edit(path, old, new, count=1):
    p = kwin / path
    s = p.read_text()
    if s.count(old) != count:
        sys.exit(f"render-device-android.py: {path}: expected {count}x '{old.strip()[:70]}', found {s.count(old)}")
    p.write_text(s.replace(old, new))


h = "src/core/renderdevice.h"
edit(h, "    explicit RenderDevice(std::unique_ptr<UDmabufAllocator> &&allocator, std::unique_ptr<EglDisplay> &&display, dev_t deviceId);\n",
     "    explicit RenderDevice(std::unique_ptr<UDmabufAllocator> &&allocator, std::unique_ptr<EglDisplay> &&display, dev_t deviceId);\n"
     "    /**\n"
     "     * DeskDroid: a GPU reached only through its EGL display (Android's), with\n"
     "     * no DRM device. contextConfig: the EGLConfig for contexts, or null with\n"
     "     * EGL_KHR_no_config_context.\n"
     "     */\n"
     "    explicit RenderDevice(std::unique_ptr<GraphicsBufferAllocator> &&allocator, std::unique_ptr<EglDisplay> &&display, dev_t deviceId,\n"
     "                          const QString &path, void *contextConfig);\n")
edit(h, "    const std::unique_ptr<UDmabufAllocator> m_udmabufAllocator;\n",
     "    const std::unique_ptr<GraphicsBufferAllocator> m_udmabufAllocator; // DeskDroid: any allocator without a DRM device\n"
     "    void *const m_contextConfig = nullptr; // DeskDroid: EGL_NO_CONFIG_KHR unless set\n")

c = "src/core/renderdevice.cpp"
edit(c, "RenderDevice::~RenderDevice()\n{\n}\n",
     "RenderDevice::RenderDevice(std::unique_ptr<GraphicsBufferAllocator> &&allocator, std::unique_ptr<EglDisplay> &&display, dev_t deviceId,\n"
     "                           const QString &path, void *contextConfig)\n"
     "    : m_udmabufAllocator(std::move(allocator))\n"
     "    , m_display(std::move(display))\n"
     "    , m_vulkanInstance(createVulkanInstance(m_vulkanContext))\n"
     "    , m_contextConfig(contextConfig)\n"
     "    , m_path(path)\n"
     "    , m_deviceId(deviceId)\n"
     "{\n"
     "    createVulkanDevice();\n"
     "    fetchName();\n"
     "    m_allImportableFormats = getImportFormats(m_display.get(), m_vulkanDevice.get());\n"
     "}\n\n"
     "RenderDevice::~RenderDevice()\n{\n}\n")
# Members are initialised in declaration order: m_contextConfig sits after
# m_udmabufAllocator, before m_display. Keep the initialiser lists in that order.
edit(c, "    : m_udmabufAllocator(std::move(allocator))\n    , m_display(std::move(display))\n    , m_vulkanInstance(createVulkanInstance(m_vulkanContext))\n    , m_contextConfig(contextConfig)\n",
     "    : m_udmabufAllocator(std::move(allocator))\n    , m_contextConfig(contextConfig)\n    , m_display(std::move(display))\n    , m_vulkanInstance(createVulkanInstance(m_vulkanContext))\n")
edit(c, "        ret = EglContext::create(m_display.get(), EGL_NO_CONFIG_KHR, share);\n",
     "        ret = EglContext::create(m_display.get(), m_contextConfig ? EGLConfig(m_contextConfig) : EGL_NO_CONFIG_KHR, share);\n")
edit(c, "        ret = EglContext::create(m_display.get(), EGL_NO_CONFIG_KHR, nullptr);\n",
     "        ret = EglContext::create(m_display.get(), m_contextConfig ? EGLConfig(m_contextConfig) : EGL_NO_CONFIG_KHR, nullptr);\n")

g = "src/core/gpumanager.cpp"
edit(g, "    , m_udevNotifier(std::make_unique<QSocketNotifier>(m_udevMonitor->fd(), QSocketNotifier::Read))\n",
     "    , m_udevNotifier(m_udevMonitor ? std::make_unique<QSocketNotifier>(m_udevMonitor->fd(), QSocketNotifier::Read) : nullptr) // DeskDroid: none on Android\n")
edit(g, "    m_udevMonitor->filterSubsystemDevType(\"drm\");\n"
        "    connect(m_udevNotifier.get(), &QSocketNotifier::activated, this, &GpuManager::handleUdevEvent);\n"
        "    m_udevMonitor->enable();\n",
     "    if (m_udevMonitor) { // DeskDroid\n"
     "        m_udevMonitor->filterSubsystemDevType(\"drm\");\n"
     "        connect(m_udevNotifier.get(), &QSocketNotifier::activated, this, &GpuManager::handleUdevEvent);\n"
     "        m_udevMonitor->enable();\n"
     "    }\n")
edit(g, "    if (m_udmabufDevId) {\n        m_compatibleDeviceMap[*m_udmabufDevId] = m_softwareDevice;\n    }\n",
     "    if (m_udmabufDevId) {\n        m_compatibleDeviceMap[*m_udmabufDevId] = m_softwareDevice;\n    }\n"
     "    for (const auto &device : m_renderDevices) { // DeskDroid: a GPU with no DRM device answers for its own id\n"
     "        if (!device->drmDevice() && device.get() != m_softwareDevice) {\n"
     "            m_compatibleDeviceMap[device->deviceId()] = device.get();\n"
     "        }\n"
     "    }\n")
