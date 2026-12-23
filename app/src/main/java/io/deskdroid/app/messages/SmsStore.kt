package io.deskdroid.app.messages

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's own SMS/MMS database (Telephony provider), in the shapes ddmsgd and the
 * shared UI use. Nothing is copied out of it: SMS mode reads and writes Android's store,
 * so history stays with the phone and any SMS app sees the same messages.
 *
 * Ids: a conversation is its Telephony thread id; a message is "sms-<id>" or "mms-<id>".
 */
class SmsStore(private val c: Context) {
    private val cr = c.contentResolver
    private val names = HashMap<String, String>()

    fun conversations(limit: Int = 100): JSONArray {
        val out = JSONArray()
        val uri = Uri.parse("content://mms-sms/conversations?simple=true")
        val cols = arrayOf("_id", "date", "snippet", "read", "recipient_ids")
        cr.query(uri, cols, null, null, "date DESC")?.use { cur ->
            while (cur.moveToNext() && out.length() < limit) {
                val id = cur.getLong(0)
                val addresses = recipients(cur.getString(4) ?: "")
                if (addresses.isEmpty()) continue
                out.put(JSONObject()
                    .put("id", id.toString())
                    .put("name", addresses.joinToString(", ") { displayName(it) })
                    .put("snippet", cur.getString(2) ?: "")
                    .put("time", cur.getLong(1))
                    .put("unread", cur.getInt(3) == 0)
                    .put("group", addresses.size > 1)
                    .put("rcs", false)
                    .put("color", color(addresses.first())))
            }
        }
        return out
    }

    fun conversation(threadId: Long): JSONObject? {
        val all = conversations(500)
        for (i in 0 until all.length()) if (all.getJSONObject(i).getString("id") == threadId.toString()) return all.getJSONObject(i)
        return null
    }

    /** Newest page of a thread, oldest first; [before] is a unix-ms cursor from the last page. */
    fun messages(threadId: Long, before: Long?, limit: Int = 50): JSONObject {
        val rows = ArrayList<JSONObject>()
        val sel = "thread_id = ?" + if (before != null) " AND date < ?" else ""
        val args = if (before != null) arrayOf(threadId.toString(), before.toString()) else arrayOf(threadId.toString())
        cr.query(Telephony.Sms.CONTENT_URI, arrayOf("_id", "address", "body", "date", "type", "status", "read"),
            sel, args, "date DESC LIMIT $limit")?.use { cur ->
            while (cur.moveToNext()) rows.add(smsRow(cur.getLong(0), cur.getString(1), cur.getString(2), cur.getLong(3), cur.getInt(4), cur.getInt(5), threadId))
        }
        // MMS dates are in seconds.
        val mmsSel = "thread_id = ?" + if (before != null) " AND date < ?" else ""
        val mmsArgs = if (before != null) arrayOf(threadId.toString(), (before / 1000).toString()) else arrayOf(threadId.toString())
        cr.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "date", "msg_box"), mmsSel, mmsArgs, "date DESC LIMIT $limit")?.use { cur ->
            while (cur.moveToNext()) rows.add(mmsRow(cur.getLong(0), cur.getLong(1) * 1000, cur.getInt(2), threadId))
        }
        rows.sortByDescending { it.getLong("time") }
        val page = rows.take(limit).reversed()
        val arr = JSONArray().also { a -> page.forEach { a.put(it) } }
        val next = if (rows.size >= limit && page.isNotEmpty()) page.first().getLong("time").toString() else ""
        return JSONObject().put("messages", arr).put("before", next)
    }

    private fun smsRow(id: Long, address: String?, body: String?, date: Long, type: Int, status: Int, threadId: Long): JSONObject {
        val me = type != Telephony.Sms.MESSAGE_TYPE_INBOX
        val word = when {
            !me -> "received"
            type == Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
            type == Telephony.Sms.MESSAGE_TYPE_OUTBOX || type == Telephony.Sms.MESSAGE_TYPE_QUEUED -> "sending"
            status == Telephony.Sms.STATUS_COMPLETE -> "delivered"
            else -> "sent"
        }
        return JSONObject()
            .put("id", "sms-$id").put("conv", threadId.toString())
            .put("from", if (me) "You" else displayName(address ?: ""))
            .put("me", me).put("text", body ?: "").put("time", date).put("status", word)
    }

    private fun mmsRow(id: Long, date: Long, box: Int, threadId: Long): JSONObject {
        val me = box != Telephony.Mms.MESSAGE_BOX_INBOX
        val text = StringBuilder()
        val media = JSONArray()
        cr.query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text", "name", "cl"), "mid = ?", arrayOf(id.toString()), null)?.use { cur ->
            while (cur.moveToNext()) {
                val ct = cur.getString(1) ?: continue
                when {
                    ct == "text/plain" -> text.append(cur.getString(2) ?: "")
                    ct == "application/smil" -> {}
                    else -> media.put(JSONObject().put("id", "mms-part-${cur.getLong(0)}").put("mime", ct)
                        .put("name", cur.getString(3) ?: cur.getString(4) ?: ct).put("size", 0))
                }
            }
        }
        var from = "You"
        if (!me) {
            // Sender address: type 137 (FROM) in the MMS address table.
            cr.query(Uri.parse("content://mms/$id/addr"), arrayOf("address"), "type = 137", null, null)?.use { cur ->
                if (cur.moveToFirst()) from = displayName(cur.getString(0) ?: "")
            }
        }
        return JSONObject()
            .put("id", "mms-$id").put("conv", threadId.toString()).put("from", from).put("me", me)
            .put("text", text.toString()).put("time", date).put("status", if (me) "sent" else "received")
            .put("media", media)
    }

    /** Stores an incoming SMS. Only the default SMS app does this; otherwise that app does. */
    fun insertIncoming(address: String, body: String, sentAt: Long, subId: Int): Pair<Long, Long> {
        val thread = Telephony.Threads.getOrCreateThreadId(c, address)
        val v = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis()); put(Telephony.Sms.DATE_SENT, sentAt)
            put(Telephony.Sms.READ, 0); put(Telephony.Sms.SEEN, 0); put(Telephony.Sms.THREAD_ID, thread)
            put(Telephony.Sms.SUBSCRIPTION_ID, subId)
        }
        val uri = cr.insert(Telephony.Sms.Inbox.CONTENT_URI, v)
        return thread to (uri?.lastPathSegment?.toLongOrNull() ?: -1)
    }

    /** The default SMS app records its own sent messages; Android only does it for other apps. */
    fun insertOutgoing(threadId: Long, address: String, body: String): Long {
        val v = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis()); put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.THREAD_ID, threadId); put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
        }
        return cr.insert(Telephony.Sms.CONTENT_URI, v)?.lastPathSegment?.toLongOrNull() ?: -1
    }

    fun setOutgoingResult(smsId: Long, type: Int? = null, status: Int? = null) {
        val v = ContentValues()
        type?.let { v.put(Telephony.Sms.TYPE, it) }
        status?.let { v.put(Telephony.Sms.STATUS, it) }
        if (v.size() > 0) cr.update(Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, smsId.toString()), v, null, null)
    }

    fun message(smsId: Long): JSONObject? =
        cr.query(Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, smsId.toString()),
            arrayOf("_id", "address", "body", "date", "type", "status", "thread_id"), null, null, null)?.use { cur ->
            if (!cur.moveToFirst()) null
            else smsRow(cur.getLong(0), cur.getString(1), cur.getString(2), cur.getLong(3), cur.getInt(4), cur.getInt(5), cur.getLong(6))
        }

    fun markRead(threadId: Long) {
        val v = ContentValues().apply { put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1) }
        cr.update(Telephony.Sms.CONTENT_URI, v, "thread_id = ? AND read = 0", arrayOf(threadId.toString()))
        cr.update(Telephony.Mms.CONTENT_URI, ContentValues().apply { put(Telephony.Mms.READ, 1) },
            "thread_id = ? AND read = 0", arrayOf(threadId.toString()))
    }

    /** Addresses of a thread, for sending. */
    fun threadAddresses(threadId: Long): List<String> {
        cr.query(Uri.parse("content://mms-sms/conversations?simple=true"), arrayOf("_id", "recipient_ids"),
            "_id = ?", arrayOf(threadId.toString()), null)?.use { cur ->
            if (cur.moveToFirst()) return recipients(cur.getString(1) ?: "")
        }
        return emptyList()
    }

    private fun recipients(ids: String): List<String> {
        val list = ids.split(' ').filter { it.isNotBlank() }
        if (list.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        cr.query(Uri.parse("content://mms-sms/canonical-addresses"), arrayOf("_id", "address"),
            "_id IN (${list.joinToString(",") { "?" }})", list.toTypedArray(), null)?.use { cur ->
            while (cur.moveToNext()) cur.getString(1)?.let { out.add(it) }
        }
        return out
    }

    /** Contact name if READ_CONTACTS is granted, else the number. */
    fun displayName(address: String): String = names.getOrPut(address) {
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
            cr.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) cur.getString(0) else null
            } ?: address
        } catch (e: SecurityException) {
            address
        }
    }

    private fun color(address: String): String {
        val palette = arrayOf("#4f8ef7", "#e57373", "#81c784", "#ffb74d", "#ba68c8", "#4db6ac", "#f06292", "#7986cb")
        return palette[Math.floorMod(address.hashCode(), palette.size)]
    }
}
