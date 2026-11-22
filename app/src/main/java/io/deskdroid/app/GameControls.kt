package io.deskdroid.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import io.deskdroid.app.ui.Party as P
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Game controls: an on-screen gamepad over the desktop for games that want a
 * keyboard and mouse (Wine, Steam, native Linux games). A joystick on the left
 * holds W/A/S/D (or the arrow keys) the way fingers on a keyboard do, buttons
 * hold their keys, and the free part of the screen is the mouse: in LOOK
 * presets a drag there turns the camera (relative motion, which reaches games
 * that lock the pointer: NativeDesk.nativeRelative) and a tap clicks; in POINT
 * presets a touch there is a left click and drag where the finger is (menus).
 *
 * Presets (PRESETS) are a layout per game; the one in use and any buttons
 * moved in edit mode are kept in the "game_controls" preferences. It comes up
 * with two thumbs swiped up from the bottom corners together (or the DD
 * menu's Game controls tile) and goes away with three fingers swiped down,
 * which while it's up does that instead of the gesture's own action.
 *
 * Keys and buttons reach the desktop exactly like a real keyboard's and
 * mouse's (nativeKey with Android key codes, down and up separately), so a
 * held key stays held. Several controls may share a key: it goes down with
 * the first and up with the last. Everything is let go when the controls
 * hide or DeskDroid loses the screen (releaseAll).
 */
object GameControls {
    // Not keys: the mouse's buttons and wheel, as a button's "key".
    const val MOUSE_LEFT = -1
    const val MOUSE_RIGHT = -2
    const val MOUSE_MIDDLE = -3
    const val WHEEL_UP = -4
    const val WHEEL_DOWN = -5

    enum class Mode { HOLD, TOGGLE }
    enum class Shape { ROUND, CHIP }
    enum class Free { LOOK, POINT }

    /**
     * A button at (x, y), fractions of the screen, its centre; size is its
     * radius in dp (a chip: half its height, and w its width in dp). HOLD
     * keeps the key down while the finger stays; TOGGLE presses it on one
     * tap and lets go on the next (a menu that's open while held). mods
     * go down before the key and up after it (Ctrl+Z).
     */
    class Button(val id: String, val label: String, val sub: String, val key: Int, val x: Float, val y: Float,
                 val size: Float, val accent: Int, val mode: Mode = Mode.HOLD, val shape: Shape = Shape.ROUND, val w: Float = 0f,
                 val mods: IntArray = IntArray(0))

    /**
     * The joystick: its keys for up, left, down and right (0: none), and
     * rim, held while the thumb pushes past the edge or latched with a
     * double tap (Shift to run, Ctrl to sprint; 0: none).
     */
    class Stick(val x: Float, val y: Float, val radius: Float, val up: Int, val left: Int, val down: Int, val right: Int,
                val rim: Int = 0, val rimLabel: String = "", val labels: List<String> = listOf("W", "A", "S", "D"))

    class Preset(val id: String, val name: String, val stick: Stick, val buttons: List<Button>, val free: Free,
                 val lookSpeed: Float = 1.6f, val hint: String = "", val freeLabel: String = "DRAG TO LOOK · TAP TO CLICK")

    // Layouts are drawn on a 2400 × 1080 phone in landscape (the mockup), 2.6 px a dp.
    private fun fx(px: Int) = px / 2400f
    private fun fy(px: Int) = px / 1080f
    private fun r(px: Int) = px / 2.6f
    private fun round(id: String, label: String, sub: String, key: Int, x: Int, y: Int, rad: Int, accent: Int, mode: Mode = Mode.HOLD) =
        Button(id, label, sub, key, fx(x), fy(y), r(rad), accent, mode)
    // A chip in the top bar: its left edge at x px, w px wide.
    private fun chip(id: String, label: String, key: Int, x: Int, w: Int, accent: Int, mode: Mode = Mode.HOLD, y: Int = 59,
                     mods: IntArray = IntArray(0)) =
        Button(id, label, "", key, fx(x + w / 2), fy(y), r(35), accent, mode, Shape.CHIP, r(w), mods)
    // Around the big button at (cx, cy): a ring of buttons, a at degrees (180 left, 270 up).
    private fun ring(cx: Int, cy: Int, dist: Int, a: Double) =
        Pair((cx + Math.cos(Math.toRadians(a)) * dist).toInt(), (cy + Math.sin(Math.toRadians(a)) * dist).toInt())
    private fun ringBtn(id: String, label: String, sub: String, key: Int, a: Double, accent: Int, rad: Int = 66,
                        mode: Mode = Mode.HOLD, cx: Int = 2170, cy: Int = 830, dist: Int = 250) =
        ring(cx, cy, dist, a).let { (x, y) -> round(id, label, sub, key, x, y, rad, accent, mode) }
    private fun numberChips(n: Int, from: Int = 280, w: Int = 74): List<Button> {
        val accents = listOf(P.GREEN, P.YELLOW, P.ORANGE, P.PURPLE, P.CYAN, P.PINK, P.GREEN, P.YELLOW, P.ORANGE)
        return (1..n).map { chip("n$it", "$it", KeyEvent.KEYCODE_0 + it, from + (it - 1) * (w + 12), w, accents[it - 1]) }
    }
    private val WASD = Stick(fx(330), fy(770), r(215), KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D)
    private fun arrows(rim: Int = 0, rimLabel: String = "", up: Int = KeyEvent.KEYCODE_DPAD_UP, down: Int = KeyEvent.KEYCODE_DPAD_DOWN,
                       labels: List<String> = listOf("▲", "◀", "▼", "▶")) =
        Stick(fx(330), fy(770), r(215), up, KeyEvent.KEYCODE_DPAD_LEFT, down, KeyEvent.KEYCODE_DPAD_RIGHT, rim, rimLabel, labels)
    private fun escTab() = listOf(chip("esc", "ESC", KeyEvent.KEYCODE_ESCAPE, 24, 110, P.PINK), chip("tab", "TAB", KeyEvent.KEYCODE_TAB, 146, 110, P.CYAN))
    private fun mouse(lmb: String, rmb: String) = listOf(
        round("lmb", "LMB", lmb, MOUSE_LEFT, 1700, 930, 74, P.PINK),
        round("rmb", "RMB", rmb, MOUSE_RIGHT, 1700, 760, 58, P.CYAN),
    )
    private fun wheel() = listOf(
        round("wup", "▲", "wheel", WHEEL_UP, 1530, 740, 46, P.PURPLE),
        round("wdn", "▼", "wheel", WHEEL_DOWN, 1530, 880, 46, P.PURPLE),
    )

    val PRESETS = listOf(
        Preset("default", "WASD · Default", Stick(WASD.x, WASD.y, WASD.radius, WASD.up, WASD.left, WASD.down, WASD.right,
            KeyEvent.KEYCODE_SHIFT_LEFT, "SHIFT"),
            escTab() + numberChips(4) + mouse("fire", "aim") + listOf(
                round("space", "SPACE", "jump", KeyEvent.KEYCODE_SPACE, 2170, 830, 118, P.PINK),
                ringBtn("e", "E", "use", KeyEvent.KEYCODE_E, 180.0, P.CYAN),
                ringBtn("r", "R", "reload", KeyEvent.KEYCODE_R, 210.0, P.ORANGE),
                ringBtn("f", "F", "action", KeyEvent.KEYCODE_F, 240.0, P.GREEN),
                ringBtn("q", "Q", "alt", KeyEvent.KEYCODE_Q, 270.0, P.PURPLE),
                round("c", "C", "crouch", KeyEvent.KEYCODE_C, 640, 930, 62, P.GREEN),
            ), Free.LOOK),

        // Garry's Mod's own defaults: Shift sprints, Ctrl ducks, E uses, R
        // reloads, Q the spawn menu and C the context menu (held in the game,
        // a tap on and a tap off here so the other hand can click in them),
        // Z undoes, V noclips, F the flashlight, the wheel switches weapons
        // and pulls or pushes what the physics gun holds.
        Preset("gmod", "Garry's Mod", Stick(WASD.x, WASD.y, WASD.radius, WASD.up, WASD.left, WASD.down, WASD.right,
            KeyEvent.KEYCODE_SHIFT_LEFT, "SPRINT"),
            escTab() + numberChips(6) + mouse("fire", "alt fire") + wheel() + listOf(
                chip("flash", "F", KeyEvent.KEYCODE_F, 830, 74, P.YELLOW),
                chip("chat", "CHAT", KeyEvent.KEYCODE_Y, 916, 110, P.CYAN),
                round("space", "SPACE", "jump", KeyEvent.KEYCODE_SPACE, 2170, 830, 118, P.PINK),
                ringBtn("e", "E", "use", KeyEvent.KEYCODE_E, 180.0, P.CYAN),
                ringBtn("r", "R", "reload", KeyEvent.KEYCODE_R, 210.0, P.ORANGE),
                ringBtn("v", "V", "noclip", KeyEvent.KEYCODE_V, 240.0, P.GREEN),
                ringBtn("ctrl", "CTRL", "crouch", KeyEvent.KEYCODE_CTRL_LEFT, 270.0, P.PURPLE),
                round("q", "Q", "spawn menu", KeyEvent.KEYCODE_Q, 650, 930, 66, P.PINK, Mode.TOGGLE),
                round("c", "C", "context", KeyEvent.KEYCODE_C, 690, 760, 56, P.CYAN, Mode.TOGGLE),
                round("z", "Z", "undo", KeyEvent.KEYCODE_Z, 830, 960, 54, P.ORANGE),
            ), Free.LOOK, hint = "Q and C stay open until tapped again"),

        // Minecraft (Java Edition) defaults: Ctrl sprints, Shift sneaks
        // (a toggle here), E the inventory, Q drops, F swaps hands, the wheel
        // and 1-9 pick from the hotbar, T chats, F5 changes the view.
        Preset("minecraft", "Minecraft", Stick(WASD.x, WASD.y, WASD.radius, WASD.up, WASD.left, WASD.down, WASD.right,
            KeyEvent.KEYCODE_CTRL_LEFT, "SPRINT"),
            escTab() + numberChips(9, w = 66) + mouse("mine", "use / place") + wheel() + listOf(
                chip("chat", "T", KeyEvent.KEYCODE_T, 1050, 66, P.CYAN),
                chip("view", "F5", KeyEvent.KEYCODE_F5, 1128, 80, P.PURPLE),
                round("space", "SPACE", "jump", KeyEvent.KEYCODE_SPACE, 2170, 830, 118, P.PINK),
                ringBtn("e", "E", "inventory", KeyEvent.KEYCODE_E, 180.0, P.CYAN),
                ringBtn("q", "Q", "drop", KeyEvent.KEYCODE_Q, 210.0, P.ORANGE),
                ringBtn("f", "F", "swap hand", KeyEvent.KEYCODE_F, 240.0, P.GREEN),
                ringBtn("sneak", "SHIFT", "sneak", KeyEvent.KEYCODE_SHIFT_LEFT, 270.0, P.PURPLE, mode = Mode.TOGGLE),
            ), Free.LOOK, hint = "Sneak stays on until tapped again"),

        // SuperTuxKart's defaults: the arrows drive, Space fires, N is nitro,
        // V drifts (skid), B looks back, Backspace rescues. The stick steers;
        // gas and brake are buttons, so the thumb can steer and the other
        // hand hold the gas. Menus take taps where the finger is.
        Preset("supertuxkart", "SuperTuxKart",
            arrows(up = 0, down = 0, labels = listOf("", "◀", "", "▶")),
            listOf(chip("esc", "ESC", KeyEvent.KEYCODE_ESCAPE, 24, 110, P.PINK),
                chip("enter", "ENTER", KeyEvent.KEYCODE_ENTER, 146, 130, P.GREEN),
                chip("rescue", "RESCUE", KeyEvent.KEYCODE_DEL, 288, 150, P.ORANGE),
                round("gas", "GAS", "", KeyEvent.KEYCODE_DPAD_UP, 2170, 830, 118, P.GREEN),
                round("brake", "BRAKE", "reverse", KeyEvent.KEYCODE_DPAD_DOWN, 1900, 930, 80, P.RED),
                ringBtn("drift", "V", "drift", KeyEvent.KEYCODE_V, 205.0, P.CYAN, rad = 70, dist = 270),
                ringBtn("fire", "FIRE", "", KeyEvent.KEYCODE_SPACE, 240.0, P.PINK, rad = 66, dist = 270),
                ringBtn("nitro", "N", "nitro", KeyEvent.KEYCODE_N, 275.0, P.YELLOW, rad = 62, dist = 270),
                round("back", "B", "look back", KeyEvent.KEYCODE_B, 1660, 940, 56, P.PURPLE),
            ), Free.POINT),

        // ReTux's defaults (retux.py): arrows or WASD move, Up also climbs and
        // enters doors, Space jumps, Ctrl is the action (grab, throw, run),
        // Shift sneaks, Tab the menu, Enter pauses.
        Preset("retux", "ReTux", arrows(),
            listOf(chip("esc", "ESC", KeyEvent.KEYCODE_ESCAPE, 24, 110, P.PINK),
                chip("menu", "MENU", KeyEvent.KEYCODE_TAB, 146, 130, P.CYAN),
                chip("pause", "PAUSE", KeyEvent.KEYCODE_ENTER, 288, 140, P.GREEN),
                round("jump", "JUMP", "space", KeyEvent.KEYCODE_SPACE, 2170, 830, 118, P.PINK),
                ringBtn("action", "CTRL", "action", KeyEvent.KEYCODE_CTRL_LEFT, 195.0, P.ORANGE, rad = 80, dist = 270),
                ringBtn("sneak", "SHIFT", "sneak", KeyEvent.KEYCODE_SHIFT_LEFT, 250.0, P.PURPLE, rad = 66, dist = 270),
            ), Free.POINT),

        // Bonk!, the GMod prop modeler (its guide's key tables, cpp/guide.inc):
        // hold G to grab, S to size, R to rotate, Shift to carry a copy, each
        // while the mouse moves; Alt flips the axis lock, Ctrl keeps
        // proportions. W/A/S/D fly the 3D view with Q/E down and up, Z is
        // mouselook, 1-6 the tools. The free area is a touchpad: a drag moves
        // the mouse (no button, so G, S and R follow it), a tap clicks; hold
        // LMB with one thumb and drag with the other to drag-select or move.
        Preset("bonk", "Bonk!", Stick(WASD.x, WASD.y, WASD.radius, WASD.up, WASD.left, WASD.down, WASD.right,
            KeyEvent.KEYCODE_SHIFT_LEFT, "FAST"),
            listOf(chip("esc", "ESC", KeyEvent.KEYCODE_ESCAPE, 24, 110, P.PINK)) + numberChips(6) + listOf(
                chip("del", "DEL", KeyEvent.KEYCODE_FORWARD_DEL, 830, 100, P.RED),
                chip("undo", "UNDO", KeyEvent.KEYCODE_Z, 942, 116, P.ORANGE, mods = intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT)),
                chip("redo", "REDO", KeyEvent.KEYCODE_Z, 1070, 116, P.ORANGE,
                    mods = intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_SHIFT_LEFT)),
                chip("look", "Z", KeyEvent.KEYCODE_Z, 1198, 74, P.CYAN),
                chip("hide", "H", KeyEvent.KEYCODE_H, 1284, 74, P.PURPLE),
                chip("join", "J", KeyEvent.KEYCODE_J, 1370, 74, P.GREEN),
                chip("tex", "T", KeyEvent.KEYCODE_T, 1456, 74, P.YELLOW),
                round("grab", "G", "grab", KeyEvent.KEYCODE_G, 2170, 830, 118, P.PINK),
                ringBtn("size", "S", "size", KeyEvent.KEYCODE_S, 180.0, P.CYAN),
                ringBtn("rotate", "R", "rotate", KeyEvent.KEYCODE_R, 210.0, P.ORANGE),
                ringBtn("copy", "SHIFT", "copy", KeyEvent.KEYCODE_SHIFT_LEFT, 240.0, P.GREEN),
                ringBtn("alt", "ALT", "axis / free", KeyEvent.KEYCODE_ALT_LEFT, 270.0, P.PURPLE),
                ringBtn("ctrl", "CTRL", "keep ratio", KeyEvent.KEYCODE_CTRL_LEFT, 150.0, P.YELLOW, rad = 58),
                round("down", "Q", "fly down", KeyEvent.KEYCODE_Q, 640, 940, 54, P.CYAN),
                round("up", "E", "fly up", KeyEvent.KEYCODE_E, 680, 790, 54, P.CYAN),
            ) + mouse("click", "look") + wheel(),
            Free.LOOK, lookSpeed = 1.2f, freeLabel = "DRAG TO MOVE THE MOUSE · TAP TO CLICK",
            hint = "Hold G, S or R and drag on the right to grab, size or rotate"),
    )

    private const val PREFS = "game_controls"
    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun preset(c: Context): Preset = prefs(c).getString("preset", null).let { id -> PRESETS.firstOrNull { it.id == id } ?: PRESETS[0] }
    fun setPreset(c: Context, id: String) = prefs(c).edit().putString("preset", id).apply()

    /** Controls moved in edit mode: id -> (x, y), fractions of the screen ("stick" is the joystick). */
    fun moved(c: Context, preset: String): MutableMap<String, Pair<Float, Float>> {
        val m = HashMap<String, Pair<Float, Float>>()
        try {
            val o = JSONObject(prefs(c).getString("moved_$preset", "{}")!!)
            for (k in o.keys()) o.getJSONArray(k).let { m[k] = Pair(it.getDouble(0).toFloat(), it.getDouble(1).toFloat()) }
        } catch (e: Exception) { AppLog.i("Game controls: couldn't read the $preset layout: $e") }
        return m
    }
    fun saveMoved(c: Context, preset: String, m: Map<String, Pair<Float, Float>>) {
        val o = JSONObject()
        for ((k, v) in m) o.put(k, JSONArray().put(v.first.toDouble()).put(v.second.toDouble()))
        prefs(c).edit().putString("moved_$preset", o.toString()).apply()
    }
}

/**
 * The controls themselves, drawn over the desktop. The activity hands it
 * every touch while it's shown (handle); each finger belongs to whatever it
 * landed on until it lifts: the stick, a button, the free area, or (edit
 * mode) the control it drags. [actions] does what the top bar's own chips
 * ask of the activity.
 */
class GameOverlay(c: Context, private val actions: Actions) : View(c) {
    interface Actions {
        fun keyboard()
        fun hidden()
        /** Where the desktop's (0, 0) is in this view, for POINT presets' clicks. */
        fun deskOrigin(): Pair<Float, Float>
    }

    private val d = c.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    var preset = GameControls.preset(c); private set
    private var moved = GameControls.moved(c, preset.id)
    private var editing = false

    // Keys and mouse buttons down, with how many controls hold each.
    private val keyHolds = HashMap<Int, Int>()
    private var buttons = 0
    private val buttonHolds = IntArray(3)
    private val toggled = HashSet<String>()

    // What each finger (Android's pointer id) holds.
    private sealed class Finger {
        class OnStick(var cx: Float, var cy: Float) : Finger()
        class OnButton(val b: GameControls.Button) : Finger()
        class Look(var x: Float, var y: Float, val downX: Float, val downY: Float, val at: Long, var moved: Boolean = false) : Finger()
        class Point : Finger()
        class Drag(val id: String, var dx: Float, var dy: Float) : Finger()
        class Sys(val what: String) : Finger()
    }
    private val fingers = HashMap<Int, Finger>()
    private var stickDirs = BooleanArray(4) // up, left, down, right as held
    private var rimHeld = false
    private var rimLatched = false
    private var lastStickTap = 0L
    private var stickDownAt = 0L
    private var thumbX = Float.NaN
    private var thumbY = Float.NaN
    private var stickCX = Float.NaN // where the stick is while a thumb is on it (it floats to the thumb)
    private var stickCY = Float.NaN

    // Three fingers swiped down together: hide.
    private val landed = HashMap<Int, Triple<Float, Float, Long>>()

    val active get() = visibility == VISIBLE

    init {
        visibility = GONE
        setWillNotDraw(false)
    }

    fun show() {
        preset = GameControls.preset(context)
        moved = GameControls.moved(context, preset.id)
        visibility = VISIBLE
        invalidate()
        android.widget.Toast.makeText(context, "Game controls: ${preset.name}. Swipe down with three fingers to hide." +
            if (preset.hint.isNotEmpty()) "\n${preset.hint}" else "", android.widget.Toast.LENGTH_LONG).show()
        AppLog.i("Game controls: shown (${preset.id})")
    }

    fun hide() {
        if (!active) return
        releaseAll()
        editing = false
        visibility = GONE
        AppLog.i("Game controls: hidden")
        actions.hidden()
    }

    /** Every key and button up, every finger forgotten (hiding, the screen going, focus lost). */
    fun releaseAll() {
        if (fingers.values.any { it is Finger.Point }) NativeDesk.releaseAll()
        for (code in keyHolds.keys) NativeDesk.nativeKey(code, 0, false)
        keyHolds.clear()
        if (buttons != 0) NativeDesk.nativeRelative(0f, 0f, 0)
        buttons = 0
        buttonHolds.fill(0)
        toggled.clear()
        fingers.clear()
        landed.clear()
        stickDirs = BooleanArray(4)
        rimHeld = false; rimLatched = false
        thumbX = Float.NaN; stickCX = Float.NaN
        if (active) invalidate()
    }

    private fun press(key: Int, down: Boolean) {
        when (key) {
            0 -> return
            GameControls.WHEEL_UP, GameControls.WHEEL_DOWN -> {
                if (down) NativeDesk.nativeScroll(0f, if (key == GameControls.WHEEL_UP) -120f else 120f, true)
                return
            }
            GameControls.MOUSE_LEFT, GameControls.MOUSE_RIGHT, GameControls.MOUSE_MIDDLE -> {
                val i = -key - 1
                buttonHolds[i] = (buttonHolds[i] + if (down) 1 else -1).coerceAtLeast(0)
                val bit = intArrayOf(1, 2, 4)[i]
                val now = if (buttonHolds[i] > 0) buttons or bit else buttons and bit.inv()
                if (now != buttons) { buttons = now; NativeDesk.nativeRelative(0f, 0f, buttons) }
                return
            }
        }
        val n = keyHolds[key] ?: 0
        if (down) {
            keyHolds[key] = n + 1
            if (n == 0) NativeDesk.nativeKey(key, 0, true)
        } else if (n > 0) {
            if (n == 1) { keyHolds.remove(key); NativeDesk.nativeKey(key, 0, false) } else keyHolds[key] = n - 1
        }
    }

    /** A button's key, with its modifiers around it. */
    private fun pressButton(b: GameControls.Button, down: Boolean) {
        if (down) { b.mods.forEach { press(it, true) }; press(b.key, true) }
        else { press(b.key, false); b.mods.reversed().forEach { press(it, false) } }
    }

    // ---- layout

    private fun bx(b: GameControls.Button) = (moved[b.id]?.first ?: b.x) * width
    private fun by(b: GameControls.Button) = (moved[b.id]?.second ?: b.y) * height
    private fun stickX() = (moved["stick"]?.first ?: preset.stick.x) * width
    private fun stickY() = (moved["stick"]?.second ?: preset.stick.y) * height
    private val stickR get() = preset.stick.radius * d

    private fun hit(b: GameControls.Button, x: Float, y: Float): Boolean {
        val cx = bx(b); val cy = by(b); val slop = 6 * d
        return if (b.shape == GameControls.Shape.CHIP) abs(x - cx) <= b.w * d / 2 + slop && abs(y - cy) <= b.size * d + slop
        else hypot(x - cx, y - cy) <= b.size * d + slop
    }

    // The top bar's own chips, from the right: edit, hide, keyboard, then the preset's name.
    private fun sysChips(): List<Pair<String, RectF>> {
        val h = 26 * d; val top = 9 * d; val w = 28 * d; val gap = 5 * d
        var right = width - 9 * d
        val list = mutableListOf<Pair<String, RectF>>()
        for (what in listOf("edit", "hide", "keyboard")) {
            list += what to RectF(right - w, top, right, top + h); right -= w + gap
        }
        val name = if (editing) "RESET LAYOUT" else preset.name.uppercase()
        val nw = maxOf(150 * d, text(13f).measureText(name) + 40 * d)
        right -= 6 * d
        list += "preset" to RectF(right - nw, top, right, top + h)
        return list
    }

    // The stick's zone: a thumb landing in it (not on a button) takes the stick there.
    private fun inStickZone(x: Float, y: Float) =
        hypot(x - stickX(), y - stickY()) <= stickR * 1.25f ||
            (x < width * 0.36f && y > height * 0.38f)

    // ---- touch

    /** Every touch while shown. */
    fun handle(e: MotionEvent): Boolean {
        val act = e.actionMasked
        when (act) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                down(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime)
                landed[e.getPointerId(i)] = Triple(e.getX(i), e.getY(i), e.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) move(e.getPointerId(i), e.getX(i), e.getY(i))
                if (threeDown(e)) { hide(); return true }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val i = e.actionIndex
                up(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime)
                landed.remove(e.getPointerId(i))
            }
            MotionEvent.ACTION_CANCEL -> { for (id in fingers.keys.toList()) up(id, Float.NaN, Float.NaN, e.eventTime); landed.clear() }
        }
        return true
    }

    /** Three fingers that landed together moved down together, far enough. */
    private fun threeDown(e: MotionEvent): Boolean {
        if (e.pointerCount != 3 || landed.size != 3) return false
        val times = landed.values.map { it.third }
        if (times.maxOrNull()!! - times.minOrNull()!! > 400) return false
        for (i in 0 until 3) {
            val (x0, y0, _) = landed[e.getPointerId(i)] ?: return false
            val dy = e.getY(i) - y0
            if (dy < 64 * d || abs(e.getX(i) - x0) > dy) return false
        }
        return true
    }

    private fun down(id: Int, x: Float, y: Float, t: Long) {
        sysChips().firstOrNull { it.second.contains(x, y) }?.let { fingers[id] = Finger.Sys(it.first); invalidate(); return }
        val b = preset.buttons.lastOrNull { hit(it, x, y) }
        if (editing) {
            if (b != null) fingers[id] = Finger.Drag(b.id, bx(b) - x, by(b) - y)
            else if (hypot(x - stickX(), y - stickY()) <= stickR) fingers[id] = Finger.Drag("stick", stickX() - x, stickY() - y)
            return
        }
        if (b != null) {
            fingers[id] = Finger.OnButton(b)
            if (b.mode == GameControls.Mode.TOGGLE) {
                if (b.id in toggled) { toggled -= b.id; pressButton(b, false) } else { toggled += b.id; pressButton(b, true) }
            } else pressButton(b, true)
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            invalidate()
            return
        }
        if (fingers.values.none { it is Finger.OnStick } && inStickZone(x, y)) {
            // A double tap latches the rim key (run), another lets it go.
            val s = preset.stick
            if (s.rim != 0 && t - lastStickTap < 300) {
                rimLatched = !rimLatched
                if (rimLatched && !rimHeld) press(s.rim, true)
                if (!rimLatched && !rimHeld) press(s.rim, false)
            }
            stickDownAt = t
            // The stick floats to the thumb (only inside its own circle it stays put).
            val home = hypot(x - stickX(), y - stickY()) <= stickR
            stickCX = if (home) stickX() else x
            stickCY = if (home) stickY() else y
            fingers[id] = Finger.OnStick(stickCX, stickCY)
            stick(x, y)
            return
        }
        if (preset.free == GameControls.Free.LOOK) {
            if (fingers.values.none { it is Finger.Look }) fingers[id] = Finger.Look(x, y, x, y, t)
        } else if (fingers.values.none { it is Finger.Point }) {
            fingers[id] = Finger.Point()
            val (ox, oy) = actions.deskOrigin()
            NativeDesk.nativePointer(x - ox, y - oy, 0)
            NativeDesk.nativePointer(x - ox, y - oy, 1)
        }
    }

    private fun move(id: Int, x: Float, y: Float) {
        when (val f = fingers[id] ?: return) {
            is Finger.OnStick -> stick(x, y)
            is Finger.Look -> {
                val dx = x - f.x; val dy = y - f.y
                if (!f.moved && hypot(x - f.downX, y - f.downY) > 10 * d) f.moved = true
                if (f.moved && (dx != 0f || dy != 0f)) NativeDesk.nativeRelative(dx * preset.lookSpeed, dy * preset.lookSpeed, buttons)
                f.x = x; f.y = y
            }
            is Finger.Point -> { val (ox, oy) = actions.deskOrigin(); NativeDesk.nativePointer(x - ox, y - oy, 1) }
            is Finger.Drag -> {
                moved[f.id] = Pair(((x + f.dx) / width).coerceIn(0.03f, 0.97f), ((y + f.dy) / height).coerceIn(0.05f, 0.97f))
                invalidate()
            }
            else -> {}
        }
    }

    private fun up(id: Int, x: Float, y: Float, t: Long) {
        when (val f = fingers.remove(id) ?: return) {
            is Finger.OnButton -> { if (f.b.mode == GameControls.Mode.HOLD) pressButton(f.b, false); invalidate() }
            is Finger.OnStick -> {
                if (t - stickDownAt < 200) lastStickTap = t
                setStick(BooleanArray(4), false)
                thumbX = Float.NaN; stickCX = Float.NaN
                invalidate()
            }
            is Finger.Look -> if (!f.moved && t - f.at < 250) {
                // A tap: a left click where the mouse is (fire, in a game).
                press(GameControls.MOUSE_LEFT, true)
                main.postDelayed({ press(GameControls.MOUSE_LEFT, false) }, 40)
            }
            is Finger.Point -> {
                val (ox, oy) = actions.deskOrigin()
                if (x.isNaN()) NativeDesk.releaseAll() else NativeDesk.nativePointer(x - ox, y - oy, 0)
            }
            is Finger.Drag -> GameControls.saveMoved(context, preset.id, moved)
            is Finger.Sys -> if (!x.isNaN()) sysChips().firstOrNull { it.first == f.what }?.takeIf { it.second.contains(x, y) }?.let { sys(f.what) }
        }
    }

    private fun sys(what: String) {
        when (what) {
            "hide" -> hide()
            "keyboard" -> actions.keyboard()
            "edit" -> {
                releaseAll()
                editing = !editing
                if (editing) android.widget.Toast.makeText(context, "Drag the controls where you want them, then tap ✎ again",
                    android.widget.Toast.LENGTH_SHORT).show()
                invalidate()
            }
            "preset" -> if (editing) {
                moved.clear(); GameControls.saveMoved(context, preset.id, moved); invalidate()
            } else pickPreset()
        }
    }

    private fun pickPreset() {
        releaseAll()
        val names = GameControls.PRESETS.map { it.name }.toTypedArray()
        android.app.AlertDialog.Builder(context)
            .setTitle("Game controls")
            .setSingleChoiceItems(names, GameControls.PRESETS.indexOf(preset)) { dlg, i ->
                GameControls.setPreset(context, GameControls.PRESETS[i].id)
                preset = GameControls.PRESETS[i]
                moved = GameControls.moved(context, preset.id)
                AppLog.i("Game controls: preset ${preset.id}")
                dlg.dismiss()
                invalidate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun stick(x: Float, y: Float) {
        val s = preset.stick
        val vx = x - stickCX; val vy = y - stickCY
        val len = hypot(vx, vy)
        val r = stickR
        val k = if (len > r) r / len else 1f
        thumbX = stickCX + vx * k; thumbY = stickCY + vy * k
        val dirs = BooleanArray(4)
        if (len > r * 0.22f) {
            val nx = vx / len; val ny = vy / len
            // 8 ways: each key's 135° around its direction, so diagonals hold two.
            dirs[0] = ny < -0.38f; dirs[2] = ny > 0.38f
            dirs[1] = nx < -0.38f; dirs[3] = nx > 0.38f
        }
        setStick(dirs, s.rim != 0 && len > r * 1.08f)
        invalidate()
    }

    private fun setStick(dirs: BooleanArray, rim: Boolean) {
        val s = preset.stick
        val keys = intArrayOf(s.up, s.left, s.down, s.right)
        // Let go first, then press: a turn from A to D never holds both.
        for (i in 0 until 4) if (stickDirs[i] && !dirs[i]) press(keys[i], false)
        for (i in 0 until 4) if (!stickDirs[i] && dirs[i]) press(keys[i], true)
        stickDirs = dirs
        if (rim != rimHeld && !rimLatched) press(s.rim, rim)
        rimHeld = rim
    }

    // ---- drawing (DD Party: dark glass, a coloured edge, Orbitron)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val texts = HashMap<Float, Paint>()
    private fun text(sp: Float, bold: Boolean = true): Paint = texts.getOrPut(if (bold) sp else -sp) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp * d
            textAlign = Paint.Align.CENTER
            typeface = if (bold) P.orbitron(context, 700) else P.chakra(context, 500)
        }
    }
    private fun alpha(c: Int, a: Int) = (c and 0xFFFFFF) or (a shl 24)

    private fun label(c: Canvas, s: String, x: Float, y: Float, sp: Float, color: Int, bold: Boolean = true) {
        val p = text(sp, bold); p.color = color
        c.drawText(s, x, y - (p.descent() + p.ascent()) / 2, p)
    }

    private fun chamfer(r: RectF, cut: Float) = Path().apply {
        moveTo(r.left + cut, r.top); lineTo(r.right, r.top); lineTo(r.right, r.bottom - cut)
        lineTo(r.right - cut, r.bottom); lineTo(r.left, r.bottom); lineTo(r.left, r.top + cut); close()
    }

    private fun held(b: GameControls.Button) = b.id in toggled || fingers.values.any { it is Finger.OnButton && it.b === b }

    override fun onDraw(c: Canvas) {
        if (editing) c.drawColor(0x55000000)
        if (preset.free == GameControls.Free.LOOK && !editing) {
            label(c, preset.freeLabel, width * 0.66f, height * 0.36f, 11f, 0x40FFFFFF)
        }
        drawStick(c)
        for (b in preset.buttons) drawButton(c, b)
        for ((what, r) in sysChips()) {
            val on = fingers.values.any { it is Finger.Sys && it.what == what } || (what == "edit" && editing)
            fill.color = if (on) 0xCC24102A.toInt() else 0x99101018.toInt()
            val path = chamfer(r, 4 * d)
            c.drawPath(path, fill)
            stroke.color = if (on) P.PINK else 0x55FFFFFF; stroke.strokeWidth = d
            c.drawPath(path, stroke)
            when (what) {
                "edit" -> label(c, if (editing) "✓" else "✎", r.centerX(), r.centerY(), 13f, Color.WHITE, false)
                "hide" -> label(c, "✕", r.centerX(), r.centerY(), 12f, Color.WHITE, false)
                "keyboard" -> label(c, "⌨", r.centerX(), r.centerY(), 14f, Color.WHITE, false)
                else -> {
                    val name = if (editing) "RESET LAYOUT" else preset.name.uppercase()
                    label(c, if (editing) name else "$name  ▾", r.centerX(), r.centerY(), 11f, P.TEXT)
                }
            }
        }
    }

    private fun drawStick(c: Canvas) {
        val s = preset.stick
        val cx = if (stickCX.isNaN()) stickX() else stickCX
        val cy = if (stickCX.isNaN()) stickY() else stickCY
        val r = stickR
        fill.color = 0x70101018
        c.drawCircle(cx, cy, r, fill)
        // The held directions' sectors.
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        fill.color = alpha(P.PINK, 0x40)
        val angles = floatArrayOf(-90f, 180f, 90f, 0f)
        for (i in 0 until 4) if (stickDirs[i]) c.drawArc(oval, angles[i] - 45f, 90f, true, fill)
        stroke.color = if (editing) P.PINK else 0x60FFFFFF; stroke.strokeWidth = 1.5f * d
        c.drawCircle(cx, cy, r, stroke)
        if (rimHeld || rimLatched) {
            stroke.color = P.YELLOW; stroke.strokeWidth = 3 * d
            c.drawCircle(cx, cy, r + 5 * d, stroke)
        }
        val off = floatArrayOf(0f, -1f, -1f, 0f, 0f, 1f, 1f, 0f)
        for (i in 0 until 4) {
            val lab = s.labels.getOrElse(i) { "" }
            if (lab.isEmpty()) continue
            label(c, lab, cx + off[i * 2] * r * 0.72f, cy + off[i * 2 + 1] * r * 0.72f, 17f, if (stickDirs[i]) P.PINK else 0xE6FFFFFF.toInt())
        }
        if (s.rim != 0) label(c, s.rimLabel + if (rimLatched) " ●" else "", cx, cy - r - 14 * d, 9f,
            if (rimHeld || rimLatched) P.YELLOW else 0x99FFFFFF.toInt())
        val tx = if (thumbX.isNaN()) cx else thumbX
        val ty = if (thumbX.isNaN()) cy else thumbY
        fill.color = 0xE6281230.toInt()
        c.drawCircle(tx, ty, r * 0.38f, fill)
        stroke.color = P.PINK; stroke.strokeWidth = 2 * d
        c.drawCircle(tx, ty, r * 0.38f, stroke)
    }

    private fun drawButton(c: Canvas, b: GameControls.Button) {
        val x = bx(b); val y = by(b); val on = held(b)
        if (b.shape == GameControls.Shape.CHIP) {
            val r = RectF(x - b.w * d / 2, y - b.size * d, x + b.w * d / 2, y + b.size * d)
            val path = chamfer(r, 5 * d)
            fill.color = if (on) 0xCC24102A.toInt() else 0x99101018.toInt()
            c.drawPath(path, fill)
            stroke.color = if (on) P.PINK else if (editing) alpha(P.PINK, 0xAA) else 0x55FFFFFF; stroke.strokeWidth = d
            c.drawPath(path, stroke)
            stroke.color = b.accent; stroke.strokeWidth = 2 * d
            c.drawLine(r.left + d, r.bottom - d, r.right - 6 * d, r.bottom - d, stroke)
            label(c, b.label, x, y, if (b.label.length > 4) 9f else 11f, P.TEXT)
            return
        }
        val rad = b.size * d
        if (on) { fill.color = alpha(b.accent, 0x50); c.drawCircle(x, y, rad + 5 * d, fill) }
        fill.color = if (on) 0xCC24102A.toInt() else 0x80101018.toInt()
        c.drawCircle(x, y, rad, fill)
        stroke.color = if (editing) alpha(P.PINK, 0xAA) else 0x50FFFFFF; stroke.strokeWidth = d
        c.drawCircle(x, y, rad, stroke)
        stroke.color = b.accent; stroke.strokeWidth = 2.5f * d
        c.drawArc(RectF(x - rad, y - rad, x + rad, y + rad), 20f, 140f, false, stroke)
        val fs = (b.size * 0.42f).coerceAtMost(18f) * if (b.label.length > 3) 0.75f else 1f
        label(c, b.label, x, y - if (b.sub.isNotEmpty()) rad * 0.12f else 0f, fs, P.TEXT)
        if (b.sub.isNotEmpty()) label(c, b.sub, x, y + rad * 0.42f, (b.size * 0.22f).coerceIn(8f, 11f), P.MUTED, false)
    }
}
