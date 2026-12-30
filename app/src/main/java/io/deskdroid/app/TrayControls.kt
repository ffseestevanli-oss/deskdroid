package io.deskdroid.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * The system tray's Wi-Fi (org.deskdroid.network), Bluetooth
 * (org.deskdroid.bluetooth) and Volume (org.deskdroid.volume) items.
 *
 * Their state goes into files/status.json with the rest of PhoneStatus, and
 * they ask for changes as `deskdroid:wifi:...`, `deskdroid:bt:...` and
 * `deskdroid:volume:...` requests in open-requests (NativeDesk.kt).
 *
 * What Android lets an app do decides what the items can do themselves:
 * - Volume: everything (the desktop's sound is the phone's media stream).
 * - Wi-Fi: list nearby networks (with the location permission) and join one
 *   with a password typed on the desktop (Android asks to save it once).
 *   Turning Wi-Fi on or off is Android's own Wi-Fi panel: apps can't since Android 10.
 * - Bluetooth: paired devices, which are connected and their battery (with the
 *   Nearby devices permission); turning it on (Android asks). Turning it off,
 *   pairing and connecting a device are in Android's Bluetooth settings: apps
 *   can't since Android 13.
 */
object TrayControls {
    private val main = Handler(Looper.getMainLooper())

    // ---- requests from the desktop ----------------------------------------

    /** A request from a tray item; false if it isn't one. */
    fun handle(c: Context, path: String): Boolean {
        val parts = path.split(':')
        if (parts.size < 3 || parts[0] != "deskdroid") return false
        val what = parts[1]
        if (what != "wifi" && what != "bt" && what != "volume") return false
        val cmd = parts[2]
        val arg = parts.getOrNull(3) ?: ""
        try {
            when (what) {
                "wifi" -> wifiRequest(c, cmd, parts.drop(3))
                "bt" -> bluetoothRequest(c, cmd)
                "volume" -> volumeRequest(c, cmd, arg)
            }
        } catch (e: Exception) {
            AppLog.i("Tray: $path failed: $e")
        }
        PhoneStatus.refresh()
        main.postDelayed({ PhoneStatus.refresh() }, 500) // after what was posted above
        return true
    }

    private fun wifiRequest(c: Context, cmd: String, args: List<String>) {
        when (cmd) {
            "panel" -> main.post { NativeDesk.openPhoneSettings(c, "wifi-panel") }
            "settings" -> main.post { NativeDesk.openPhoneSettings(c, "wifi") }
            "permission" -> askPermissions(c, wifiPermissions)
            "scan" -> scan(c)
            // connect:<ssid hex>:<password hex, empty for an open network>
            "connect" -> {
                val ssid = unhex(args.getOrNull(0) ?: "")
                val password = unhex(args.getOrNull(1) ?: "")
                if (ssid.isNotEmpty()) main.post { join(c, ssid, password) }
            }
        }
    }

    private fun bluetoothRequest(c: Context, cmd: String) {
        when (cmd) {
            "permission" -> askPermissions(c, bluetoothPermissions)
            "on" -> main.post { bluetoothOn(c) }
            "off" -> main.post { bluetoothOff(c) }
            "settings" -> main.post { NativeDesk.openPhoneSettings(c, "bluetooth") }
            "pair" -> main.post { NativeDesk.openPhoneSettings(c, "bluetooth-pair") }
        }
    }

    private fun volumeRequest(c: Context, cmd: String, arg: String) {
        val audio = c.getSystemService(AudioManager::class.java) ?: return
        when (cmd) {
            "set" -> {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val v = (arg.toIntOrNull() ?: return).coerceIn(0, max)
                if (audio.isStreamMute(AudioManager.STREAM_MUSIC) && v > 0)
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
            }
            "up", "down" -> {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (cmd == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
            }
            "mute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
            "panel" -> main.post { NativeDesk.openPhoneSettings(c, "volume-panel") }
            "settings" -> main.post { NativeDesk.openPhoneSettings(c, "sound") }
        }
    }

    // ---- permissions ------------------------------------------------------

    private val wifiPermissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private val bluetoothPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Android's permission question, over the desktop (where the user is looking). */
    private fun askPermissions(c: Context, perms: Array<String>) {
        if (perms.isEmpty() || perms.all { granted(c, it) }) return
        main.post {
            val a = NativeDesk.activity?.get()
            if (a == null) {
                AppLog.i("Tray: no desktop window to ask for ${perms.joinToString()}")
                return@post
            }
            // Asked and refused for good: Android won't ask again, so the app's settings page.
            val refused = perms.none { a.shouldShowRequestPermissionRationale(it) } && asked.containsAll(perms.toList())
            if (refused) {
                val i = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", c.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { a.startActivity(i) } catch (e: Exception) { AppLog.i("Tray: app settings: $e") }
                return@post
            }
            asked.addAll(perms)
            a.requestPermissions(perms, 7301)
        }
    }
    private val asked = mutableSetOf<String>()

    // ---- Wi-Fi --------------------------------------------------------------

    @Volatile private var lastScan = 0L

    @Suppress("DEPRECATION")
    private fun scan(c: Context) {
        if (!granted(c, Manifest.permission.ACCESS_FINE_LOCATION)) return
        val now = System.currentTimeMillis()
        if (now - lastScan < 10_000) return // Android allows four scans in two minutes
        lastScan = now
        val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return
        try { wm.startScan() } catch (e: Exception) { AppLog.i("Tray: Wi-Fi scan: $e") }
    }

    /**
     * Joins [ssid]: Android's "Save this network?" (Android 11+), which saves
     * it as if typed in Settings, so the phone connects to it now and later.
     */
    private fun join(c: Context, ssid: String, password: String) {
        val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
        if (password.isNotEmpty()) {
            val sae = lastResults.firstOrNull { it.ssid == ssid }?.security == "sae"
            if (sae) b.setWpa3Passphrase(password) else b.setWpa2Passphrase(password)
        }
        val suggestion = try { b.build() } catch (e: Exception) {
            AppLog.i("Tray: Wi-Fi network not valid: $e"); return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val i = Intent(android.provider.Settings.ACTION_WIFI_ADD_NETWORKS)
                .putParcelableArrayListExtra(android.provider.Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(suggestion))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                (NativeDesk.activity?.get() ?: c).startActivity(i)
                AppLog.i("Tray: asked Android to save a Wi-Fi network")
                return
            } catch (e: Exception) {
                AppLog.i("Tray: Wi-Fi add networks: $e")
            }
        }
        // Android 10: a suggestion Android connects to when it sees fit.
        val wm = c.applicationContext.getSystemService(WifiManager::class.java) ?: return
        val r = wm.addNetworkSuggestions(listOf(suggestion))
        AppLog.i("Tray: Wi-Fi suggestion: $r")
    }

    private class Seen(val ssid: String, val level: Int, val security: String, val band: String)
    @Volatile private var lastResults: List<Seen> = emptyList()

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun wifi(c: Context): JSONObject {
        val o = JSONObject()
        val wm = c.applicationContext.getSystemService(WifiManager::class.java)
            ?: return o.put("present", false)
        o.put("present", true)
        o.put("enabled", wm.isWifiEnabled)
        val location = granted(c, Manifest.permission.ACCESS_FINE_LOCATION)
        o.put("permission", location)
        val lm = c.getSystemService(android.location.LocationManager::class.java)
        val locationOn = try { lm?.isLocationEnabled ?: true } catch (e: Exception) { true }
        o.put("locationOn", locationOn)
        if (!wm.isWifiEnabled) return o.put("networks", JSONArray())

        val info = try { wm.connectionInfo } catch (e: Exception) { null }
        var current = info?.ssid?.removeSurrounding("\"") ?: ""
        if (current == WifiManager.UNKNOWN_SSID.removeSurrounding("\"") || current == "<unknown ssid>") current = ""
        if (info != null && info.networkId == -1 && info.rssi <= -127) current = ""
        o.put("ssid", current)
        if (info != null && info.linkSpeed > 0) o.put("linkMbps", info.linkSpeed)

        val list = JSONArray()
        if (location) {
            val results = try { wm.scanResults } catch (e: Exception) { emptyList<ScanResult>() }
            val best = HashMap<String, Seen>()
            for (r in results) {
                val name = if (Build.VERSION.SDK_INT >= 33) (r.wifiSsid?.toString()?.removeSurrounding("\"") ?: "") else r.SSID ?: ""
                if (name.isEmpty()) continue // hidden networks
                val level = if (Build.VERSION.SDK_INT >= 30) wm.calculateSignalLevel(r.level) * 4 / wm.maxSignalLevel.coerceAtLeast(1)
                    else WifiManager.calculateSignalLevel(r.level, 5)
                val caps = r.capabilities ?: ""
                val security = when {
                    "SAE" in caps && "PSK" !in caps -> "sae"
                    "EAP" in caps -> "eap"
                    "PSK" in caps || "SAE" in caps -> "psk"
                    "WEP" in caps -> "wep"
                    "OWE" in caps -> "owe"
                    else -> "open"
                }
                val band = if (r.frequency >= 5925) "6 GHz" else if (r.frequency >= 4900) "5 GHz" else "2.4 GHz"
                val old = best[name]
                if (old == null || level > old.level) best[name] = Seen(name, level, security, band)
            }
            val sorted = best.values.sortedWith(compareByDescending<Seen> { it.ssid == current }.thenByDescending { it.level }.thenBy { it.ssid.lowercase() })
            lastResults = sorted
            for (s in sorted.take(30)) list.put(JSONObject()
                .put("ssid", s.ssid).put("level", s.level).put("security", s.security)
                .put("band", s.band).put("connected", s.ssid == current))
        }
        return o.put("networks", list)
    }

    // ---- Bluetooth ----------------------------------------------------------

    /** Devices Android said connected or disconnected since the desktop started (ACL broadcasts). */
    private val aclConnected = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** Battery levels Android broadcast (hidden BATTERY_LEVEL_CHANGED). */
    private val batteries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var receiver: BroadcastReceiver? = null

    @Synchronized fun start(c: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val d: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                when (i.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> aclConnected[d.address] = true
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> { aclConnected[d.address] = false; batteries.remove(d.address) }
                    BATTERY_LEVEL_CHANGED -> {
                        val level = i.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                        if (level in 0..100) batteries[d.address] = level else batteries.remove(d.address)
                    }
                }
                PhoneStatus.refresh()
            }
        }
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BATTERY_LEVEL_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(AudioManager.ACTION_HEADSET_PLUG)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) c.applicationContext.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
            else c.applicationContext.registerReceiver(r, f)
            receiver = r
        } catch (e: Exception) {
            AppLog.i("Tray: Bluetooth receiver: $e")
        }
    }

    @Synchronized fun stop(c: Context) {
        receiver?.let { try { c.applicationContext.unregisterReceiver(it) } catch (e: Exception) { } }
        receiver = null
    }

    private const val BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

    private fun adapter(c: Context): BluetoothAdapter? =
        c.getSystemService(BluetoothManager::class.java)?.adapter

    @SuppressLint("MissingPermission")
    private fun bluetoothOn(c: Context) {
        val a = adapter(c) ?: return
        if (a.isEnabled) return
        if (Build.VERSION.SDK_INT >= 31 && !granted(c, Manifest.permission.BLUETOOTH_CONNECT)) {
            askPermissions(c, bluetoothPermissions); return
        }
        // Android asks "DeskDroid wants to turn on Bluetooth" (over the desktop).
        val i = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { (NativeDesk.activity?.get() ?: c).startActivity(i) } catch (e: Exception) {
            AppLog.i("Tray: Bluetooth on: $e")
            NativeDesk.openPhoneSettings(c, "bluetooth")
        }
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothOff(c: Context) {
        val a = adapter(c) ?: return
        if (!a.isEnabled) return
        // Android 12 and older let an app turn it off; 13 and newer don't.
        @Suppress("DEPRECATION")
        val done = Build.VERSION.SDK_INT < 33 && try { a.disable() } catch (e: Exception) { false }
        if (!done) NativeDesk.openPhoneSettings(c, "bluetooth")
    }

    @SuppressLint("MissingPermission")
    fun bluetooth(c: Context): JSONObject {
        val o = JSONObject()
        val a = adapter(c) ?: return o.put("present", false)
        o.put("present", true)
        val permission = Build.VERSION.SDK_INT < 31 || granted(c, Manifest.permission.BLUETOOTH_CONNECT)
        o.put("permission", permission)
        val on = try { a.isEnabled } catch (e: Exception) { false }
        o.put("enabled", on)
        o.put("canTurnOff", Build.VERSION.SDK_INT < 33)
        val list = JSONArray()
        if (on && permission) {
            val bonded = try { a.bondedDevices ?: emptySet() } catch (e: Exception) { emptySet<BluetoothDevice>() }
            val rows = bonded.map { d ->
                val connected = isConnected(d)
                val battery = if (connected) batteries[d.address] ?: batteryLevel(d) else -1
                JSONObject()
                    .put("name", (if (Build.VERSION.SDK_INT >= 30) try { d.alias } catch (e: Exception) { null } else null) ?: d.name ?: d.address)
                    .put("address", d.address)
                    .put("connected", connected)
                    .put("battery", battery)
                    .put("icon", deviceIcon(d))
            }.sortedWith(compareByDescending<JSONObject> { it.getBoolean("connected") }.thenBy { it.getString("name").lowercase() })
            rows.forEach { list.put(it) }
        }
        return o.put("devices", list)
    }

    /** BluetoothDevice.isConnected() is hidden; Android's ACL broadcasts are the fallback. */
    private fun isConnected(d: BluetoothDevice): Boolean {
        aclConnected[d.address]?.let { return it }
        return try { d.javaClass.getMethod("isConnected").invoke(d) as Boolean } catch (e: Throwable) { false }
    }

    private fun batteryLevel(d: BluetoothDevice): Int =
        try { (d.javaClass.getMethod("getBatteryLevel").invoke(d) as Int).takeIf { it in 0..100 } ?: -1 } catch (e: Throwable) { -1 }

    @SuppressLint("MissingPermission")
    private fun deviceIcon(d: BluetoothDevice): String {
        val cls = try { d.bluetoothClass } catch (e: Exception) { null } ?: return "network-bluetooth"
        return when (cls.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> when (cls.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> "audio-headset"
                BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
                BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> "audio-speakers"
                BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> "audio-card"
                else -> "audio-headphones"
            }
            BluetoothClass.Device.Major.PERIPHERAL -> {
                val minor = cls.deviceClass and 0xFF
                when {
                    minor and 0x40 != 0 -> "input-keyboard"
                    minor and 0x80 != 0 -> "input-mouse"
                    minor and 0x0C != 0 -> "input-gaming"
                    else -> "input-tablet"
                }
            }
            BluetoothClass.Device.Major.PHONE -> "smartphone"
            BluetoothClass.Device.Major.COMPUTER -> "computer"
            BluetoothClass.Device.Major.WEARABLE -> "smartwatch"
            BluetoothClass.Device.Major.IMAGING -> "printer"
            else -> "network-bluetooth"
        }
    }

    // ---- Volume ---------------------------------------------------------------

    fun volume(c: Context): JSONObject {
        val o = JSONObject()
        val audio = c.getSystemService(AudioManager::class.java) ?: return o
        o.put("level", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        o.put("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        o.put("min", if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0)
        o.put("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
        val out = output(audio)
        o.put("output", out?.let { outputName(it) } ?: "Phone speaker")
        o.put("outputIcon", out?.let { outputIcon(it) } ?: "audio-speakers")
        return o
    }

    /** Where media plays now: Android 13 says; before that, the likeliest device. */
    private fun output(audio: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= 33) {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val d = try { audio.getAudioDevicesForAttributes(attrs) } catch (e: Exception) { emptyList() }
            d.firstOrNull()?.let { return it }
        }
        val all = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val order = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        for (t in order) all.firstOrNull { it.type == t }?.let { return it }
        return null
    }

    private fun outputName(d: AudioDeviceInfo): String {
        val product = d.productName?.toString()?.trim().orEmpty()
        return when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "Phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headphones"
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI" + if (product.isNotEmpty()) " ($product)" else ""
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> product.ifEmpty { "USB audio" }
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> product.ifEmpty { "Bluetooth" }
            AudioDeviceInfo.TYPE_DOCK -> product.ifEmpty { "Dock" }
            else -> product.ifEmpty { "Phone speaker" }
        }
    }

    private fun outputIcon(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLE_HEADSET -> "audio-headphones"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "audio-headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "audio-headphones"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "video-display"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "audio-card"
        else -> "audio-speakers"
    }

    // ---- helpers ------------------------------------------------------------------

    /** The tray items send names and passwords as hex UTF-8, so no character can break the request. */
    private fun unhex(s: String): String {
        if (s.length % 2 != 0) return ""
        return try {
            String(ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }
}
