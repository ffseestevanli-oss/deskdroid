package io.deskdroid.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import io.deskdroid.app.AppLog
import io.deskdroid.app.BuildConfig
import io.deskdroid.app.Checks
import io.deskdroid.app.DesktopDefaults
import io.deskdroid.app.Edition
import io.deskdroid.app.GpuProfile
import io.deskdroid.app.InstallService
import io.deskdroid.app.InstallState
import io.deskdroid.app.InstallState.Step
import io.deskdroid.app.Paths
import io.deskdroid.app.Prefs
import io.deskdroid.app.R
import io.deskdroid.app.SessionService
import io.deskdroid.app.Storage
import io.deskdroid.app.VenusServer

/** One full-screen page of the launcher. MainActivity swaps between them. */
abstract class Screen(protected val activity: Activity, protected val nav: Navigator) {
    protected val ui = Ui(activity)
    protected val c = activity
    abstract fun build(): View
    open fun onShow() = Unit
    open fun onHide() = Unit

    /** Standard page: scrolling column with the mockups' padding. */
    protected fun page(glows: List<Triple<Float, Float, Int>>, top: Int = 44, block: LinearLayout.() -> Unit): View {
        val col = ui.column(14) {
            setPadding(c.dp(20), c.dp(top), c.dp(20), c.dp(28))
            block()
        }
        val scroll = ScrollView(c).apply {
            isFillViewport = true
            addView(col, FrameLayout.LayoutParams(-1, -2))
        }
        return ui.screen(glows, scroll)
    }

    protected fun backButton() = ImageView(c).apply {
        setImageResource(android.R.drawable.ic_media_previous)
        setColorFilter(Party.TEXT)
        contentDescription = "Back"
        setPadding(c.dp(10), c.dp(10), c.dp(10), c.dp(10))
        layoutParams = LinearLayout.LayoutParams(c.dp(44), c.dp(44))
        setOnClickListener { nav.back() }
    }
}

interface Navigator {
    fun go(screen: Screen)
    fun replace(screen: Screen)
    fun back()
    fun pickImageFile()
}

class WelcomeScreen(a: Activity, n: Navigator) : Screen(a, n) {
    override fun build() = page(listOf(Triple(0.1f, 0.3f, Party.PURPLE), Triple(0.95f, 0.45f, Party.CYAN)), top = 72) {
        gravity = Gravity.CENTER_HORIZONTAL
        spacer()
        addView(ui.logo(148), LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(ui.column(12) {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ui.text("WELCOME TO", 14f, Party.MUTED, 600).apply { letterSpacing = 0.3f })
            addView(ui.rainbowTitle("DeskDroid!", 40f))
            addView(ui.text("Your computer in your pocket!", 17f, Party.TEXT_SOFT, 600))
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(ui.column(8) {
            addView(ui.accentRow(Party.CYAN) { addView(ui.text("A full KDE Plasma desktop", 15f)) })
            addView(ui.accentRow(Party.GREEN) { addView(ui.text("Linux and Windows apps and games", 15f)) })
            addView(ui.accentRow(Party.PURPLE) { addView(ui.text("Monitor, keyboard, mouse, gamepad", 15f)) })
        }, LinearLayout.LayoutParams(-1, -2))
        spacer()
        addView(ui.primaryButton("Let's go") { nav.go(InstallScreen(activity, nav)) }, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("Free and open source · GPL-3.0", 13f, Party.MUTED).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2))
    }
}

class InstallScreen(a: Activity, n: Navigator) : Screen(a, n) {
    private var tier = "full"
    private var more = false
    private lateinit var cards: LinearLayout
    private lateinit var dl: TextView
    private lateinit var need: TextView
    private lateinit var free: TextView
    private lateinit var cta: TextView

    private val sizes = mapOf(
        "full" to Triple("~3.5 GB", "~12 GB", 12_000_000_000L),
        "light" to Triple("~1.2 GB", "~4 GB", 4_000_000_000L),
        "ultralite" to Triple("~0.6 GB", "~2 GB", 2_000_000_000L),
    )
    private val names = mapOf("full" to "Full", "light" to "Light", "ultralite" to "Ultra-lite")

    override fun build() = page(listOf(Triple(0.9f, 0.15f, Party.PINK))) {
        addView(backButton())
        addView(ui.column(6) {
            addView(ui.kicker("Step 1 / 3"))
            addView(ui.heading("Pick your loadout"))
            addView(ui.text("Both get you a Debian desktop with KDE Plasma. Add more later from Discover, Flathub included.",
                14f, Party.MUTED))
        })
        cards = ui.column(10)
        addView(cards, LinearLayout.LayoutParams(-1, -2))
        spacer()
        addView(ui.row(6) {
            dl = stat("DOWNLOAD", Party.ORANGE)
            need = stat("NEEDS", Party.CYAN)
            free = stat("FREE", Party.GREEN)
        }, LinearLayout.LayoutParams(-1, -2))
        cta = ui.primaryButton("Install Full") { start() }
        addView(cta, LinearLayout.LayoutParams(-1, -2))
        addView(ui.linkButton("Install from a file instead") { confirmFile() }, LinearLayout.LayoutParams(-1, -2))
        render()
    }

    private fun LinearLayout.stat(label: String, accent: Int): TextView {
        val value = ui.text("", 15f, Party.TEXT).apply { typeface = Party.orbitron(c) }
        addView(ui.weight(ui.column(2) {
            setPadding(c.dp(10), c.dp(8), c.dp(10), c.dp(8))
            background = ChamferDrawable(0f, fill = Party.SURFACE, cutTopLeft = false, cutBottomRight = false,
                accent = accent, accentEdge = Gravity.TOP, accentWidth = c.dp(2f))
            addView(ui.text(label, 12f, Party.MUTED).apply { letterSpacing = 0.08f })
            addView(value)
        }))
        return value
    }

    private fun render() {
        cards.removeAllViews()
        cards.addView(ui.card(tier == "full") {
            setOnClickListener { tier = "full"; render() }
            addView(ui.row(10) {
                addView(ui.text("FULL", 18f).apply { typeface = Party.orbitron(c); letterSpacing = 0.06f })
                addView(ui.text("RECOMMENDED", 10f, Party.BG, 700).apply {
                    letterSpacing = 0.14f
                    setPadding(c.dp(8), c.dp(2), c.dp(8), c.dp(2))
                    background = ChamferDrawable(0f, rainbowFill = true, cutTopLeft = false, cutBottomRight = false)
                })
                spacer()
                addView(ui.text("~3.5 GB", 13f, Party.MUTED))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(ui.text("Jump right in. Gaming and work apps ready to go.", 13f, Party.TEXT_SOFT))
            addView(chips(listOf(
                "Steam" to (Party.GREEN to 0xFFB8F5CF.toInt()), "Lutris" to (Party.PINK to 0xFFFFC2F0.toInt()),
                "GIMP" to (Party.YELLOW to 0xFFFFF0A8.toInt()), "LibreOffice" to (Party.CYAN to 0xFFB5E8FF.toInt()),
                "Firefox" to (Party.ORANGE to 0xFFFFD6A0.toInt()), "Box64 + Wine" to (Party.PURPLE to 0xFFD2C2FF.toInt()),
                "+ all of Light" to (0xFF3A3A55.toInt() to Party.MUTED),
            )))
        })
        cards.addView(ui.card(tier == "light") {
            setOnClickListener { tier = "light"; render() }
            addView(ui.row {
                addView(ui.text("LIGHT", 18f).apply { typeface = Party.orbitron(c); letterSpacing = 0.06f })
                spacer()
                addView(ui.text("~1.2 GB", 13f, Party.MUTED))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(ui.text("Just the desktop. Pick your own apps in Discover.", 13f, Party.TEXT_SOFT))
            addView(chips(listOf(
                "Plasma 6" to (Party.RED to 0xFFFFC2CC.toInt()), "Discover + Flathub" to (Party.CYAN to 0xFFB5E8FF.toInt()),
                "Files" to (0xFF3A3A55.toInt() to Party.MUTED), "Terminal" to (0xFF3A3A55.toInt() to Party.MUTED),
            )))
        })
        if (more) {
            cards.addView(ui.card(tier == "ultralite") {
                setOnClickListener { tier = "ultralite"; render() }
                addView(ui.row {
                    addView(ui.text("ULTRA-LITE", 16f).apply { typeface = Party.orbitron(c); letterSpacing = 0.06f })
                    spacer()
                    addView(ui.text("~0.6 GB", 13f, Party.MUTED))
                }, LinearLayout.LayoutParams(-1, -2))
                addView(ui.text("MATE desktop, ARM apps only. For older or low-storage phones.", 13f, Party.TEXT_SOFT))
            })
        } else {
            cards.addView(ui.text("…or there's this", 14f, Party.CYAN, 600).apply {
                minHeight = c.dp(40)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { more = true; render() }
            })
        }
        val (d, n, needBytes) = sizes.getValue(tier)
        dl.text = d
        need.text = n
        val freeBytes = Paths(c).files.usableSpace
        free.text = "%.0f GB".format(freeBytes / 1e9)
        free.setTextColor(if (freeBytes >= needBytes) Party.GREEN else Party.RED)
        cta.text = "INSTALL ${names.getValue(tier).uppercase()}"
    }

    private fun chips(items: List<Pair<String, Pair<Int, Int>>>) = FlowLayout(c, c.dp(5)).apply {
        for ((label, colors) in items) addView(ui.chip(label, colors.first, colors.second))
    }

    private fun start() {
        InstallService.startEdition(c, tier)
        nav.replace(InstallingScreen(activity, nav))
    }

    private fun confirmFile() {
        AlertDialog.Builder(c)
            .setTitle("Install from a file")
            .setMessage("Pick a DeskDroid system image (.tar.zst). Files you pick can't be checked for tampering, so only use ones you built or trust.")
            .setPositiveButton("Pick file") { _, _ -> nav.pickImageFile() }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

class InstallingScreen(a: Activity, n: Navigator) : Screen(a, n) {
    private lateinit var percent: TextView
    private lateinit var detail: TextView
    private lateinit var bar: SegmentedProgress
    private lateinit var steps: LinearLayout
    private lateinit var title: TextView
    private lateinit var action: TextView
    private val listener: (InstallState.Snapshot) -> Unit = { render(it) }

    private val stepInfo = listOf(
        Triple(Step.DOWNLOAD, "Download", "Resumes if the connection drops"),
        Triple(Step.VERIFY, "Verify", "Checks the image is genuine"),
        Triple(Step.UNPACK, "Unpack", "Sets up Debian and Plasma"),
        Triple(Step.ACCOUNT, "Create your account", "Uses your phone's language and time zone"),
    )

    override fun build() = page(listOf(Triple(0.5f, 0.15f, Party.PINK)), top = 96) {
        addView(ui.column(10) {
            addView(ui.kicker("Step 2 / 3"))
            title = ui.heading("Loading…")
            addView(title)
            addView(ui.row {
                percent = ui.text("0%", 64f).apply { typeface = Party.orbitron(c) }
                addView(percent)
                spacer()
                detail = ui.text("", 14f, Party.MUTED).apply { gravity = Gravity.END }
                addView(detail)
            }, LinearLayout.LayoutParams(-1, -2))
            bar = SegmentedProgress(c)
            addView(bar, LinearLayout.LayoutParams(-1, c.dp(22)))
        })
        steps = ui.column(6)
        addView(steps, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("Go do something else. We'll ping you when it's ready.", 14f, Party.MUTED))
        spacer()
        action = ui.outlineButton("Cancel", Party.TEXT) { onAction() }
        addView(action, LinearLayout.LayoutParams(-1, -2))
    }

    override fun onShow() = InstallState.listen(listener)
    override fun onHide() = InstallState.unlisten(listener)

    private fun render(s: InstallState.Snapshot) {
        val pct = (s.overall * 100).toInt()
        percent.text = "$pct%"
        bar.indeterminate = s.fraction < 0 && s.running
        bar.fraction = s.overall
        detail.text = s.error ?: s.detail
        detail.setTextColor(if (s.error != null) Party.RED else Party.MUTED)
        title.text = when (s.step) {
            Step.FAILED -> "Hit a snag"
            Step.DONE -> "Ready!"
            Step.IDLE -> "Paused"
            else -> "Loading…"
        }.uppercase()
        action.text = when (s.step) {
            Step.FAILED, Step.IDLE -> "Try again"
            Step.DONE -> "Continue"
            else -> "Cancel"
        }
        steps.removeAllViews()
        val current = stepInfo.indexOfFirst { it.first == s.step }.let { if (s.step == Step.DONE) stepInfo.size else it }
        stepInfo.forEachIndexed { i, (_, name, sub) ->
            val active = i == current
            val done = i < current
            val color = when { active -> Party.CYAN; done -> Party.GREEN; else -> Party.DIM }
            steps.addView(ui.accentRow(if (active || done) color else Party.BORDER, if (active) Party.SURFACE else Party.SURFACE_DIM) {
                addView(ui.text("%02d".format(i + 1), 13f, color).apply {
                    typeface = Party.orbitron(c); layoutParams = LinearLayout.LayoutParams(c.dp(22), -2)
                })
                addView(ui.column(2) {
                    addView(ui.text(if (done) "$name ✓" else name, 15f, if (active || done) Party.TEXT else Party.DIM, 700))
                    addView(ui.text(sub, 13f, if (active) Party.MUTED else Party.DIM))
                })
            }, LinearLayout.LayoutParams(-1, -2))
        }
        if (s.step == Step.DONE) Prefs.setPendingEdition(c, null)
    }

    private fun onAction() {
        val s = InstallState.current
        when {
            s.step == Step.DONE -> nav.replace(KeepRunningScreen(activity, nav))
            s.running -> InstallService.cancel(c)
            else -> {
                val edition = Prefs.pendingEdition(c)
                if (edition != null) InstallService.startEdition(c, edition)
                else nav.replace(InstallScreen(activity, nav))
            }
        }
    }
}

/**
 * DDHome's first-launch checklist: everything DeskDroid needs to run stably,
 * up front. A setting that's already on shows green with a check. Opened again
 * later from Settings and Home's Setup row (then Done instead of Continue).
 */
class KeepRunningScreen(a: Activity, n: Navigator) : Screen(a, n) {
    /** One checklist card. [actions] holds extra buttons, hidden once it's done. */
    private inner class Item(
        val check: Checks.Item,
        val title: String,
        val number: Int,
        val onTap: () -> Unit,
    ) {
        lateinit var view: LinearLayout
        lateinit var mark: TextView
        lateinit var status: TextView
        var actions: LinearLayout? = null
    }

    private val items = ArrayList<Item>()
    private lateinit var summaryCard: LinearLayout
    private lateinit var summaryTitle: TextView
    private lateinit var summaryText: TextView
    private lateinit var skipLink: TextView
    private lateinit var launcherItem: Item
    // The home-app request was shown once on this page: the next tap opens Default apps,
    // since Android stops showing the request after it's declined twice.
    private var askedHome = false
    // Opened again later (Settings, or Home's Setup row): Done instead of the setup's Continue.
    private val again = Prefs.setupDone(a)

    override fun build() = page(listOf(Triple(0.85f, 0.2f, Party.GREEN))) {
        addView(ui.column(6) {
            addView(ui.row {
                if (again) addView(ui.kicker("Setup checklist"))
                else {
                    addView(ui.kicker("Setup · "))
                    addView(ui.kicker("Checklist", Party.GREEN))
                }
            })
            addView(ui.heading("Get DeskDroid ready"))
            addView(ui.text("Android stops apps that run lots of programs in the background, and a desktop does " +
                "exactly that. Turn these on and DeskDroid runs like a real computer.", 14f, Party.MUTED))
        })

        summaryCard = ui.column(4) {
            setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
            summaryTitle = ui.text("", 15f, Party.TEXT, 700)
            summaryText = ui.text("", 13f, Party.MUTED)
            addView(summaryTitle)
            addView(summaryText)
        }
        addView(summaryCard, LinearLayout.LayoutParams(-1, -2))

        // Android's prompts for these (All files access, Accessibility above all) read as alarming.
        addView(ui.accentRow(Party.CYAN, Party.CARD) {
            addView(ui.weight(ui.column(2) {
                addView(ui.text("About Android's warnings", 15f, Party.TEXT, 700))
                addView(ui.text("Android will make some of these permissions look scary. DeskDroid doesn't collect " +
                    "any data: the permissions are only used to make its features work, and nothing more.",
                    13f, Party.MUTED))
            }))
        }, LinearLayout.LayoutParams(-1, -2))

        var n = 0
        addItem(Item(Checks.Item.CHILD_PROCESSES, "Child process limit", ++n) { if (Checks.phantomFixIsToggle()) openDevOptions() else copyAdbCommand() }) {
            if (Checks.phantomFixIsToggle()) {
                addView(ui.outlineButton("Open Developer options", Party.ORANGE, Party.ORANGE) { openDevOptions() },
                    LinearLayout.LayoutParams(-1, -2))
            } else {
                addView(ui.outlineButton("Copy the fix command", Party.ORANGE, Party.ORANGE) { copyAdbCommand() },
                    LinearLayout.LayoutParams(-1, -2))
                addView(ui.text("Android 12 or 13: there's no switch for this, so it's fixed once with ADB " +
                    "(from a computer, or Wireless debugging with a local ADB app).", 12f, Party.MUTED))
            }
        }
        addItem(Item(Checks.Item.BATTERY, "Battery optimization", ++n) {
            if (!Checks.batteryUnrestricted(c)) Checks.requestBatteryUnrestricted(c) else Checks.openAppInfo(c)
        })
        addItem(Item(Checks.Item.BACKGROUND, "Background usage", ++n) { Checks.openAppInfo(c) })
        addItem(Item(Checks.Item.NOTIFICATIONS, "Status notification", ++n) { fixNotifications() })
        addItem(Item(Checks.Item.DESKTOP_HELPER, Edition.helperName, ++n) {
            if (!Checks.desktopHelperOn(c)) io.deskdroid.app.PowerMenuService.turnOn(c,
                "Tap \"${Edition.helperName}\" (it may be under Installed apps) and turn it on")
        })
        addItem(Item(Checks.Item.FILES, "Share files with the desktop", ++n) { if (!Storage.granted(c)) Storage.request(activity) })

        // DeskDroid Debug isn't offered as the home app until it's stable (Edition.kt).
        if (!Edition.debug) {
            addView(ui.text("RECOMMENDED", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
            launcherItem = Item(Checks.Item.HOME_APP, "Make DeskDroid your home screen", ++n) { setHomeApp() }
            addItem(launcherItem)
        }

        addView(ui.switchRow("OPTIONAL", "Start on phone boot",
            "Desktop warms up in the background so it opens instantly. Uses some battery and about 1 GB of memory.",
            Prefs.autoStart(c)) { on ->
            Prefs.setAutoStart(c, on)
            if (on && !Checks.batteryUnrestricted(c)) Checks.requestBatteryUnrestricted(c)
        }, LinearLayout.LayoutParams(-1, -2))
        addView(ui.switchRow("OPTIONAL", "Lock my desktop",
            "Fingerprint or PIN to open DeskDroid.", Prefs.lockDesktop(c)) { on -> Prefs.setLockDesktop(c, on) },
            LinearLayout.LayoutParams(-1, -2))
        addView(ui.switchRow("EXPERIMENTAL", "GPU for Linux apps",
            "Flathub apps draw with the phone's GPU, through the same Android driver as the desktop. Turn off if an app won't open. Applies when the desktop next starts.",
            Prefs.linuxAppsGpu(c)) { on -> Prefs.setLinuxAppsGpu(c, on) },
            LinearLayout.LayoutParams(-1, -2))
        spacer()
        if (again) addView(ui.primaryButton("Done") { nav.back() }, LinearLayout.LayoutParams(-1, -2))
        else {
            addView(ui.primaryButton("Continue") { finish() }, LinearLayout.LayoutParams(-1, -2))
            skipLink = ui.linkButton("Skip for now and test-drive", Party.MUTED) { finish() }
            addView(skipLink, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun LinearLayout.addItem(item: Item, actions: (LinearLayout.() -> Unit)? = null) {
        item.view = ui.column(10) {
            setPadding(c.dp(14), c.dp(14), c.dp(14), c.dp(14))
            addView(ui.row(12) {
                item.mark = ui.text(item.number.toString(), 16f, Party.TEXT).apply {
                    typeface = Party.orbitron(c); gravity = Gravity.CENTER
                }
                addView(item.mark, LinearLayout.LayoutParams(c.dp(32), c.dp(32)))
                addView(ui.weight(ui.column(2) {
                    addView(ui.text(item.title, 15f, Party.TEXT, 700))
                    item.status = ui.text("", 13f, Party.MUTED)
                    addView(item.status)
                }))
            })
            if (actions != null) {
                item.actions = ui.column(6) { actions() }
                addView(item.actions, LinearLayout.LayoutParams(-1, -2))
            }
            setOnClickListener { item.onTap() }
        }
        items += item
        addView(item.view, LinearLayout.LayoutParams(-1, -2))
    }

    override fun onShow() = refresh()

    private fun refresh() {
        for (item in items) {
            val ok = Checks.met(c, item.check)
            item.status.text = statusText(item.check, ok)
            item.status.setTextColor(if (ok) Party.GREEN else Party.MUTED)
            item.actions?.visibility = if (ok) View.GONE else View.VISIBLE
            // Done: green outline and a check. To do: its number, outlined in orange
            // (the home screen is a suggestion, so cyan).
            val accent = if (ok) Party.GREEN else if (item.check == Checks.Item.HOME_APP) Party.CYAN else Party.ORANGE
            item.view.background = ChamferDrawable(c.dp(14f), fill = Party.CARD,
                stroke = if (ok) Party.GREEN else Party.BORDER, strokeWidth = c.dp(if (ok) 2f else 1.5f), cutTopLeft = false)
            item.mark.text = if (ok) "✓" else item.number.toString()
            item.mark.setTextColor(if (ok) Party.BG else accent)
            item.mark.background = if (ok) ChamferDrawable(0f, fill = Party.GREEN, cutTopLeft = false, cutBottomRight = false)
                else ChamferDrawable(0f, stroke = accent, strokeWidth = c.dp(1.5f), cutTopLeft = false, cutBottomRight = false)
        }

        val (done, total) = Checks.progress(c)
        val all = done == total
        summaryTitle.text = if (all) "✓  You're all set" else "$done of $total ready"
        summaryTitle.setTextColor(if (all) Party.GREEN else Party.TEXT)
        summaryText.text = if (all)
            "Everything DeskDroid needs is on, so you'll have the optimal experience."
        else "It's fine to skip these for a test drive, but without them Android will likely stop DeskDroid, " +
            "so expect the desktop to crash and restart often."
        summaryCard.background = ChamferDrawable(c.dp(14f), fill = if (all) 0xFF0C1F15.toInt() else Party.CARD,
            stroke = if (all) Party.GREEN else Party.ORANGE, strokeWidth = c.dp(if (all) 2f else 1.5f), cutTopLeft = false)
        if (!again) skipLink.visibility = if (all) View.GONE else View.VISIBLE
    }

    private fun statusText(check: Checks.Item, ok: Boolean): String = when (check) {
        Checks.Item.CHILD_PROCESSES -> when (Checks.phantomProcesses(c)) {
            Checks.State.OK -> "Off. Android won't stop the desktop for running too many programs."
            Checks.State.NOT_NEEDED -> "Not needed on this Android version."
            else -> if (Checks.phantomFixIsToggle())
                "Turn on “Disable child process restrictions” in Developer options. We'll jump you straight there."
            else "Needs a one-time fix with ADB."
        }
        Checks.Item.BATTERY -> if (ok) "Off. Android won't put the desktop to sleep to save battery."
            else "On. Tap and choose Allow, or Android may stop the desktop while it runs in the background."
        Checks.Item.BACKGROUND -> if (ok) "Allowed. To check: App battery usage in App info."
            else "Restricted. Tap, then App battery usage › Unrestricted."
        Checks.Item.NOTIFICATIONS -> if (ok) "Allowed. The desktop keeps a notification while it runs, so Android keeps it alive."
            else "Tap to allow it. Without it Android may stop the desktop sooner."
        Checks.Item.DESKTOP_HELPER -> if (ok) "On. Restart and power off from the desktop, Meta and Alt+Tab reach it, and it keeps the monitor."
            else "An accessibility service for the desktop's power menu, keyboard shortcuts and monitor. Tap, then turn on ${Edition.helperName}."
        Checks.Item.FILES -> if (ok) "All set. Your phone's storage shows up on the desktop as a drive called Phone."
            else "Tap to allow All files access, so the desktop can open and save files on your phone."
        Checks.Item.HOME_APP -> if (ok) "DeskDroid is your home screen. Home takes you to the desktop, and Android keeps its home app running."
            else "Home goes straight to your desktop, like a real computer, and Android keeps its home app running. " +
                "Switch back anytime in Settings › Apps › Default apps."
    }

    private fun setHomeApp() {
        if (Checks.isHomeApp(c)) return
        if (askedHome || !Checks.requestHomeApp(activity)) Checks.openHomeSettings(c)
        askedHome = true
    }

    private fun openDevOptions() {
        if (!Checks.developerOptionsEnabled(c)) {
            AlertDialog.Builder(c)
                .setTitle("Turn on Developer options first")
                .setMessage("In About phone, tap “Build number” 7 times. Then come back here.")
                .setPositiveButton("Open About phone") { _, _ -> Checks.openAboutPhone(c) }
                .setNegativeButton("Later", null).show()
        } else Checks.openDeveloperOptions(c)
    }

    private fun copyAdbCommand() {
        c.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ADB command", Checks.PHANTOM_ADB_COMMAND))
        AlertDialog.Builder(c).setMessage("Copied:\n\n${Checks.PHANTOM_ADB_COMMAND}")
            .setPositiveButton("OK", null).show()
    }

    private fun fixNotifications() {
        if (Checks.notificationsAllowed(c)) return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            !c.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS) &&
            c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !Prefs.askedNotifications(c)) {
            Prefs.setAskedNotifications(c)
            c.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
        } else Checks.openNotificationSettings(c)
    }

    private fun finish() {
        Prefs.setSetupDone(c, true)
        nav.replace(HomeScreen(activity, nav))
    }
}

class HomeScreen(a: Activity, n: Navigator) : Screen(a, n) {
    private var onMonitor = false
    private lateinit var monitorInfo: LinearLayout
    private lateinit var status: TextView
    private lateinit var startButton: TextView
    private var filesValue: TextView? = null
    private var batteryValue: TextView? = null
    private val statusListener: (String) -> Unit = { refreshStatus() }

    override fun build() = page(listOf(Triple(0.15f, 0.25f, Party.PURPLE)), top = 48) {
        addView(ui.row(10) {
            addView(ImageView(c).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(c.dp(36), c.dp(36)))
            addView(ui.text("DESKDROID", 18f).apply { typeface = Party.orbitron(c); letterSpacing = 0.04f })
            spacer()
            addView(ui.text("⚙", 22f).apply {
                contentDescription = "Settings"
                setPadding(c.dp(10), c.dp(6), c.dp(10), c.dp(6))
                setOnClickListener { nav.go(SettingsScreen(activity, nav)) }
            })
        }, LinearLayout.LayoutParams(-1, -2))

        addView(ui.column(12) {
            setPadding(c.dp(12), c.dp(12), c.dp(12), c.dp(12))
            background = ChamferDrawable(c.dp(18f), fill = Party.CARD, stroke = Party.BORDER_SOFT, strokeWidth = c.dp(1f), cutTopLeft = false)
            addView(FrameLayout(c).apply {
                addView(ImageView(c).apply {
                    setImageResource(if (Party.SOBER) R.drawable.desktop_preview_sober else R.drawable.desktop_preview)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(-1, -1))
                status = ui.text("READY", 12f, Party.GREEN, 700).apply {
                    letterSpacing = 0.14f
                    setPadding(c.dp(8), c.dp(3), c.dp(8), c.dp(3))
                    setBackgroundColor((Party.BG and 0x00FFFFFF) or (0xCC shl 24))
                }
                addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    setMargins(c.dp(8), c.dp(8), c.dp(8), c.dp(8))
                })
            }, LinearLayout.LayoutParams(-1, c.dp(150)))
            addView(ui.text("PLAY ON", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
            addView(Segmented(ui, listOf("This phone", "Monitor"), if (onMonitor) 1 else 0) { i ->
                onMonitor = i == 1; renderMonitor()
            }.view, LinearLayout.LayoutParams(-1, -2))
            monitorInfo = ui.column(6)
            addView(monitorInfo, LinearLayout.LayoutParams(-1, -2))
            startButton = ui.primaryButton("Start desktop") { startOrOpen() }
            addView(startButton, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))

        addView(ui.column(8) {
            addView(ui.text("QUICK SETTINGS", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
            addView(settingRow("Touch mode", Prefs.TOUCH_MODE_LABELS[maxOf(0, Prefs.TOUCH_MODES.indexOf(Prefs.touchMode(c)))]) {
                nav.go(SettingsScreen(activity, nav))
            })
            addView(settingRow("Phone files", "") {
                if (Storage.granted(c)) nav.go(SettingsScreen(activity, nav)) else Storage.request(activity)
            }.also { filesValue = it.getChildAt(it.childCount - 1) as TextView })
            addView(settingRow("Setup checklist", "") { nav.go(KeepRunningScreen(activity, nav)) }
                .also { batteryValue = it.getChildAt(it.childCount - 1) as TextView })
        }, LinearLayout.LayoutParams(-1, -2))
        renderMonitor()
    }

    private fun settingRow(label: String, value: String, onClick: () -> Unit) = ui.row {
        setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
        background = ChamferDrawable(0f, fill = Party.SURFACE, cutTopLeft = false, cutBottomRight = false)
        addView(ui.text(label, 14f, Party.TEXT, 600))
        spacer()
        addView(ui.text("$value ›", 14f, Party.MUTED))
        setOnClickListener { onClick() }
    }

    private fun externalDisplay(): Display? =
        c.getSystemService(DisplayManager::class.java).displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }

    private fun renderMonitor() {
        monitorInfo.removeAllViews()
        if (!onMonitor) return
        val d = externalDisplay()
        monitorInfo.addView(
            if (d == null) ui.text("No monitor connected. Plug one in with USB-C.", 13f, Party.ORANGE)
            else ui.text("Monitor connected · ${d.mode.physicalWidth} × ${d.mode.physicalHeight}", 13f, Party.GREEN, 600)
        )
        monitorInfo.addView(ui.text("Full screen on the monitor, with the phone as its touchpad.", 12f, Party.MUTED))
        if (d == null) return
        // Android's own desktop mode and Samsung DeX kept off the monitor (MonitorGuard).
        val guard = Prefs.monitorGuard(c)
        val helper = io.deskdroid.app.PowerMenuService.on
        val dex = io.deskdroid.app.MonitorGuard.dexRunning(c)
        monitorInfo.addView(settingRow("Keep Android's desktop off the monitor", if (guard) "On" else "Off") {
            Prefs.setMonitorGuard(c, !guard); renderMonitor()
        })
        if (guard) monitorInfo.addView(ui.text(
            if (helper) "The desktop helper draws the desktop above Android's taskbar, brings DeskDroid back if Android's desktop mode or DeX takes the monitor, and sends Meta and Alt+Tab to the desktop."
            else "Turn on the ${Edition.helperName} so Android's taskbar stays off the desktop, DeskDroid takes the monitor back by itself, and Meta and Alt+Tab reach the desktop.",
            12f, if (helper) Party.MUTED else Party.ORANGE))
        if (guard && !helper) monitorInfo.addView(ui.outlineButton("TURN ON DESKTOP HELPER", Party.ORANGE, Party.ORANGE) {
            io.deskdroid.app.PowerMenuService.turnOn(c, "Turn on \"${Edition.helperName}\"")
        }, LinearLayout.LayoutParams(-1, c.dp(44)))
        monitorInfo.addView(ui.outlineButton(if (dex) "EXIT DEX AND TAKE THE MONITOR" else "TAKE BACK THE MONITOR", Party.CYAN, Party.CYAN) {
            if (dex) io.deskdroid.app.PowerMenuService.exitDex(c)
            else io.deskdroid.app.MonitorGuard.reclaim(c, "Take back the monitor", manual = true)
        }, LinearLayout.LayoutParams(-1, c.dp(44)))
    }

    /**
     * DeskDroid is Android's default home app. Checks.isHomeApp asks Android's
     * home role; the old resolveActivity(HOME, 0) check only saw DeskDroid's own
     * home activity (package visibility hides the other launchers), so it said
     * yes on devices where DeskDroid wasn't the launcher at all.
     */
    private fun isHomeApp(): Boolean = Checks.isHomeApp(c)

    /** Starts the desktop, or goes back into it. Works the same whether or not DeskDroid is the launcher. */
    private fun startOrOpen() {
        if (io.deskdroid.app.NativeDesk.running) return backToDesktop()
        val display = if (onMonitor) externalDisplay()?.displayId ?: Display.DEFAULT_DISPLAY else Display.DEFAULT_DISPLAY
        io.deskdroid.app.NativeSession.start(c, display)
    }

    /**
     * The desktop is running in the background: back into it. On a monitor
     * the desktop is still showing there, so the phone gets its touchpad back;
     * otherwise the desktop's window (single task) comes back to the front.
     */
    private fun backToDesktop() {
        if (io.deskdroid.app.NativeDesk.onMonitor && externalDisplay() != null) {
            c.startActivity(android.content.Intent(c, io.deskdroid.app.PhoneTouchpadActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        } else io.deskdroid.app.NativeSession.start(c, Display.DEFAULT_DISPLAY)
    }

    override fun onShow() {
        AppLog.statusListener = statusListener
        refreshStatus()
        renderMonitor()
        filesValue?.text = if (Storage.granted(c)) "Shared ›" else "Not shared · tap to allow ›"
        val (done, total) = Checks.progress(c)
        batteryValue?.text = if (done == total) "All set ›" else "$done of $total · tap to fix ›"
        batteryValue?.setTextColor(if (done == total) Party.MUTED else Party.ORANGE)
    }

    override fun onHide() {
        if (AppLog.statusListener === statusListener) AppLog.statusListener = null
    }

    private fun refreshStatus() {
        val running = io.deskdroid.app.NativeDesk.running
        status.text = if (running) "LIVE" else "READY"
        status.setOnClickListener(if (running) android.view.View.OnClickListener { backToDesktop() } else null)
        status.isClickable = running
        // Running already: the button takes the user back into the desktop.
        // DeskDroid is the launcher: the button opens the desktop (Home does too).
        // Not the launcher: the button starts the desktop from here.
        startButton.text = when {
            running -> "DESKTOP IS RUNNING · TAP TO RETURN"
            isHomeApp() -> "GO TO DESKTOP"
            else -> "START DESKTOP"
        }
        startButton.isEnabled = true
        startButton.isClickable = true
        startButton.alpha = 1f
    }
}

class SettingsScreen(a: Activity, n: Navigator) : Screen(a, n) {
    private lateinit var log: TextView
    private lateinit var files: TextView

    override fun build() = page(emptyList()) {
        addView(backButton())
        addView(ui.heading("Settings", 22f))

        addView(ui.text("TOUCH MODE", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
        addView(Segmented(ui, Prefs.TOUCH_MODE_LABELS, maxOf(0, Prefs.TOUCH_MODES.indexOf(Prefs.touchMode(c)))) { i ->
            Prefs.setTouchMode(c, Prefs.TOUCH_MODES[i])
        }.view, LinearLayout.LayoutParams(-1, -2))

        addView(ui.text("TOUCHPAD SCREEN GOES BLACK", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
        addView(Segmented(ui, Prefs.BLACKOUT_LABELS, maxOf(0, Prefs.BLACKOUT_SECONDS.indexOf(Prefs.touchpadBlackout(c)))) { i ->
            Prefs.setTouchpadBlackout(c, Prefs.BLACKOUT_SECONDS[i])
        }.view, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("While the desktop is on a monitor, the phone's touchpad turns pure black (pixels off on " +
            "OLED) after this long untouched. A tap wakes it and doesn't click.", 13f, Party.MUTED))

        addView(ui.text("STYLE", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
        addView(ui.outlineButton(if (io.deskdroid.app.Flavor.get(c) == io.deskdroid.app.Flavor.SOBER) "DeskDroid Sober ›" else "DeskDroid Party ›",
            Party.ACCENT, Party.ACCENT) { nav.go(FlavorScreen(activity, nav, again = true)) }, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("Party or Sober, for this app and the desktop.", 13f, Party.MUTED))

        addView(ui.outlineButton("Setup checklist", Party.ORANGE, Party.ORANGE) { nav.go(KeepRunningScreen(activity, nav)) },
            LinearLayout.LayoutParams(-1, -2))
        addView(ui.outlineButton("GPU report", Party.CYAN, Party.CYAN) { nav.go(GpuReportScreen(activity, nav)) },
            LinearLayout.LayoutParams(-1, -2))

        addView(ui.text("PHONE FILES", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
        files = ui.outlineButton("", Party.PURPLE, Party.PURPLE) { Storage.request(activity) }
        addView(files, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("With All files access, the desktop's Documents, Downloads, Pictures, Music and Videos " +
            "are your phone's own folders, so files show up in Android apps too. The rest of the desktop's " +
            "home folder (settings and app data) stays private to DeskDroid. Applies the next time the " +
            "desktop starts.", 13f, Party.MUTED))


        addView(ui.switchRow(null, "Debug Mode",
            "Shows Save log, Steam logs and More logs in the DD menu. Steam logs zips every Steam log into " +
                "Desktop/steam_logs.zip; More logs zips dd-hd's logs and any paths you paste into Desktop/logs.zip.",
            Prefs.debugMode(c)) { Prefs.setDebugMode(c, it) }, LinearLayout.LayoutParams(-1, -2))

        addView(ui.text("LOG", 12f, Party.MUTED, 700).apply { letterSpacing = 0.14f })
        addView(ui.outlineButton("Save log to Downloads", Party.CYAN, Party.CYAN) { saveLog() },
            LinearLayout.LayoutParams(-1, -2))
        log = ui.text(logTail(AppLog.text()), 11f, Party.MUTED).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        addView(log, LinearLayout.LayoutParams(-1, -2))
        addView(ui.text("DeskDroid ${BuildConfig.VERSION_NAME} · GPL-3.0", 12f, Party.DIM))
    }

    /** Saves the log as a .txt in Downloads (and ~/deskdroid-log.txt for the desktop), LogExport. */
    private fun saveLog() = io.deskdroid.app.LogExport.saveAndToast(c)

    // The last lines only: the whole log (thousands of lines) made this page slow
    // to open and scroll. Save log has all of it.
    private fun logTail(text: String) = text.takeLast(12_000).substringAfter('\n')
    private val logListener: (String) -> Unit = { log.text = logTail(it) }
    override fun onShow() {
        AppLog.listener = logListener
        files.text = if (Storage.granted(c)) "Phone storage shared ✓ · manage" else "Share phone storage"
    }
    override fun onHide() { if (AppLog.listener === logListener) AppLog.listener = null }
}

/** What the phone's GPU drivers offer (native/gpureport), to copy or share when reporting GPU problems. */
class GpuReportScreen(a: Activity, n: Navigator) : Screen(a, n) {
    private lateinit var out: TextView
    @Volatile private var report = ""

    override fun build() = page(emptyList()) {
        addView(backButton())
        addView(ui.heading("GPU report", 22f))
        addView(ui.text("Your GPU, its drivers and what DeskDroid can use. Share it when reporting graphics problems.",
            14f, Party.MUTED))
        addView(ui.row(8) {
            addView(ui.weight(ui.outlineButton("Copy", Party.CYAN, Party.CYAN) {
                c.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("DeskDroid GPU report", report))
            }))
            addView(ui.weight(ui.outlineButton("Share", Party.PINK, Party.PINK) {
                c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "DeskDroid GPU report")
                    .putExtra(Intent.EXTRA_TEXT, report), "Share GPU report"))
            }))
        }, LinearLayout.LayoutParams(-1, -2))
        out = ui.text("Collecting\u2026", 11f, Party.MUTED).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        addView(out, LinearLayout.LayoutParams(-1, -2))
        Thread {
            report = collect()
            activity.runOnUiThread { out.text = report }
        }.start()
    }

    private fun collect(): String {
        val paths = Paths(c)
        val angle = File("/system/lib64/libEGL_angle.so").takeIf { it.exists() }?.parentFile
        val sb = StringBuilder()
        sb.appendLine("DeskDroid ${BuildConfig.VERSION_NAME}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        if (Build.VERSION.SDK_INT >= 31) sb.appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}")
        for (dev in listOf("/dev/kgsl-3d0", "/dev/mali0", "/dev/pvr_sync", "/dev/dri")) {
            sb.appendLine("$dev: ${if (File(dev).exists()) "present" else "absent"}")
        }
        sb.appendLine("ANGLE: ${angle?.path ?: "not found"}")
        sb.appendLine("Venus server: ${if (File(paths.nativeLibs, "libvirgl_test_server.so").exists()) "bundled" else "missing"}, " +
            "render server: ${if (File(paths.nativeLibs, "libvirgl_render_server.so").exists()) "bundled" else "missing"}")
        sb.appendLine("Venus driver in system image: ${VenusServer.venusIcd(paths)?.name ?: "missing"}")
        val mode = Prefs.gpuMode(c)
        sb.appendLine("Graphics setting: $mode -> ${GpuProfile.resolve(mode, paths)}, Venus memory " +
            "${Prefs.venusMemory(c)} -> ${VenusServer.memoryMode(c, paths)}, desktop on GPU: ${Prefs.gpuDesktop(c)}")
        sb.appendLine("Desktop compositing (KWin): " + io.deskdroid.app.NativeDesk.kwinGraphics.ifEmpty {
            if (io.deskdroid.app.NativeDesk.running) "no GPU messages from KWin" else "start the desktop, then open this report again" })
        sb.appendLine()
        sb.append(run(listOf(paths.gpuReport.path)))
        if (angle != null) sb.append(run(listOf(paths.gpuReport.path, "--angle", angle.path)))
        return sb.toString()
    }

    private fun run(cmd: List<String>): String = try {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val text = StringBuilder()
        val reader = Thread { text.append(p.inputStream.bufferedReader().readText()) }.apply { start() }
        if (!p.waitFor(20, TimeUnit.SECONDS)) p.destroy()
        reader.join(2_000)
        val code = runCatching { p.exitValue() }.getOrNull()
        text.toString() + if (code != 0) "(${cmd.drop(1).joinToString(" ").ifEmpty { "report" }} exited with ${code ?: "timeout"})\n\n" else ""
    } catch (e: Exception) {
        "(could not run ${cmd[0]}: ${e.message})\n\n"
    }
}
