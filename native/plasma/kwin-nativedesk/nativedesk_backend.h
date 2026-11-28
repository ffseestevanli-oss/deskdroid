/*
    KWin backend for DeskDroid's native Android compositor ("nativedesk").

    KWin runs as an ordinary Android process and shows its whole desktop as
    one fullscreen window of the nativedesk compositor: frames go out as
    AHardwareBuffers over the nativedesk socket (native/nativedesk/protocol.h),
    and the compositor's pointer and key events come back as KWin input
    devices. No DRM, no libinput, no logind.

    SPDX-License-Identifier: GPL-2.0-or-later
*/
#pragma once

#include "core/backendoutput.h"
#include "core/inputbackend.h"
#include "core/inputdevice.h"
#include "core/output.h"
#include "core/outputbackend.h"
#include "core/outputlayer.h"
#include "core/renderbackend.h"
#include "opengl/eglbackend.h"
#include "qpainter/qpainterbackend.h"

#include <QHash>
#include <QImage>
#include <QSet>
#include <QPointF>
#include <QPointer>
#include <QSize>
#include <QTimer>

#include <memory>

struct AHardwareBuffer;
struct ndesk_msg;
class QSocketNotifier;

namespace KWin
{

class NativeDeskBackend;
class NativeDeskClipboard;
class NativeDeskMedia;
class Window;
class RenderLoop;
class OutputFrame;

// Plasma 6.6: a BackendOutput (KWin's workspace has a LogicalOutput for it).
class NativeDeskOutput : public BackendOutput
{
    Q_OBJECT

public:
    NativeDeskOutput(NativeDeskBackend *backend, const QSize &pixelSize, qreal scale);
    ~NativeDeskOutput() override;

    RenderLoop *renderLoop() const override;
    bool testPresentation(const std::shared_ptr<OutputFrame> &frame) override;
    bool present(const QList<OutputLayer *> &layersToUpdate, const std::shared_ptr<OutputFrame> &frame) override;
    void framePresented();
    void setPixelSize(const QSize &pixelSize);
    void setUserScale(qreal scale);

private:
    std::unique_ptr<RenderLoop> m_renderLoop;
    std::shared_ptr<OutputFrame> m_frame;
};

class NativeDeskInputDevice : public InputDevice
{
    Q_OBJECT

public:
    // A keyboard, the pointer, or (touch) the touchscreen: the phone's
    // fingers as they are, for Direct touch.
    explicit NativeDeskInputDevice(bool keyboard, bool touch = false);

    QString name() const override;
    bool isEnabled() const override;
    void setEnabled(bool enabled) override;
    bool isKeyboard() const override;
    bool isPointer() const override;
    bool isTouchpad() const override;
    bool isTouch() const override;
    bool isTabletTool() const override;
    bool isTabletPad() const override;
    bool isTabletModeSwitch() const override;
    bool isLidSwitch() const override;

    void pointer(const QPointF &pos, uint32_t buttons);
    // The game controls' mouse: moved by delta (logical pixels), with these buttons.
    void relative(const QPointF &delta, uint32_t buttons);
    void scroll(qreal dx, qreal dy, bool wheel);
    // One finger's change (NDESK_TOUCH_*), in logical pixels.
    void touch(uint32_t kind, int32_t id, const QPointF &pos);
    void key(int androidKeyCode, int unicode, bool down);

private:
    void evdevKey(uint32_t key, bool down);
    void pointerButtons(uint32_t buttons, std::chrono::microseconds time);

    const bool m_keyboard;
    const bool m_touch;
    QSet<int32_t> m_fingers; // down, as KWin was told
    uint32_t m_buttons = 0;
    // Keys KWin has been told are down. A key is pressed once and released
    // once, whatever Android sends: its auto-repeat presses again (KWin and
    // the apps repeat keys themselves), and a release can come for a key
    // whose press went elsewhere. An extra press of Shift used to leave it
    // held in KWin's keyboard state until Plasma restarted.
    QSet<uint32_t> m_down;
    // Typed characters (no key code): the key pressed, and whether Shift was
    // added around it, so the release lets go of exactly that.
    QHash<int, QPair<uint32_t, bool>> m_typed;
};

class NativeDeskInputBackend : public InputBackend
{
    Q_OBJECT

public:
    explicit NativeDeskInputBackend(NativeDeskBackend *backend);
    void initialize() override;

private:
    NativeDeskBackend *const m_backend;
};

class NativeDeskQPainterBackend;
class NativeDeskEglBackend;
class GLFramebuffer;
class GLTexture;
class GLRenderTimeQuery;
class EGLImageTexture;

// KWin composites with the phone's GPU (OpenGL ES through Android's EGL)
// straight into the AHardwareBuffers the DeskDroid compositor shows: each
// buffer is an EGLImage, a texture and a framebuffer; a native fence tells
// the compositor when the GPU is done with a frame.
class NativeDeskEglLayer : public OutputLayer
{
public:
    NativeDeskEglLayer(NativeDeskOutput *output, NativeDeskEglBackend *backend);
    ~NativeDeskEglLayer() override;

    std::optional<OutputLayerBeginFrameInfo> doBeginFrame() override;
    bool doEndFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame) override;
    DrmDevice *scanoutDevice() const override;
    QHash<uint32_t, QList<uint64_t>> supportedDrmFormats() const override;
    void releaseBuffers() override;

private:
    struct Target
    {
        AHardwareBuffer *ahb = nullptr;
        std::shared_ptr<EGLImageTexture> texture;
        std::unique_ptr<GLFramebuffer> framebuffer;
    };
    bool prepareTarget(int id);
    void freeTargets();

    NativeDeskEglBackend *const m_backend;
    Target m_targets[3];
    int m_current = -1;
    std::unique_ptr<GLRenderTimeQuery> m_query;
};

class NativeDeskEglBackend : public EglBackend
{
    Q_OBJECT
public:
    explicit NativeDeskEglBackend(NativeDeskBackend *backend);
    ~NativeDeskEglBackend() override;

    void init() override;
    QList<OutputLayer *> compatibleOutputLayers(BackendOutput *output) override;
    NativeDeskBackend *backend() const { return m_backend; }

private:
    NativeDeskBackend *const m_backend;
    std::unique_ptr<NativeDeskEglLayer> m_layer;
};


class NativeDeskQPainterLayer : public OutputLayer
{
public:
    NativeDeskQPainterLayer(NativeDeskOutput *output, NativeDeskBackend *backend);

    std::optional<OutputLayerBeginFrameInfo> doBeginFrame() override;
    bool doEndFrame(const Region &renderedDeviceRegion, const Region &damagedDeviceRegion, OutputFrame *frame) override;
    DrmDevice *scanoutDevice() const override;
    QHash<uint32_t, QList<uint64_t>> supportedDrmFormats() const override;
    void releaseBuffers() override;

private:
    NativeDeskBackend *const m_backend;
    QImage m_image; // KWin paints here; each frame is copied into a free buffer
    std::unique_ptr<CpuRenderTimeQuery> m_renderTime;
};

class NativeDeskQPainterBackend : public QPainterBackend
{
    Q_OBJECT

public:
    explicit NativeDeskQPainterBackend(NativeDeskBackend *backend);
    ~NativeDeskQPainterBackend() override;

    QList<OutputLayer *> compatibleOutputLayers(BackendOutput *output) override;

private:
    NativeDeskBackend *const m_backend;
    std::unique_ptr<NativeDeskQPainterLayer> m_layer;
};

class KWIN_EXPORT NativeDeskBackend : public OutputBackend
{
    Q_OBJECT

public:
    NativeDeskBackend(const QSize &size, qreal scale);
    ~NativeDeskBackend() override;

    bool initialize() override;
    std::unique_ptr<InputBackend> createInputBackend() override;
    std::unique_ptr<QPainterBackend> createQPainterBackend() override;
    std::unique_ptr<EglBackend> createOpenGLBackend() override;
    EglDisplay *sceneEglDisplayObject() const override;
    QList<CompositingType> supportedCompositors() const override;
    QList<BackendOutput *> outputs() const override;

    NativeDeskOutput *output() const;
    NativeDeskInputDevice *pointerDevice() const;
    NativeDeskInputDevice *keyboardDevice() const;
    NativeDeskInputDevice *touchDevice() const;

    // Copies a finished frame into a free buffer and shows it.
    void submit(const QImage &image);
    // For the GPU: buffers KWin renders into (gpu: GPU framebuffer usage
    // instead of CPU writes), a free one, and showing it once fence signals.
    bool ensureBuffers(const QSize &size, bool gpu);
    int acquire();
    AHardwareBuffer *buffer(int id) const { return m_buffers[id].ahb; }
    quint64 bufferGeneration() const { return m_generation; }
    void commit(int id, int fence);
    void setEglDisplay(std::unique_ptr<EglDisplay> &&display);
    static constexpr int BufferCount = 3;
    // A text field took (true) or lost the keyboard focus: the phone's keyboard.
    void setTextInputActive(bool active, int purpose, int hints);
    void text(const ndesk_msg &m);
    void setSurrounding(const QString &text, int cursor, int anchor);
    void sendSurrounding();

private:
    struct Buffer
    {
        AHardwareBuffer *ahb = nullptr;
        bool busy = false;
    };

    void send(const ndesk_msg &m, int passFd = -1);
    void readMessages();
    // The phone's keyboard is up (portrait): the active window fits above it.
    void updateKeyboardDodge();
    void restoreDodged();
    // A busy app (Etherium on a heavy page) can miss a resize or answer it
    // with its old size, which KWin then takes as the window's size: these
    // check the window got where it was sent, and send it again until it does.
    void watchDodge(Window *w);
    void checkDodge();
    void checkRestore();
    void freeBuffers();
    // The phone's Back: Plasma's edit mode closes if it's on, else Escape.
    void back();
    qreal outputScale() const { return m_output ? m_output->scale() : m_scale; }

    QSize m_size;
    qreal m_scale;
    int m_fd = -1;
    QSocketNotifier *m_notifier = nullptr;
    Buffer m_buffers[BufferCount];
    QSize m_bufferSize;
    bool m_gpuBuffers = false;
    quint64 m_generation = 0;
    std::unique_ptr<EglDisplay> m_eglDisplay;
    NativeDeskOutput *m_output = nullptr;
    std::unique_ptr<NativeDeskInputDevice> m_pointer;
    std::unique_ptr<NativeDeskInputDevice> m_keyboard;
    std::unique_ptr<NativeDeskInputDevice> m_touch;
    qreal m_keyboardPx = 0; // screen pixels the phone's keyboard covers (NDESK_SAFE)
    bool m_dodgeConnected = false;
    QPointer<Window> m_dodged; // the window fitted above the keyboard
    QRectF m_dodgeGeometry; // where it was put
    QRectF m_dodgeBefore; // where it was
    QRectF m_dodgeRestore; // its own restore geometry, when it was maximized
    int m_dodgeMaximize = 0; // its MaximizeMode then
    bool m_dodgeByHand = false; // moved or resized by hand while fitted: left alone
    int m_dodgeTries = 0; // checks since the last resize was sent
    int m_dodgeResends = 0; // resizes sent again for this keyboard
    int m_dodgeGood = 0; // checks in a row that found it in place
    QTimer *m_dodgeTimer = nullptr;
    QMetaObject::Connection m_dodgeWatch[3]; // the fitted window's signals
    QPointer<Window> m_restoring; // the window going back where it was
    QRectF m_restoreGeometry; // where it goes
    bool m_restoreMaximized = false; // back to maximized (MaximizeFull)
    int m_restoreTries = 0;
    int m_restoreGood = 0;
    QMetaObject::Connection m_restoreWatch;
    QTimer *m_restoreTimer = nullptr;
    bool m_textInputActive = false;
    int m_textInputPurpose = 0;
    int m_textInputHints = 0;
    QByteArray m_text; // a TEXT message's pieces so far
    QByteArray m_surrounding; // the focused field's text, for the phone
    int m_surroundingCursor = 0;
    int m_surroundingAnchor = 0;
    bool m_surroundingPending = false;
    uint32_t m_pointerButtons = 0;
    std::unique_ptr<NativeDeskClipboard> m_clipboard; // shared with the phone's
    std::unique_ptr<NativeDeskMedia> m_media; // the phone's media keys, for MPRIS players
    bool m_sleeping = false; // NDESK_ACTION_SLEEP: every window suspended (sleepWindows)
    void sleepWindows(bool sleeping);
    // Gestures: the front window minimized, or every window, into the taskbar.
    QList<QPointer<Window>> m_minimizedAll; // what minimizeAll() minimized, bottom to top
    QPointer<Window> m_minimizedAllActive; // the window in use then
    void minimizeFront();
    void closeFront();
    void minimizeAll();
};

} // namespace KWin
