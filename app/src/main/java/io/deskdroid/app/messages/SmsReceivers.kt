package io.deskdroid.app.messages

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.Notification
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import io.deskdroid.app.R

/** SMS_DELIVER: only the default SMS app gets it, and must store the message itself. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        val address = parts[0].displayOriginatingAddress ?: return
        val body = parts.joinToString("") { it.displayMessageBody ?: "" }
        val subId = intent.getIntExtra("subscription", -1)
        val pending = goAsync()
        Thread {
            try {
                val store = SmsStore(c)
                val (thread, id) = store.insertIncoming(address, body, parts[0].timestampMillis, subId)
                SmsBridge.start(c)
                if (id > 0) SmsBridge.emitMessage(id)
                MessageNotifications.incoming(c, thread, store.displayName(address), body)
            } finally { pending.finish() }
        }.start()
    }
}

/**
 * SMS_RECEIVED: every app with RECEIVE_SMS gets it. When another app is the default (it stores
 * the message), this only tells the UIs to refresh.
 */
class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (SmsBridge.isDefaultApp(c)) return // SmsDeliverReceiver handles it
        SmsBridge.start(c)
        SmsBridge.emit(org.json.JSONObject().put("type", "refresh"))
    }
}

/**
 * WAP_PUSH_DELIVER (incoming MMS). A default SMS app must declare it. Downloading and
 * parsing MMS isn't built yet, so for now the user is told to expect it.
 */
class MmsWapPushReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        MessageNotifications.notice(c, "Picture or group message received",
            "DeskDroid can't download MMS yet. Set another SMS app as default to see it.")
    }
}

/** Results for messages this app sent (both "sent" and "delivered"). */
class SmsStatusReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SENT = "io.deskdroid.app.messages.SMS_SENT"
        const val ACTION_DELIVERED = "io.deskdroid.app.messages.SMS_DELIVERED"
        const val EXTRA_SMS_ID = "sms_id"
        const val EXTRA_TMP = "tmp"
        const val EXTRA_CONV = "conv"
        const val EXTRA_LAST = "last"
    }

    override fun onReceive(c: Context, intent: Intent) {
        // A long text is several parts; report once, on the last part.
        if (!intent.getBooleanExtra(EXTRA_LAST, true)) return
        SmsBridge.start(c)
        val sent = intent.action == ACTION_SENT
        val ok = if (sent) SmsBridge.resultOk(resultCode)
        else {
            // The delivery report's PDU carries the status: 0 means delivered.
            val pdu = intent.getByteArrayExtra("pdu")
            val fmt = intent.getStringExtra("format")
            pdu == null || android.telephony.SmsMessage.createFromPdu(pdu, fmt)?.status?.let { it == 0 } ?: true
        }
        SmsBridge.onSendResult(intent.getLongExtra(EXTRA_SMS_ID, -1), intent.getStringExtra(EXTRA_TMP) ?: "",
            intent.getLongExtra(EXTRA_CONV, -1), sent, ok)
    }
}

/** "Respond via message" from the phone's incoming-call screen; required of a default SMS app. */
class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val to = intent?.data?.schemeSpecificPart?.substringBefore('?')
        if (!text.isNullOrBlank() && !to.isNullOrBlank()) {
            val sm = getSystemService(SmsManager::class.java)
            val store = SmsStore(this)
            val thread = Telephony.Threads.getOrCreateThreadId(this, to)
            if (SmsBridge.isDefaultApp(this)) store.insertOutgoing(thread, to, text).let { store.setOutgoingResult(it, type = Telephony.Sms.MESSAGE_TYPE_SENT) }
            sm.sendMultipartTextMessage(to, null, sm.divideMessage(text), null, null)
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

object MessageNotifications {
    private const val CHANNEL = "messages"

    private fun channel(c: Context) = c.getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH))

    fun incoming(c: Context, thread: Long, from: String, body: String) {
        channel(c)
        val open = PendingIntent.getActivity(c, thread.toInt(),
            Intent(c, MessagesActivity::class.java).putExtra(MessagesActivity.EXTRA_CONV, thread.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(from).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).setCategory(Notification.CATEGORY_MESSAGE).build()
        c.getSystemService(NotificationManager::class.java).notify("sms", thread.toInt(), n)
    }

    fun notice(c: Context, title: String, text: String) {
        channel(c)
        val n = Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text).setAutoCancel(true).build()
        c.getSystemService(NotificationManager::class.java).notify("sms-notice", 1, n)
    }
}
