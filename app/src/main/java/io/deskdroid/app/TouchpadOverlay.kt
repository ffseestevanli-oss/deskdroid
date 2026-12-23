package io.deskdroid.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import io.deskdroid.app.ui.Party as P

/**
 * The touchpad overlay (Touchpad mode, DD menu › Touchpad overlay): a
 * pad across the bottom of the phone's screen, like a laptop's,
 * with a left and a right button along its lower edge and a scroll strip on
 * its right (landscape: the pad sits on the right of the screen, and the
 * buttons stand on the left, the left button below the right one, and
 * a second L and R sit under the pad for one hand), and
 * above it Ctrl, Alt, Shift and Super, which a tap latches down and the next tap
 * lets go (DD menu › Touchpad modifier keys). In portrait the pad moves up
 * above the phone's keyboard while it's open. A touch that starts
 * on the pad moves the pointer the way the whole screen does in Touchpad
 * mode (taps click, two fingers scroll); one that starts on a button holds
 * that mouse button while the finger stays (another finger on the pad then
 * drags); one that starts anywhere else moves and clicks nothing (the
 * phone's gestures still work there); one on the strip scrolls, like a
 * wheel, as two fingers on the pad do. The view only draws: the activity
 * routes the touches (NativeDeskActivity.onTouchEvent), asking where (at).
 */
class TouchpadOverlay(c: Context) : View(c) {
    companion object {
        const val PAD = 1
        const val LEFT = 2
        const val RIGHT = 3
        const val SCROLL = 4
        // The modifier keys above the pad (DD menu › Touchpad modifier keys): tapped on, tapped off.
        const val CTRL = 5
        const val ALT = 6
        const val SUPER = 7
        const val SHIFT = 8 // after Alt in the row (Steven, build 1159)
        /** The modifier row, left to right. */
        val MOD_KEYS = listOf(CTRL, ALT, SHIFT, SUPER)

        // The overlay's colours, in one place (Sober swaps them for its monochrome ones).
        // Opaque (Steven, build 1158): DD menu › Touchpad overlay › Opacity makes the whole view see-through, 100% to 25%.
        // Sober (Flavor.kt): Graphite's greys with the steel accent.
        private val sober get() = io.deskdroid.app.Flavor.sober
        val GLASS_TOP get() = if (sober) 0xFF26282C.toInt() else 0xFF201A30.toInt()
        val GLASS_BOTTOM get() = if (sober) 0xFF18181B.toInt() else 0xFF10101A.toInt()
        val KEY_FILL get() = if (sober) 0xFF1C1C1F.toInt() else 0xFF101018.toInt()
        val KEY_LATCHED get() = if (sober) 0xFF2A3340.toInt() else 0xFF24102A.toInt()
        val EDGE get() = if (sober) 0x668FA9C9 else 0x66FF4FD8       // outlines at rest
        val LIT get() = if (sober) 0x408FA9C9 else 0x40FF4FD8         // a held button's fill
        val LIT_STRIP get() = if (sober) 0x308FA9C9 else 0x30FF4FD8   // the strip in use
        const val GRID = 0x12FFFFFF
        const val RULE = 0x33FFFFFF            // dividers, grip lines
        const val TEXT = 0x99FFFFFF.toInt()
        const val TEXT_QUIET = 0x66FFFFFF      // the modifier keys' labels
        val ACCENT get() = P.PINK              // held, latched, in use
    }

    private val d = c.resources.displayMetrics.density
    private val pad = RectF()
    private val left = RectF()
    private val right = RectF()
    // Landscape only: a second L and R under the pad, for one hand (Steven, build 1155).
    private val left2 = RectF()
    private val right2 = RectF()
    private val strip = RectF()
    private val modRects = List(4) { RectF() } // Ctrl, Alt, Shift, Super

    /** Screen pixels the phone's keyboard covers at the bottom (0: down): in portrait the pad moves above it. */
    var keyboard = 0f
        set(v) { if (field != v) { field = v; relayout() } }
    /** The modifier keys' row is shown. */
    var mods = true
        set(v) { if (field != v) { field = v; relayout() } }
    /** The modifier keys latched now (CTRL, ALT, SHIFT, SUPER), lit. */
    val latched = HashSet<Int>()
    private fun relayout() { if (width > 0) onSizeChanged(width, height, width, height); invalidate() }
    /** The scroll strip is in use (lit). */
    var scrolling = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** The mouse buttons held from the pad's own L and R (bits: 1 left, 2 right), lit while held. */
    var held = 0
        set(v) { if (field != v) { field = v; invalidate() } }

    init {
        visibility = GONE
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val portrait = h >= w
        val sw = 40 * d; val gap = 8 * d; val margin = 12 * d
        // Portrait: nearly the full width, a third of the height; landscape:
        // on the right, so the left hand has the desktop itself.
        val pw = if (portrait) w - 2 * margin - sw - gap else w * 0.36f
        // Clear of the desktop's own panel (the taskbar) along the bottom;
        // in portrait above the phone's keyboard while it's up, and smaller.
        val kb = if (portrait && keyboard > 0) keyboard else 0f
        val ph = if (kb > 0) h * 0.20f else if (portrait) h * 0.30f else h * 0.56f
        val bottom = if (kb > 0) h - kb - margin else h - maxOf(56 * d, h * 0.055f)
        val right0 = w - margin - sw - gap
        pad.set(right0 - pw, bottom - ph, right0, bottom)
        strip.set(right0 + gap, pad.top, right0 + gap + sw, bottom)
        landscape = !portrait
        // Ctrl, Alt, Shift, Super: a row just above the pad, as wide as it.
        val mh = 34 * d; val mw = (pad.width() - (modRects.size - 1) * gap) / modRects.size
        modRects.forEachIndexed { i, r -> val l = pad.left + i * (mw + gap); r.set(l, pad.top - gap - mh, l + mw, pad.top - gap) }
        left2.setEmpty(); right2.setEmpty()
        if (portrait) {
            // A row along the pad's bottom: L on the left, R on the right.
            val bh = minOf(52 * d, ph * 0.26f)
            left.set(pad.left, pad.bottom - bh, pad.centerX(), pad.bottom)
            right.set(pad.centerX(), pad.bottom - bh, pad.right, pad.bottom)
            gridBottom = left.top
        } else {
            // Landscape: the buttons on the left of the screen for the left
            // thumb (Steven, build 1150), stacked as tall as the pad: the left
            // button at the bottom, the right one above it.
            val bw = minOf(w * 0.16f, 120 * d)
            val mid = pad.top + ph * 0.42f
            right.set(margin, pad.top, margin + bw, mid - gap / 2)
            left.set(margin, mid + gap / 2, margin + bw, bottom)
            // And a row under the pad for the right thumb alone (one-handed),
            // L on the left, R on the right; the pad gives up that height.
            val bh = minOf(48 * d, ph * 0.22f)
            pad.bottom = bottom - bh - gap
            left2.set(pad.left, bottom - bh, pad.centerX() - gap / 2, bottom)
            right2.set(pad.centerX() + gap / 2, bottom - bh, pad.right, bottom)
            gridBottom = pad.bottom
        }
    }
    private fun buttons() = if (landscape) listOf(left to 1, right to 2, left2 to 1, right2 to 2) else listOf(left to 1, right to 2)
    private var landscape = false
    private var gridBottom = 0f

    /** What (x, y), in this view's pixels, is on: PAD, LEFT, RIGHT, SCROLL, or 0 (elsewhere: nothing). */
    fun at(x: Float, y: Float): Int = when {
        mods && modRects.any { it.contains(x, y) } -> MOD_KEYS[modRects.indexOfFirst { it.contains(x, y) }]
        strip.contains(x, y) -> SCROLL
        left.contains(x, y) || left2.contains(x, y) -> LEFT
        right.contains(x, y) || right2.contains(x, y) -> RIGHT
        pad.contains(x, y) -> PAD
        else -> 0
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val grid = Paint().apply { color = GRID; strokeWidth = 1f }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    override fun onDraw(c: Canvas) {
        if (pad.isEmpty) return
        val r = 18 * d
        // Dark glass with a faint purple glow, like the phone's touchpad screen.
        fill.shader = LinearGradient(0f, pad.top, 0f, pad.bottom, GLASS_TOP, GLASS_BOTTOM, Shader.TileMode.CLAMP)
        c.drawRoundRect(pad, r, r, fill)
        fill.shader = null
        c.save()
        c.clipRect(pad.left + r / 2, pad.top + 1, pad.right - r / 2, gridBottom - 1)
        val step = 24 * d
        var x = pad.left + step
        while (x < pad.right) { c.drawLine(x, pad.top, x, gridBottom, grid); x += step }
        var y = pad.top + step
        while (y < gridBottom) { c.drawLine(pad.left, y, pad.right, y, grid); y += step }
        c.restore()
        if (landscape) {
            // Separate buttons on the left and under the pad: glass, lit while held.
            for ((rect, b) in buttons()) {
                fill.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, GLASS_TOP, GLASS_BOTTOM, Shader.TileMode.CLAMP)
                c.drawRoundRect(rect, r, r, fill)
                fill.shader = null
                if ((held and b) != 0) { fill.color = LIT; c.drawRoundRect(rect, r, r, fill) }
                stroke.color = if ((held and b) != 0) ACCENT else EDGE; stroke.strokeWidth = 1.5f * d
                c.drawRoundRect(rect, r, r, stroke)
            }
        } else {
            // The buttons: lit while held.
            for ((rect, b) in listOf(left to 1, right to 2)) {
                if ((held and b) != 0) {
                    fill.color = LIT
                    c.save(); c.clipRect(rect); c.drawRoundRect(pad, r, r, fill); c.restore()
                }
            }
            stroke.color = RULE; stroke.strokeWidth = d
            c.drawLine(pad.left + r / 2, left.top, pad.right - r / 2, left.top, stroke)
            c.drawLine(pad.centerX(), left.top + 8 * d, pad.centerX(), left.bottom - 8 * d, stroke)
        }
        stroke.color = EDGE; stroke.strokeWidth = 1.5f * d
        c.drawRoundRect(pad, r, r, stroke)
        // The scroll strip: glass, grip lines, an arrow at each end.
        fill.shader = LinearGradient(0f, strip.top, 0f, strip.bottom, GLASS_TOP, GLASS_BOTTOM, Shader.TileMode.CLAMP)
        val sr = strip.width() / 2
        c.drawRoundRect(strip, sr, sr, fill)
        fill.shader = null
        if (scrolling) { fill.color = LIT_STRIP; c.drawRoundRect(strip, sr, sr, fill) }
        stroke.color = RULE; stroke.strokeWidth = d
        var gy = strip.centerY() - 12 * d
        while (gy <= strip.centerY() + 12 * d) { c.drawLine(strip.left + 12 * d, gy, strip.right - 12 * d, gy, stroke); gy += 6 * d }
        stroke.color = if (scrolling) ACCENT else EDGE; stroke.strokeWidth = 1.5f * d
        c.drawRoundRect(strip, sr, sr, stroke)
        label.textSize = 10 * d
        label.typeface = P.orbitron(context, 700)
        label.color = TEXT
        c.drawText("▲", strip.centerX(), strip.top + 22 * d, label)
        c.drawText("▼", strip.centerX(), strip.bottom - 14 * d, label)
        label.textSize = 11 * d
        label.typeface = P.orbitron(context, 700)
        if (mods) for ((i, rect) in modRects.withIndex()) {
            val on = MOD_KEYS[i] in latched
            val mr = rect.height() / 2
            fill.color = if (on) KEY_LATCHED else KEY_FILL
            c.drawRoundRect(rect, mr, mr, fill)
            stroke.color = if (on) ACCENT else EDGE; stroke.strokeWidth = (if (on) 2f else 1.5f) * d
            c.drawRoundRect(rect, mr, mr, stroke)
            // Quiet text (Steven, build 1153): dim white, smaller and lighter; a latched key's pink, softened.
            label.textSize = 9.5f * d
            label.typeface = P.orbitron(context, 500)
            label.color = if (on) (ACCENT and 0xFFFFFF) or (0xB3 shl 24) else TEXT_QUIET
            c.drawText(listOf("CTRL", "ALT", "SHIFT", "SUPER")[i], rect.centerX(), rect.centerY() - (label.descent() + label.ascent()) / 2, label)
        }
        label.textSize = 11 * d
        label.typeface = P.orbitron(context, 700)
        for ((rect, b) in buttons()) {
            label.color = if ((held and b) != 0) ACCENT else TEXT
            c.drawText(if (b == 1) "L" else "R", rect.centerX(), rect.centerY() - (label.descent() + label.ascent()) / 2, label)
        }
    }
}
