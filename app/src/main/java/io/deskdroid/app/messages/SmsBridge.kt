package io.deskdroid.app.messages

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * SMS mode's link to ddmsgd: a local socket in the abstract namespace, speaking one JSON
 * object per line (the protocol is spelled out in messages/ddmsgd/sms.go). Only a peer with
 * this app's own uid is served, i.e. the ddmsgd process this app starts, so other apps on
 * the phone can't read texts through it.
 */
object SmsBridge {
    const val SOCKET = "io.deskdroid.messages.sms"
    private const val TAG = "SmsBridge"

    private lateinit var app: Context
    private lateinit var store: SmsStore
    private val clients = CopyOnWriteArrayList<Client>()
    /** One thread touches the SMS provider, so sends and reads never interleave. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "sms-bridge-worker") }
    private val requestCodes = AtomicInteger(1)
    @Volatile private var server: Thread? = null

    @Synchronized
    fun start(c: Context) {
        if (server?.isAlive == true) return
        app = c.applicationContext
        store = SmsStore(app)
        server = Thread({ serve() }, "sms-bridge").apply { isDaemon = true; start() }
    }

    fun isDefaultApp(c: Context) = Telephony.Sms.getDefaultSmsPackage(c) == c.packageName

    fun hasPermissions(c: Context) = listOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)
        .all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun serve() {
        val ss = try { LocalServerSocket(SOCKET) } catch (e: Exception) { Log.e(TAG, "listen", e); return }
        while (true) {
            val sock = try { ss.accept() } catch (e: Exception) { Log.e(TAG, "accept", e); continue }
            if (sock.peerCredentials.uid != Process.myUid()) {
                Log.w(TAG, "refused peer uid ${sock.peerCredentials.uid}")
                sock.close()
                continue
            }
            val client = Client(sock)
            clients.add(client)
            Thread({ client.run() }, "sms-bridge-client").apply { isDaemon = true; start() }
        }
    }

    private class Client(val sock: LocalSocket) {
        private val out = sock.outputStream
        fun send(obj: JSONObject) = synchronized(this) {
            try { out.write((obj.toString() + "\n").toByteArray()); out.flush() } catch (e: Exception) { close() }
        }
        fun close() { clients.remove(this); runCatching { sock.close() } }
        fun run() {
            try {
                BufferedReader(InputStreamReader(sock.inputStream)).forEachLine { line ->
                    val req = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                    worker.execute { send(handle(req)) }
                }
            } catch (_: Exception) {
            } finally { close() }
        }
    }

    private fun handle(req: JSONObject): JSONObject {
        val id = req.optLong("id")
        return try {
            val result: Any? = when (req.optString("op")) {
                "status" -> JSONObject().put("defaultApp", isDefaultApp(app)).put("permissions", hasPermissions(app))
                "conversations" -> store.conversations()
                "messages" -> store.messages(req.getString("conv").toLong(), req.optString("before").toLongOrNull())
                "send" -> { send(req.getString("conv").toLong(), req.getString("text"), req.optString("tmp")); null }
                "read" -> {
                    if (isDefaultApp(app)) store.markRead(req.getString("conv").toLong())
                    null
                }
                else -> throw IllegalArgumentException("unknown op ${req.optString("op")}")
            }
            JSONObject().put("id", id).put("ok", true).put("result", result ?: JSONObject.NULL)
        } catch (e: SecurityException) {
            JSONObject().put("id", id).put("ok", false).put("error", "DeskDroid needs SMS permission: ${e.message}")
        } catch (e: Exception) {
            JSONObject().put("id", id).put("ok", false).put("error", e.message ?: e.toString())
        }
    }

    /** Pushes an event to every ddmsgd connection, e.g. a new or updated message. */
    fun emit(event: JSONObject) {
        val line = JSONObject().put("event", event)
        clients.forEach { it.send(line) }
    }

    fun emitMessage(smsId: Long, tmp: String? = null) = worker.execute {
        val m = store.message(smsId) ?: return@execute
        if (!tmp.isNullOrEmpty()) m.put("tmp", tmp)
        emit(JSONObject().put("type", "message").put("msg", m))
        store.conversation(m.getString("conv").toLong())?.let { emit(JSONObject().put("type", "conversation").put("conv", it)) }
    }

    fun emitStatusChanged() = emit(JSONObject().put("type", "status"))

    private fun smsManager(): SmsManager = app.getSystemService(SmsManager::class.java)

    private fun send(threadId: Long, text: String, tmp: String) {
        val to = store.threadAddresses(threadId)
        require(to.isNotEmpty()) { "no recipient for conversation $threadId" }
        require(to.size == 1) { "Group texts need MMS, which SMS mode can't send yet" }
        val isDefault = isDefaultApp(app)
        // As the default app we record the message ourselves; otherwise Android does.
        val smsId = if (isDefault) store.insertOutgoing(threadId, to[0], text) else -1L
        val parts = smsManager().divideMessage(text)
        fun pending(action: String, last: Boolean) = PendingIntent.getBroadcast(
            app, requestCodes.getAndIncrement(),
            Intent(app, SmsStatusReceiver::class.java).setAction(action)
                .putExtra(SmsStatusReceiver.EXTRA_SMS_ID, smsId).putExtra(SmsStatusReceiver.EXTRA_TMP, tmp)
                .putExtra(SmsStatusReceiver.EXTRA_CONV, threadId).putExtra(SmsStatusReceiver.EXTRA_LAST, last),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val sent = ArrayList(parts.indices.map { pending(SmsStatusReceiver.ACTION_SENT, it == parts.lastIndex) })
        val delivered = ArrayList(parts.indices.map { pending(SmsStatusReceiver.ACTION_DELIVERED, it == parts.lastIndex) })
        smsManager().sendMultipartTextMessage(to[0], null, parts, sent, delivered)
        if (smsId > 0) emitMessage(smsId, tmp)
    }

    /** Called by SmsStatusReceiver when the radio reports on a sent message. */
    internal fun onSendResult(smsId: Long, tmp: String, conv: Long, sent: Boolean, ok: Boolean) = worker.execute {
        if (smsId > 0) {
            if (sent) store.setOutgoingResult(smsId, type = if (ok) Telephony.Sms.MESSAGE_TYPE_SENT else Telephony.Sms.MESSAGE_TYPE_FAILED)
            else store.setOutgoingResult(smsId, status = if (ok) Telephony.Sms.STATUS_COMPLETE else Telephony.Sms.STATUS_FAILED)
            emitMessage(smsId, tmp)
        } else {
            // Not the default app: Android stored the message; update the UI's placeholder by its tmp id.
            emit(JSONObject().put("type", "message").put("msg", JSONObject()
                .put("id", tmp).put("tmp", tmp).put("conv", conv.toString()).put("me", true).put("from", "You")
                .put("time", System.currentTimeMillis())
                .put("status", if (!ok) "failed" else if (sent) "sent" else "delivered")))
        }
    }

    internal fun resultOk(code: Int) = code == Activity.RESULT_OK
}
