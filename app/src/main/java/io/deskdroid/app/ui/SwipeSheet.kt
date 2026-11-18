package io.deskdroid.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * A full-screen sheet that a swipe down puts away: from anywhere on it,
 * as long as [scroller] (its scrolling list) is already at the top. The
 * sheet follows the finger; let go past a quarter of the way down, or with
 * a flick, and [onDismiss] runs. Otherwise it springs back.
 */
class SwipeSheet(c: Context) : LinearLayout(c) {
    var scroller: View? = null
    var onDismiss: () -> Unit = {}
    /** Off when the sheet is a page of something that does its own pulling (the app drawer's DD menu page). */
    var pullEnabled = true

    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private val flick = c.dp(900f) // px per second
    private var startX = 0f
    private var startY = 0f
    private var pulling = false
    private var velocity: VelocityTracker? = null

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean = watch(e)

    /** Starts a pull once the finger has clearly gone down (and the list can't scroll up). */
    private fun watch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX = e.rawX; startY = e.rawY; pulling = false; animate().cancel() }
            MotionEvent.ACTION_MOVE -> if (!pulling && pullEnabled) {
                val dy = e.rawY - startY
                val dx = abs(e.rawX - startX)
                if (dy > slop && dy > dx * 1.5f && scroller?.canScrollVertically(-1) != true) {
                    pulling = true
                    startY = e.rawY // no jump: the sheet moves from here on
                    velocity?.recycle(); velocity = VelocityTracker.obtain()
                }
            }
        }
        return pulling
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        // Touches on the sheet itself (between its buttons) come straight here.
        if (!pulling && !watch(e)) { super.onTouchEvent(e); return true }
        MotionEvent.obtain(e).let { it.setLocation(e.rawX, e.rawY); velocity?.addMovement(it); it.recycle() }
        val dy = (e.rawY - startY).coerceAtLeast(0f)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> translationY = dy
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pulling = false
                val v = velocity?.run { computeCurrentVelocity(1000); yVelocity } ?: 0f
                velocity?.recycle(); velocity = null
                if (e.actionMasked == MotionEvent.ACTION_UP && (dy > height * 0.25f || (v > flick && dy > slop))) onDismiss()
                else animate().translationY(0f).setDuration(150).start()
            }
        }
        return true
    }
}
