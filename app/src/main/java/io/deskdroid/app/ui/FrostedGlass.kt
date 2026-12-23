package io.deskdroid.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View

/**
 * A sheet's background that looks like frosted glass over the desktop: a
 * blurred snapshot of [source] (the desktop's SurfaceView) lined up with
 * where the sheet sits on screen, under a see-through tint.
 *
 * The desktop is its own surface, so a view over it can't blur it live;
 * [capture] takes a small copy of it (PixelCopy), blurs that, and the
 * sheet draws it stretched back to size, which smooths it further.
 * Without a snapshot (the copy failed), the tint alone is nearly opaque.
 */
class FrostedGlass(
    private val host: View,
    private val source: SurfaceView,
    /** The see-through colour over the blur (the DD menu's is fairly dark; Android's bars, light). */
    private val tint: Int = TINT,
    /** Without a snapshot: the colour alone. */
    private val tintSolid: Int = TINT_SOLID,
    /** The faint light line along the top edge. */
    private val edge: Boolean = true,
) : Drawable() {
    private var blurred: Bitmap? = null
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint()
    private val edgePaint = Paint().apply { color = 0x33FFFFFF }
    private val dst = RectF()
    private val a = IntArray(2)
    private val b = IntArray(2)

    /** Copy the desktop now (on the main thread); the sheet shows it once blurred. */
    fun capture() {
        val w = source.width / DOWN
        val h = source.height / DOWN
        if (w < 4 || h < 4 || source.holder.surface?.isValid != true) return
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(source, bmp, { result ->
                if (result == PixelCopy.SUCCESS) {
                    boxBlur(bmp, RADIUS, PASSES)
                    blurred = bmp
                    invalidateSelf()
                } else bmp.recycle()
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) { bmp.recycle() }
    }

    override fun draw(canvas: Canvas) {
        val r = bounds
        val bmp = blurred
        if (bmp != null) {
            // Where the desktop is, relative to the sheet at rest (the slide-in
            // animation moves the sheet with translationY, which isn't counted).
            host.getLocationOnScreen(a); source.getLocationOnScreen(b)
            val dx = b[0] - (a[0] - host.translationX)
            val dy = b[1] - (a[1] - host.translationY)
            dst.set(dx, dy, dx + source.width, dy + source.height)
            canvas.save()
            canvas.clipRect(r)
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)
            canvas.restore()
        }
        tintPaint.color = if (bmp != null) tint else tintSolid
        canvas.drawRect(r, tintPaint)
        // A faint light edge along the top, where the glass meets the desktop.
        if (edge) canvas.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.top + host.resources.displayMetrics.density, edgePaint)
    }

    /** Let go of the snapshot (the sheet closed). Not recycled: a drawn frame may still hold it. */
    fun clear() { blurred = null }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** The snapshot is this many times smaller than the desktop. */
        private const val DOWN = 8
        private const val RADIUS = 3
        private const val PASSES = 3
        /** The party panel colour, see-through over the blur; and nearly solid without one. */
        private const val TINT = 0x8C0C0C16.toInt()
        private const val TINT_SOLID = 0xE60C0C16.toInt()

        /** Three box blurs come close to a Gaussian; on a small bitmap it's quick. */
        fun boxBlur(bmp: Bitmap, radius: Int, passes: Int) {
            val w = bmp.width; val h = bmp.height
            val px = IntArray(w * h)
            val tmp = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            repeat(passes) {
                blurLine(px, tmp, w, h, radius, 1, w)   // rows
                blurLine(tmp, px, h, w, radius, w, 1)   // columns
            }
            bmp.setPixels(px, 0, w, 0, 0, w, h)
        }

        /** One direction: [len] pixels a line, [step] apart, lines [lineStep] apart, edges clamped. */
        private fun blurLine(src: IntArray, dst: IntArray, len: Int, lines: Int, r: Int, step: Int, lineStep: Int) {
            val div = 2 * r + 1
            for (line in 0 until lines) {
                val base = line * lineStep
                var sr = 0; var sg = 0; var sb = 0
                for (i in -r..r) {
                    val p = src[base + i.coerceIn(0, len - 1) * step]
                    sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
                }
                for (i in 0 until len) {
                    dst[base + i * step] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                    val out = src[base + (i - r).coerceIn(0, len - 1) * step]
                    val inn = src[base + (i + r + 1).coerceIn(0, len - 1) * step]
                    sr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                    sg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                    sb += (inn and 0xFF) - (out and 0xFF)
                }
            }
        }
    }
}
