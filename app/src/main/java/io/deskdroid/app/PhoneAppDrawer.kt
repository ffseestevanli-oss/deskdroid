package io.deskdroid.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.os.UserManager
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import io.deskdroid.app.ui.ChamferDrawable
import io.deskdroid.app.ui.Party
import io.deskdroid.app.ui.Ui
import kotlin.math.abs

/**
 * The phone's app drawer, like Launcher3's all-apps list: a search box, every
 * app of the phone A to Z, then the Work apps and the Private Space, each in
 * its own section at the bottom.
 *
 * Two places show it:
 * - The phone's own desktop (NativeDeskActivity): a swipe up from the bottom
 *   edge (System Settings › Gestures › Edge Swipes, action app_drawer) or the
 *   DD menu's Apps tile. It slides up over Plasma, and a swipe down from the
 *   top of the list (or Back, or Home) puts it away. An app opens on the phone
 *   and the drawer closes, so coming back lands on the desktop.
 * - The phone's touchpad screen while the desktop is on a monitor
 *   (PhoneTouchpadActivity's APPS button): there it stays open behind the app,
 *   and TOUCHPAD goes back.
 *
 * Desktop Programs (the Edge Swipes page's desktop_programs switch): after the
 * phone's own apps, the desktop's programs as Plasma's menu lists them, each
 * under a small header for its category (Development, Games...), from
 * DesktopPrograms. Tapping one starts it on the desktop. Listed only while the
 * desktop is running, and then "Android Apps" heads the phone's apps.
 *
 * Private Space (Android 15+, listed only while DeskDroid is the home app):
 * locked, it's one header with an Unlock button, which asks Android for the
 * phone's lock screen; unlocked, its apps follow the header, which has Lock
 * and the Private Space's settings. Search finds its apps only while it's
 * unlocked, and with Android's "Hide private space when it's locked" on, a
 * locked Private Space leaves no trace here. The Edge Swipes page's
 * private_space switch takes it out of the drawer altogether.
 */
class PhoneAppDrawer(
    private val activity: Activity,
    /** On the phone's own desktop (true) or the touchpad screen (false). */
    private val onDesktop: Boolean = false,
    /** The desktop's surface behind the drawer, blurred under it as it comes up (onDesktop). */
    private val desktop: android.view.SurfaceView? = null,
    private val onClose: () -> Unit,
) {
    /** An app of the phone ([info] and [user]), or a desktop program ([program]). */
    private class Entry(val label: String, val icon: Drawable?, val info: LauncherActivityInfo?, val user: UserHandle?,
                        val program: DesktopPrograms.Program? = null)

    /** A profile other than the phone's own: Work, or the Private Space. */
    private class Profile(val user: UserHandle, val private: Boolean, val locked: Boolean, val apps: List<Entry>)

    /** One line of the list: a row of app cells, a section header, or a line of text. */
    private sealed class Line {
        class Apps(val entries: List<Entry>) : Line()
        class Header(val profile: Profile) : Line()
        class Note(val text: String) : Line()
        /** A heading: a section's ("ANDROID APPS", [big]) or a desktop category's (small). */
        class Title(val text: String, val big: Boolean) : Line()
    }

    private val ui = Ui(activity)
    private val launcher = activity.getSystemService(LauncherApps::class.java)
    private val users = activity.getSystemService(UserManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var personal = listOf<Entry>()
    private var profiles = listOf<Profile>()
    private var programs = listOf<Entry>()
    private var lines = listOf<Line>()
    private var columns = 4
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    // ---- The list

    private val adapter = object : BaseAdapter() {
        override fun getCount() = lines.size
        override fun getItem(i: Int) = lines[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getViewTypeCount() = 4
        override fun getItemViewType(i: Int) = when (lines[i]) { is Line.Apps -> 0; is Line.Header -> 1; is Line.Note -> 2; is Line.Title -> 3 }
        override fun isEnabled(i: Int) = false // the cells and buttons take their own taps
        override fun getView(i: Int, convert: View?, parent: ViewGroup?): View = when (val l = lines[i]) {
            is Line.Apps -> appRow(convert as? LinearLayout, l.entries)
            is Line.Header -> header(l.profile)
            is Line.Note -> (convert as? TextView ?: ui.text("", 13f, Party.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(24), dp(16), dp(24))
            }).apply { text = l.text }
            is Line.Title -> title(convert as? TextView, l)
        }
    }

    /** A heading in the pager's style, "—  ANDROID APPS  —"; a category's is smaller and dimmer. */
    private fun title(convert: TextView?, t: Line.Title): View =
        (convert ?: ui.text("", 11f, Party.MUTED).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }).apply {
            text = "—  ${t.text}  —"
            textSize = if (t.big) 12f else 10f
            letterSpacing = if (t.big) 0.14f else 0.1f
            typeface = Party.chakra(activity, if (t.big) 700 else 400)
            setTextColor(if (t.big) Party.TEXT_SOFT else Party.DIM)
            setPadding(dp(16), if (t.big) dp(20) else dp(12), dp(16), if (t.big) dp(6) else dp(2))
        }

    /** A row of up to [columns] app cells. */
    private fun appRow(convert: LinearLayout?, entries: List<Entry>): View {
        val row = convert?.takeIf { it.childCount == columns } ?: LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            repeat(columns) { addView(cell(), LinearLayout.LayoutParams(0, -2, 1f)) }
        }
        for (c in 0 until columns) {
            val cell = row.getChildAt(c) as LinearLayout
            val e = entries.getOrNull(c)
            cell.visibility = if (e == null) View.INVISIBLE else View.VISIBLE
            if (e == null) { cell.setOnClickListener(null); cell.setOnLongClickListener(null); continue }
            (cell.getChildAt(0) as ImageView).setImageDrawable(e.icon)
            (cell.getChildAt(1) as TextView).text = e.label
            cell.setOnClickListener { open(e) }
            if (e.program == null) cell.setOnLongClickListener { appInfo(e); true } else cell.setOnLongClickListener(null)
        }
        return row
    }

    private fun cell() = ui.column(4) {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(4), dp(10), dp(4), dp(10))
        isClickable = true
        isLongClickable = true
        foreground = activity.getDrawable(android.R.drawable.list_selector_background)
        addView(ImageView(context), LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(ui.text("", 12f, Party.TEXT_SOFT).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2))
    }

    /**
     * A section's header, like Launcher3's Private Space bar: the name, then
     * (unlocked) the settings button and Lock, or (locked) Unlock. A locked
     * section's whole bar unlocks it.
     */
    private fun header(p: Profile): View {
        val accent = if (p.private) Party.PURPLE else Party.CYAN
        val name = if (p.private) "Private" else "Work"
        return FrameLayout(activity).apply {
            setPadding(dp(4), dp(18), dp(4), dp(6))
            addView(ui.row(10) {
                setPadding(dp(14), dp(8), dp(8), dp(8))
                background = ChamferDrawable(dp(10).toFloat(), fill = Party.SURFACE, stroke = Party.BORDER_SOFT,
                    strokeWidth = dp(1).toFloat(), cutTopLeft = false, accent = accent, accentWidth = dp(3).toFloat())
                addView(ImageView(context).apply {
                    setImageResource(if (p.locked) android.R.drawable.ic_lock_lock else android.R.drawable.ic_lock_idle_lock)
                    setColorFilter(accent)
                }, LinearLayout.LayoutParams(dp(22), dp(22)))
                addView(ui.column(0) {
                    addView(ui.text(name, 15f, Party.TEXT, 700))
                    addView(ui.text(when {
                        p.locked && p.private -> "Locked · its apps are hidden"
                        p.locked -> "Paused"
                        else -> "${p.apps.size} apps"
                    }, 12f, Party.MUTED))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (p.private && !p.locked) addView(ImageView(context).apply {
                    setImageResource(android.R.drawable.ic_menu_manage)
                    setColorFilter(Party.TEXT_SOFT)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    contentDescription = "Private Space settings"
                    isClickable = true
                    foreground = activity.getDrawable(android.R.drawable.list_selector_background)
                    setOnClickListener { privateSettings(p.user) }
                }, LinearLayout.LayoutParams(dp(44), dp(44)))
                val label = when {
                    p.locked && p.private -> "UNLOCK"
                    p.locked -> "TURN ON"
                    p.private -> "LOCK"
                    else -> "PAUSE"
                }
                addView(ui.outlineButton(label, accent, accent) { setLocked(p, !p.locked) }, LinearLayout.LayoutParams(-2, dp(40)))
                if (p.locked) {
                    isClickable = true
                    setOnClickListener { setLocked(p, false) }
                }
            }, FrameLayout.LayoutParams(-1, -2))
        }
    }

    private val search = EditText(activity).apply {
        hint = "Search apps"
        setHintTextColor(Party.DIM)
        setTextColor(Party.TEXT)
        textSize = 15f
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_GO
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = ChamferDrawable(0f, fill = Party.SURFACE, stroke = Party.BORDER_SOFT, strokeWidth = dp(1).toFloat(),
            cutTopLeft = false, cutBottomRight = false)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = build()
        })
        // Enter opens the first app found, as on a phone's home screen.
        setOnEditorActionListener { _, action, ev ->
            val enter = action == EditorInfo.IME_ACTION_GO ||
                (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)
            if (enter) (lines.firstOrNull() as? Line.Apps)?.entries?.firstOrNull()?.let { open(it) }
            enter
        }
    }

    private val list = ListView(activity).apply {
        divider = null
        dividerHeight = 0
        selector = android.graphics.drawable.ColorDrawable(0)
        // No scroll bar, nor the fast-scroll thumb: the list scrolls under the finger alone.
        isVerticalScrollBarEnabled = false
        isFastScrollEnabled = false
        clipToPadding = false
        adapter = this@PhoneAppDrawer.adapter
        // The keyboard goes when the list scrolls, like Launcher3's.
        setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, state: Int) {
                if (state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) hideKeyboard()
            }
            override fun onScroll(v: android.widget.AbsListView?, first: Int, visible: Int, total: Int) {}
        })
    }

    /**
     * The dock: the DD menu's row of up to 10 favourite phone apps, pinned
     * under the list (it doesn't scroll with it), above the pager. The
     * desktop makes the row (setDock) and makes it again when it changes.
     */
    private val dockSlot = FrameLayout(activity).apply {
        visibility = View.GONE
        setPadding(0, dp(6), 0, dp(4))
        // A hairline between the list and the dock.
        foreground = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint().apply { color = Party.BORDER_SOFT }
            override fun draw(c: android.graphics.Canvas) { c.drawRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.top + dp(1).toFloat(), paint) }
            override fun setAlpha(a: Int) = Unit
            override fun setColorFilter(f: android.graphics.ColorFilter?) = Unit
            @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
    }

    /** The dock's row (null: no dock, as with the app drawer switched off, where the dock stays in the DD menu). */
    fun setDock(row: View?) {
        dockSlot.removeAllViews()
        if (row != null) dockSlot.addView(row, FrameLayout.LayoutParams(-1, -2))
        dockSlot.visibility = if (row != null) View.VISIBLE else View.GONE
    }

    /** A sideways move that started on the dock scrolls the dock (when it's longer than the screen), not the pages. */
    private fun onScrollingDock(x: Float, y: Float): Boolean {
        if (dockSlot.visibility != View.VISIBLE || page != 0) return false
        val row = dockSlot.getChildAt(0) ?: return false
        if (!row.canScrollHorizontally(1) && !row.canScrollHorizontally(-1)) return false
        val at = IntArray(2).also { dockSlot.getLocationOnScreen(it) }
        return x >= at[0] && x < at[0] + dockSlot.width && y >= at[1] && y < at[1] + dockSlot.height
    }

    private val panel = ui.column(10) {
        setPadding(dp(16), dp(16), dp(16), 0)
        addView(ui.row(8) {
            gravity = Gravity.CENTER_VERTICAL
            if (onDesktop) {
                addView(search, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.outlineButton("DESKTOP", Party.TEXT) { close() }, LinearLayout.LayoutParams(-2, dp(44)))
            } else {
                addView(ui.column(2) {
                    addView(ui.text("PHONE APPS", 15f).apply { typeface = Party.orbitron(context); letterSpacing = 0.06f })
                    addView(ui.text("They open here, on the phone · Plasma stays on the monitor", 12f, Party.MUTED))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.outlineButton("TOUCHPAD", Party.TEXT) { close() }, LinearLayout.LayoutParams(-2, dp(44)))
            }
        }, LinearLayout.LayoutParams(-1, -2))
        if (!onDesktop) addView(search, LinearLayout.LayoutParams(-1, -2))
        addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        if (onDesktop) addView(dockSlot, LinearLayout.LayoutParams(-1, -2))
        // A grab handle: the drawer slides down to close.
        if (onDesktop) addView(View(context).apply {
            background = ChamferDrawable(0f, fill = Party.BORDER, cutTopLeft = false, cutBottomRight = false)
        }, 0, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    }

    // Behind the sheet: the desktop blurred and darkened, fading in as the drawer comes up.
    private val veil = View(activity).apply {
        alpha = 0f
        if (desktop != null) background = io.deskdroid.app.ui.FrostedGlass(this, desktop, (P_BG and 0x00FFFFFF) or (0x80 shl 24), (P_BG and 0x00FFFFFF) or (0xCC shl 24), edge = false)
        else setBackgroundColor((P_BG and 0x00FFFFFF) or (0xCC shl 24))
    }

    // ---- Pages: the apps (0) and, on the desktop, the DD menu (1, set by the
    // desktop with [setMenuPage]). A swipe sideways turns to the other page,
    // either way round: two pages that loop. The sheet follows the finger.

    private val pages = FrameLayout(activity)

    /**
     * The pager at the bottom, in the DD menu's heading style:
     * "— APP DRAWER — DESKDROID MENU —", the page in view bold and bright.
     * It moves with the sheet, and shows only while there are two pages.
     */
    private val indicator = ui.text("", 11f, Party.MUTED).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.12f
        maxLines = 1
        visibility = View.GONE
    }

    private fun updateIndicator() {
        val two = turnable()
        indicator.visibility = if (two) View.VISIBLE else View.GONE
        panel.setPadding(panel.paddingLeft, panel.paddingTop, panel.paddingRight, insetBottom + if (two) dp(INDICATOR_DP) else 0)
        if (!two) return
        val sb = android.text.SpannableStringBuilder()
        fun dash() = sb.append("  —  ")
        fun name(label: String, on: Boolean) {
            val start = sb.length
            sb.append(label)
            sb.setSpan(android.text.style.TypefaceSpan(Party.chakra(activity, if (on) 700 else 400)), start, sb.length, 0)
            sb.setSpan(android.text.style.ForegroundColorSpan(if (on) Party.TEXT else Party.DIM), start, sb.length, 0)
        }
        sb.append("—  ")
        name("APP DRAWER", page == 0); dash(); name("DESKDROID MENU", page == 1)
        sb.append("  —")
        indicator.text = sb
    }
    private var menuPage: io.deskdroid.app.ui.SwipeSheet? = null
    /** The page showing: 0 the apps, 1 the DD menu. */
    var page = 0
        private set
    /** Called when a page comes into view (the desktop fills the DD menu then). */
    var onPage: ((Int) -> Unit)? = null
    /** Only one page (the app drawer switched off): the DD menu alone, no turning. */
    private var single = false

    fun setMenuPage(sheet: io.deskdroid.app.ui.SwipeSheet) {
        menuPage = sheet
        (sheet.parent as? ViewGroup)?.removeView(sheet)
        sheet.visibility = View.INVISIBLE
        pages.addView(sheet, FrameLayout.LayoutParams(-1, -1))
    }

    private fun pageView(i: Int): View? = if (i == 0) panel else menuPage
    private fun turnable() = onDesktop && menuPage != null && !single

    /** Puts page [i] in view at once. */
    fun showPage(i: Int) {
        val target = if (menuPage == null) 0 else i
        page = target
        panel.translationX = 0f; menuPage?.translationX = 0f
        panel.visibility = if (target == 0) View.VISIBLE else View.INVISIBLE
        menuPage?.visibility = if (target == 1) View.VISIBLE else View.INVISIBLE
        if (target == 1) hideKeyboard()
        updateIndicator()
        onPage?.invoke(target)
    }

    /** The sideways drag: the page in view moves by [dx], the other comes in from the side it's moving away from. */
    private fun turnTo(dx: Float) {
        val w = view.width.toFloat().coerceAtLeast(1f)
        val cur = pageView(page) ?: return
        val other = pageView(1 - page) ?: return
        cur.translationX = dx
        other.visibility = if (dx == 0f) View.INVISIBLE else View.VISIBLE
        other.translationX = if (dx > 0) dx - w else dx + w
    }

    /** The finger lifted after a sideways drag of [dx] at [velocity] px/s: turn the page, or spring back. */
    private fun releaseTurn(dx: Float, velocity: Float) {
        val w = view.width.toFloat().coerceAtLeast(1f)
        val cur = pageView(page) ?: return
        val other = pageView(1 - page) ?: return
        val flung = abs(velocity) > dp(700) && Math.signum(velocity) == Math.signum(dx)
        if (abs(dx) > w * 0.25f || (flung && abs(dx) > dp(16))) {
            val dir = if (dx > 0) 1f else -1f
            cur.animate().translationX(dir * w).setDuration(200).withEndAction { cur.visibility = View.INVISIBLE; cur.translationX = 0f }.start()
            other.animate().translationX(0f).setDuration(200).start()
            page = 1 - page
            updateIndicator()
            if (page == 1) hideKeyboard()
            onPage?.invoke(page)
        } else {
            cur.animate().translationX(0f).setDuration(150).start()
            other.animate().translationX(if (dx > 0) -w else w).setDuration(150).withEndAction { other.visibility = View.INVISIBLE }.start()
        }
    }

    /** The scrolling list of the page in view: a pull down closes the drawer only when it's at the top. */
    private fun scroller(): View? = if (page == 0) list else menuPage?.scroller

    /** The drawer: it takes every touch (none reach the desktop behind it), and a pull down from the top of the list closes it. */
    val view: View = object : FrameLayout(activity) {
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f
        private var pulling = false
        private var turning = false
        private var onDock = false

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean = onDesktop && watch(e)

        /**
         * Starts a pull down (closing) or a sideways turn once the finger has
         * clearly gone that way, from anywhere on the drawer: over the list
         * (only while it's scrolled to the top), its buttons, or the empty
         * space around them. At the touch slop, so the list doesn't take the
         * touch first (it claims it there, and parents can't step in after).
         */
        private fun watch(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = e.rawX; startY = e.rawY; pulling = false; turning = false; onDock = onScrollingDock(e.rawX, e.rawY) }
                MotionEvent.ACTION_MOVE -> if (!pulling && !turning) {
                    val dy = e.rawY - startY
                    val dx = e.rawX - startX
                    if (dy > slop && dy > abs(dx) * 1.2f && scroller()?.canScrollVertically(-1) != true) {
                        pulling = true
                        hideKeyboard()
                    } else if (turnable() && !onDock && abs(dx) > slop && abs(dx) > abs(dy) * 1.5f) {
                        turning = true
                        pageView(0)?.animate()?.cancel(); pageView(1)?.animate()?.cancel()
                    }
                }
            }
            return pulling || turning
        }

        private var velocity: android.view.VelocityTracker? = null
        private var fromY = 0f

        private var fromX = 0f

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (turning) {
                if (velocity == null) { velocity = android.view.VelocityTracker.obtain(); fromX = e.rawX }
                velocity?.addMovement(e)
                val dx = e.rawX - fromX
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> turnTo(dx)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        turning = false
                        velocity?.computeCurrentVelocity(1000)
                        val v = if (e.actionMasked == MotionEvent.ACTION_CANCEL) 0f else velocity?.xVelocity ?: 0f
                        velocity?.recycle(); velocity = null
                        releaseTurn(if (e.actionMasked == MotionEvent.ACTION_CANCEL) 0f else dx, v)
                    }
                }
                return true
            }
            // A touch that began on the drawer itself (not a list or button) comes straight here.
            if (!pulling) { if (onDesktop && watch(e) && turning) return onTouchEvent(e); return true }
            // The drawer follows the finger down, the same way it came up (follow, release).
            if (velocity == null) { velocity = android.view.VelocityTracker.obtain(); fromY = e.rawY; anim?.cancel() }
            velocity?.addMovement(e)
            val dy = (e.rawY - fromY).coerceAtLeast(0f)
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> setProgress(1f - dy / travel())
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pulling = false
                    velocity?.computeCurrentVelocity(1000)
                    val v = if (e.actionMasked == MotionEvent.ACTION_CANCEL) 0f else velocity?.yVelocity ?: 0f
                    velocity?.recycle(); velocity = null
                    release(v)
                }
            }
            return true
        }
    }.apply {
        // On the desktop the drawer is a sheet over a dimmed scrim, and the
        // desktop behind shrinks back as it comes up (onProgress).
        if (onDesktop) {
            addView(veil, FrameLayout.LayoutParams(-1, -1))
            // See-through over the veil (the desktop, blurred): frosted glass, like the DD menu.
            panel.setBackgroundColor(PAGE_TINT)
        } else setBackgroundColor(Party.BG)
        isClickable = true // touches stay in the drawer, off the desktop or touchpad behind it
        pages.addView(panel, FrameLayout.LayoutParams(-1, -1))
        addView(pages, FrameLayout.LayoutParams(-1, -1))
        if (onDesktop) addView(indicator, FrameLayout.LayoutParams(-1, dp(INDICATOR_DP), Gravity.BOTTOM))
        addOnLayoutChangeListener { v, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) { fitColumns(v.width); build() }
        }
    }

    private fun fitColumns(width: Int) {
        val inner = width - view.paddingLeft - view.paddingRight - panel.paddingLeft - panel.paddingRight
        columns = (inner / dp(84)).coerceIn(3, 12)
    }

    // ---- Open, close, follow changes

    // Apps installed, removed, or a profile locked or unlocked while the drawer is open.
    private val reload = Runnable { load() }
    private fun later() { main.removeCallbacks(reload); main.postDelayed(reload, 400) }
    private val callback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(p: String?, u: UserHandle?) = later()
        override fun onPackageAdded(p: String?, u: UserHandle?) = later()
        override fun onPackageChanged(p: String?, u: UserHandle?) = later()
        override fun onPackagesAvailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = later()
        override fun onPackagesUnavailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = later()
    }
    private val profileReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = later()
    }
    private var watching = false
    val isOpen get() = view.visibility == View.VISIBLE

    /**
     * Opens the drawer. With [follow], it starts out of sight below the screen
     * and comes up under the finger (follow, then release), as a launcher's
     * does for a swipe up; otherwise it slides up on its own.
     */
    fun show(follow: Boolean = false, startPage: Int = 0, onlyMenu: Boolean = false) {
        single = onlyMenu
        showPage(if (onlyMenu) 1 else startPage)
        if (!watching) {
            launcher.registerCallback(callback, main)
            val filter = IntentFilter().apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    addAction(Intent.ACTION_PROFILE_AVAILABLE)
                    addAction(Intent.ACTION_PROFILE_UNAVAILABLE)
                    addAction(Intent.ACTION_PROFILE_ADDED)
                    addAction(Intent.ACTION_PROFILE_REMOVED)
                }
                addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
                addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
            }
            if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(profileReceiver, filter, Context.RECEIVER_EXPORTED)
            else activity.registerReceiver(profileReceiver, filter)
            watching = true
        }
        search.setText("")
        list.setSelection(0)
        anim?.cancel()
        if (onDesktop) {
            (veil.background as? io.deskdroid.app.ui.FrostedGlass)?.capture() // the desktop as it is now, blurred
            setProgress(0f)
            if (!follow) animateTo(1f, 260)
        } else pages.translationY = 0f
        if (view.width > 0) fitColumns(view.width)
        load()
    }

    private fun travel() = (if (view.height > 0) view.height else activity.resources.displayMetrics.heightPixels).toFloat()

    /**
     * How far up the drawer is, 0 (out of sight) to 1 (open), on the desktop.
     * The sheet moves with it, the scrim behind darkens, and [onProgress]
     * tells the desktop (which shrinks and dims under it, as a launcher's home
     * screen does under its app drawer).
     */
    var onProgress: ((Float) -> Unit)? = null
    private var progress = 0f
    private var anim: android.animation.ValueAnimator? = null

    private fun setProgress(p: Float) {
        progress = p.coerceIn(0f, 1f)
        pages.translationY = travel() * (1f - progress)
        indicator.translationY = pages.translationY
        veil.alpha = progress
        onProgress?.invoke(progress)
    }

    private fun animateTo(target: Float, ms: Long, end: (() -> Unit)? = null) {
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(progress, target).apply {
            duration = (ms * abs(target - progress)).toLong().coerceAtLeast(80)
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setProgress(it.animatedValue as Float) }
            if (end != null) addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(a: android.animation.Animator) { if (!cancelled) end() }
            })
            start()
        }
    }

    /** Android's bars and the cutout: the sheet's contents stay clear of them, its background runs under them. */
    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) {
        insetBottom = bottom
        panel.setPadding(dp(16) + left, dp(16) + top, dp(16) + right, bottom)
        (indicator.layoutParams as? FrameLayout.LayoutParams)?.let { it.bottomMargin = bottom; indicator.layoutParams = it }
        updateIndicator()
    }
    private var insetBottom = 0

    /** The finger that opened the drawer ([show] with follow) is [pulled] pixels above where the swipe began. */
    fun follow(pulled: Float) {
        anim?.cancel()
        setProgress(pulled / travel())
    }

    /**
     * The finger lifted: the drawer opens the rest of the way if it came up far
     * enough or was flung up ([velocity] in pixels a second, negative is up),
     * and goes away again otherwise.
     */
    fun release(velocity: Float) {
        val flungUp = velocity < -dp(600)
        val flungDown = velocity > dp(600)
        if (!flungDown && (flungUp || progress > 0.3f)) animateTo(1f, 260) else close()
    }

    fun close() {
        if (watching) {
            launcher.unregisterCallback(callback)
            runCatching { activity.unregisterReceiver(profileReceiver) }
            watching = false
        }
        main.removeCallbacks(reload)
        hideKeyboard()
        if (onDesktop && isOpen) animateTo(0f, 240) { onClose() } else onClose()
    }

    /** A key typed on a real keyboard while the list has the focus: it goes to the search box. */
    fun typed(keyCode: Int, e: KeyEvent): Boolean {
        if (page != 0 || search.hasFocus() || e.unicodeChar == 0 || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return false
        search.requestFocus()
        return search.dispatchKeyEvent(e)
    }

    private fun hideKeyboard() {
        activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
    }

    // ---- The apps

    private fun isPrivate(user: UserHandle) = Build.VERSION.SDK_INT >= 35 && runCatching {
        launcher.getLauncherUserInfo(user)?.userType == UserManager.USER_TYPE_PROFILE_PRIVATE
    }.getOrDefault(false)

    /** Android's Settings › Security › Private space › "Hide private space when it's locked". */
    private fun hideLockedPrivateSpace() = runCatching {
        android.provider.Settings.Secure.getInt(activity.contentResolver, "hide_privatespace_entry_point", 0) == 1
    }.getOrDefault(false)

    private fun load() {
        val withPrivate = Gestures.switch(Gestures.PRIVATE_SPACE)
        val withDesktop = Gestures.switch(Gestures.DESKTOP_PROGRAMS)
        val iconPx = dp(52)
        Thread {
            val me = android.os.Process.myUserHandle()
            var mine = listOf<Entry>()
            val others = mutableListOf<Profile>()
            for (user in runCatching { launcher.profiles }.getOrDefault(listOf(me))) {
                val private = user != me && isPrivate(user)
                if (private && !withPrivate) continue
                val locked = user != me && runCatching { users.isQuietModeEnabled(user) }.getOrDefault(false)
                if (private && locked && hideLockedPrivateSpace()) continue
                val apps = if (locked) emptyList() else runCatching { launcher.getActivityList(null, user) }.getOrDefault(emptyList())
                    .filter { it.componentName.packageName != activity.packageName || user != me }
                    .map { Entry(it.label.toString().replace("\n", " "), runCatching { it.getBadgedIcon(0) }.getOrNull(), it, user) }
                    .sortedBy { it.label.lowercase() }
                if (user == me) mine = apps else others += Profile(user, private, locked, apps)
            }
            // Work before the Private Space, which is last, as in Launcher3.
            others.sortBy { it.private }
            main.post { personal = mine; profiles = others; build() }
            // The desktop's programs after: reading their icons takes longer.
            val desk = if (!withDesktop) emptyList() else
                runCatching { DesktopPrograms.load(activity.resources, iconPx) }
                    .onFailure { AppLog.i("Desktop programs: couldn't list them: $it") }.getOrDefault(emptyList())
                    .map { Entry(it.name, it.icon ?: activity.getDrawable(android.R.drawable.sym_def_app_icon), null, null, it) }
            main.post { programs = desk; build() }
        }.start()
    }

    private fun build() {
        val q = search.text.toString().trim().lowercase()
        val out = mutableListOf<Line>()
        fun rows(entries: List<Entry>) = entries.chunked(columns).forEach { out += Line.Apps(it) }
        if (q.isNotEmpty()) {
            // Search: every app that's open to see (a locked profile's are hidden), A to Z.
            val found = (personal + profiles.filter { !it.locked }.flatMap { it.apps } + programs)
                .filter { q in it.label.lowercase() || (it.program?.words?.lowercase()?.contains(q) ?: false) }
                .sortedBy { it.label.lowercase() }
            rows(found)
            if (found.isEmpty()) out += Line.Note("No apps match \"${search.text.trim()}\"")
        } else {
            if (programs.isNotEmpty()) out += Line.Title("ANDROID APPS", true)
            rows(personal)
            for (p in profiles) {
                out += Line.Header(p)
                rows(p.apps)
            }
            if (programs.isNotEmpty()) {
                out += Line.Title("DESKTOP PROGRAMS", true)
                // Categories A to Z, Other last.
                for ((cat, apps) in programs.groupBy { it.program!!.category }.toSortedMap(
                        compareBy<String>({ it == DesktopPrograms.OTHER }, { it }))) {
                    out += Line.Title(cat.uppercase(), false)
                    rows(apps)
                }
            }
        }
        lines = out
        adapter.notifyDataSetChanged()
    }

    /** Lock or unlock (Private Space), pause or turn on (Work). Unlocking asks for the phone's lock screen. */
    private fun setLocked(p: Profile, lock: Boolean) {
        runCatching { users.requestQuietModeEnabled(lock, p.user) }
            .onSuccess { AppLog.i("Phone apps: ${if (p.private) "Private Space" else "Work profile"} ${if (lock) "locked" else "unlocking"}") }
            .onFailure { AppLog.i("Phone apps: couldn't ${if (lock) "lock" else "unlock"} a profile: $it") }
        later()
    }

    private fun launchOptions() =
        ActivityOptions.makeBasic().setLaunchDisplayId(
            (if (Build.VERSION.SDK_INT >= 30) activity.display?.displayId else null) ?: android.view.Display.DEFAULT_DISPLAY).toBundle()

    /** The Private Space's page in Android's settings, as Launcher3 opens it. */
    private fun privateSettings(user: UserHandle) {
        val tries = listOf(
            Intent("android.intent.action.SAFETY_CENTER").putExtra(":settings:fragment_args_key", "AndroidPrivateSpace_personal"),
            Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS),
        )
        for (i in tries) {
            if (runCatching { activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), launchOptions()) }.isSuccess) return
        }
        AppLog.i("Phone apps: no Private Space settings to open for $user")
    }

    private fun appInfo(e: Entry) {
        val info = e.info ?: return
        val user = e.user ?: return
        runCatching { launcher.startAppDetailsActivity(info.componentName, user, null, launchOptions()) }
            .onFailure { AppLog.i("Phone apps: couldn't show ${info.componentName.packageName}'s info: $it") }
    }

    private fun open(e: Entry) {
        e.program?.let { p ->
            // A desktop program starts on the desktop: off the main thread, as it's a new process.
            Thread { if (!DesktopPrograms.launch(p)) main.post {
                android.widget.Toast.makeText(activity, "${p.name} couldn't start", android.widget.Toast.LENGTH_SHORT).show()
            } }.start()
            // On the phone's desktop the drawer goes, so its window shows.
            if (onDesktop) main.postDelayed({ if (isOpen) close() }, 300)
            return
        }
        val info = e.info ?: return
        val user = e.user ?: return
        // On the screen the drawer is on: the phone's, never the monitor.
        try {
            launcher.startMainActivity(info.componentName, user, null, launchOptions())
            AppLog.i("Phone apps: opened ${info.componentName.packageName}")
        } catch (ex: Exception) {
            AppLog.i("Phone apps: couldn't open ${info.componentName.packageName}: $ex")
            return
        }
        // On the desktop, coming back from the app lands on Plasma, not here.
        if (onDesktop) main.postDelayed({ if (isOpen) close() }, 300)
    }

    companion object {
        /** Both pages' see-through tint over the drawer's veil (the blurred desktop): the DD menu's glass. */
        val PAGE_TINT get() = (P_BG and 0x00FFFFFF) or (0x80 shl 24)
        /** The pager's height at the bottom; each page keeps that much room. */
        const val INDICATOR_DP = 26
    }
}

/** The flavour's background (Party's near-black or Sober's graphite), for tints. */
private val P_BG get() = io.deskdroid.app.ui.Party.BG
