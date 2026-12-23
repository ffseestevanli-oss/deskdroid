package io.deskdroid.app.ui

import android.app.Activity
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import io.deskdroid.app.Flavor
import io.deskdroid.app.R

/**
 * "Choose your flavor": the first screen of a new install, and Settings › Style
 * later. Party (colourful, selected at first) and Sober (clean), both featured.
 * A tap previews the pick on this screen at once; the button saves it, which
 * sets the phone app's look and, at the desktop's next start, its theme.
 */
class FlavorScreen(a: Activity, n: Navigator, private val again: Boolean = false) : Screen(a, n) {
    private val saved = Flavor.get(a)
    private var picked = if (again) saved else Flavor.PARTY

    override fun build(): android.view.View {
        // The pick first, so everything below (glows included) is drawn in it.
        Flavor.preview(picked)
        tintBars()
        return content()
    }

    private fun content() = page(listOf(Triple(0.92f, 0.06f, Party.PINK), Triple(0.05f, 0.95f, Party.CYAN), Triple(0.95f, 0.7f, Party.PURPLE)), top = 56) {
        if (again) addView(backButton())
        addView(ui.row(10) {
            addView(ImageView(c).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(c.dp(30), c.dp(30)))
            addView(ui.text("DESKDROID", 15f, Party.TEXT_SOFT).apply { typeface = Party.orbitron(c, 700); letterSpacing = 0.04f })
        })
        addView(ui.column(6) {
            addView(ui.heading("Welcome to", 30f))
            addView(ui.rainbowTitle("DeskDroid!", 34f))
            addView(ui.text("Your computer in your pocket!", 17f, Party.TEXT_SOFT, 500))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(14) })
        addView(ui.text("Choose your flavor!", 15f, Party.ACCENT).apply { typeface = Party.orbitron(c, 700) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(6) })
        addView(option(Flavor.PARTY, R.drawable.flavor_party, "DeskDroid Party", "A Colorful, Beautiful Desktop",
            "Recommended for colorful people!"), LinearLayout.LayoutParams(-1, -2))
        addView(option(Flavor.SOBER, R.drawable.flavor_sober, "DeskDroid Sober", "A Clean, Beautiful Desktop",
            "Recommended for a gorgeous, clean feel!"), LinearLayout.LayoutParams(-1, -2))
        spacer()
        val label = if (again) (if (picked == saved) "Keep it" else "Switch") else if (picked == Flavor.PARTY) "Let's party" else "Let's go"
        addView(ui.primaryButton(label) { done() }, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text(if (again) "The desktop changes the next time it starts." else "You can switch any time in Settings › Style.",
            12f, Party.DIM).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun option(flavor: String, preview: Int, title: String, sub: String, note: String) = ui.row(12) {
        val on = flavor == picked
        setPadding(c.dp(12), c.dp(14), c.dp(14), c.dp(14))
        background = ChamferDrawable(
            c.dp(12f), fill = if (on) Party.CARD_ON else (Party.CARD and 0x00FFFFFF) or (0xD0 shl 24),
            stroke = if (on) Party.ACCENT else Party.BORDER, strokeWidth = c.dp(if (on) 1.5f else 1f),
            cutBottomRight = false, accent = if (on) Party.ACCENT else null, accentEdge = Gravity.TOP, accentWidth = c.dp(3f)
        )
        addView(FrameLayout(c).apply {
            background = ChamferDrawable(c.dp(6f), stroke = Party.BORDER, strokeWidth = c.dp(1f), cutBottomRight = false)
            setPadding(c.dp(1), c.dp(1), c.dp(1), c.dp(1))
            addView(ImageView(c).apply { setImageResource(preview); scaleType = ImageView.ScaleType.CENTER_CROP },
                FrameLayout.LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(c.dp(112), c.dp(78)))
        addView(ui.column(3) {
            addView(ui.text(title, 15f, Party.TEXT).apply { typeface = Party.orbitron(c, 700) })
            addView(ui.text(sub, 13.5f, Party.TEXT_SOFT))
            addView(ui.text(note, 12.5f, Party.ACCENT, 600))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(Radio(c, on), LinearLayout.LayoutParams(c.dp(22), c.dp(22)).apply { gravity = Gravity.TOP })
        isClickable = true
        contentDescription = "$title. $sub. $note"
        setOnClickListener { if (picked != flavor) { picked = flavor; nav.replace(this@FlavorScreen) } }
    }

    private fun tintBars() {
        activity.window.statusBarColor = Party.BG
        activity.window.navigationBarColor = Party.BG
        activity.window.decorView.setBackgroundColor(Party.BG)
    }

    private fun done() {
        Flavor.set(c, picked)
        tintBars()
        if (again) nav.back() else nav.replace(KeepRunningScreen(activity, nav))
    }

    // Back from Settings › Style without saving: the saved look again.
    override fun onHide() { if (Flavor.get(c) != saved && !Flavor.chosenNow) { Flavor.preview(saved); tintBars() } }

    private class Radio(c: android.content.Context, private val on: Boolean) : android.view.View(c) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: android.graphics.Canvas) {
            val r = width / 2f; val s = context.dp(1.5f)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = s
            paint.color = if (on) Party.ACCENT else 0x55FFFFFF
            canvas.drawCircle(r, r, r - s, paint)
            if (on) {
                paint.style = android.graphics.Paint.Style.FILL
                canvas.drawCircle(r, r, r * 0.45f, paint)
            }
        }
    }
}
