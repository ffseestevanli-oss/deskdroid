package io.deskdroid.app

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Just enough of a D-Bus client for DeskDroid's app process to read the
 * desktop's session bus (NativeDesk.startSessionBus): it signs in with the
 * app's own uid (EXTERNAL), calls methods and receives signals. Plain Kotlin
 * over any byte stream (a LocalSocket on the phone), with no native library.
 *
 * Values come back as Kotlin types: strings (s, o, g), Int (y, n, q, i, u, h),
 * Long (x, t), Double, Boolean, List (arrays, structs), Map (a{..}); a variant
 * is just its value.
 */
class DBusClient(private val input: InputStream, private val output: OutputStream) {
    class Message(
        val type: Int,
        val serial: Int,
        val replySerial: Int,
        val sender: String?,
        val path: String?,
        val iface: String?,
        val member: String?,
        val error: String?,
        val body: List<Any?>,
    ) {
        val isError get() = type == ERROR
    }

    @Volatile var onSignal: ((Message) -> Unit)? = null
    private val replies = HashMap<Int, (Message) -> Unit>()
    private var serial = 0
    private val writeLock = Any()

    /** Signs in and says Hello; returns this connection's unique name. */
    fun connect(uid: Int): String {
        output.write(0)
        val hex = uid.toString().toByteArray().joinToString("") { "%02x".format(it) }
        output.write("AUTH EXTERNAL $hex\r\n".toByteArray())
        output.flush()
        val answer = readLine()
        if (!answer.startsWith("OK")) throw java.io.IOException("D-Bus refused the sign-in: $answer")
        output.write("BEGIN\r\n".toByteArray())
        output.flush()
        val hello = send(CALL, BUS, BUS_PATH, BUS, "Hello", "", emptyList(), null)
        while (true) {
            val m = read()
            if (m.replySerial == hello) {
                if (m.isError) throw java.io.IOException("D-Bus Hello: ${m.error}")
                return m.body.firstOrNull() as String
            }
        }
    }

    /** Calls a method; [reply] runs on the reading thread (see [run]) with the answer or error. */
    fun call(dest: String, path: String, iface: String, member: String,
             sig: String = "", args: List<Any?> = emptyList(), reply: ((Message) -> Unit)? = null) {
        send(CALL, dest, path, iface, member, sig, args, reply)
    }

    /** Reads messages until the connection closes, handing out replies and signals. */
    fun run() {
        while (true) {
            val m = try { read() } catch (_: EOFException) { return }
            when (m.type) {
                RETURN, ERROR -> synchronized(replies) { replies.remove(m.replySerial) }?.invoke(m)
                SIGNAL -> onSignal?.invoke(m)
            }
        }
    }

    private fun send(type: Int, dest: String, path: String, iface: String, member: String,
                     sig: String, args: List<Any?>, reply: ((Message) -> Unit)?): Int = synchronized(writeLock) {
        val n = ++serial
        if (reply != null) synchronized(replies) { replies[n] = reply }
        val body = Writer()
        val types = Sig(sig)
        for (a in args) body.write(types.next()!!, a)
        val m = Writer()
        m.byte('l'.code); m.byte(type); m.byte(0); m.byte(1)
        m.u32(body.size); m.u32(n)
        val fields = mutableListOf(
            listOf(1, Variant("o", path)), listOf(3, Variant("s", member)), listOf(6, Variant("s", dest)))
        if (iface.isNotEmpty()) fields += listOf(2, Variant("s", iface))
        if (sig.isNotEmpty()) fields += listOf(8, Variant("g", sig))
        m.write("a(yv)", fields)
        m.align(8)
        output.write(m.bytes())
        output.write(body.bytes())
        output.flush()
        n
    }

    private fun readLine(): String {
        val b = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException()
            if (c == '\n'.code) return b.toString().trimEnd('\r')
            b.append(c.toChar())
        }
    }

    private fun readFully(n: Int): ByteArray {
        val a = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(a, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return a
    }

    private fun read(): Message {
        val head = readFully(16)
        val order = if (head[0] == 'B'.code.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val hb = ByteBuffer.wrap(head).order(order)
        val bodyLen = hb.getInt(4)
        val fieldsLen = hb.getInt(12)
        val headerLen = (16 + fieldsLen + 7) and 7.inv()
        if (bodyLen < 0 || fieldsLen < 0 || headerLen + bodyLen > MAX_MESSAGE) throw java.io.IOException("D-Bus message too big")
        val all = head + readFully(headerLen - 16 + bodyLen)
        val r = Reader(ByteBuffer.wrap(all).order(order))
        r.pos = 12
        @Suppress("UNCHECKED_CAST")
        val fields = r.read("a(yv)") as List<List<Any?>>
        val f = fields.associate { (it[0] as Int) to it[1] }
        r.pos = headerLen
        val sig = f[8] as String? ?: ""
        val body = mutableListOf<Any?>()
        val types = Sig(sig)
        while (true) body += r.read(types.next() ?: break)
        return Message(all[1].toInt(), hb.getInt(8), (f[5] as Int?) ?: 0, f[7] as String?, f[1] as String?,
            f[2] as String?, f[3] as String?, f[4] as String?, body)
    }

    /** A value with its own type, for writing variants. */
    class Variant(val sig: String, val value: Any?)

    /** Walks a signature one complete type at a time. */
    private class Sig(val s: String) {
        var i = 0
        fun next(): String? {
            if (i >= s.length) return null
            val start = i
            skip()
            return s.substring(start, i)
        }
        private fun skip() {
            when (s[i++]) {
                'a' -> skip()
                '(' -> { while (s[i] != ')') skip(); i++ }
                '{' -> { while (s[i] != '}') skip(); i++ }
            }
        }
    }

    private class Writer {
        private val out = ByteArrayOutputStream()
        val size get() = out.size()
        fun bytes(): ByteArray = out.toByteArray()
        fun byte(b: Int) = out.write(b)
        fun align(n: Int) { while (out.size() % n != 0) out.write(0) }
        fun u32(v: Int) { align(4); for (k in 0 until 4) out.write((v ushr (8 * k)) and 0xff) }
        fun u64(v: Long) { align(8); for (k in 0 until 8) out.write(((v ushr (8 * k)) and 0xff).toInt()) }

        fun write(t: String, v: Any?) {
            when (t[0]) {
                'y' -> byte((v as Number).toInt())
                'b' -> u32(if (v as Boolean) 1 else 0)
                'n', 'q' -> { align(2); val x = (v as Number).toInt(); byte(x and 0xff); byte((x shr 8) and 0xff) }
                'i', 'u', 'h' -> u32((v as Number).toInt())
                'x', 't' -> u64((v as Number).toLong())
                'd' -> u64(java.lang.Double.doubleToRawLongBits((v as Number).toDouble()))
                's', 'o' -> { val b = (v as String).toByteArray(); u32(b.size); out.write(b); byte(0) }
                'g' -> { val b = (v as String).toByteArray(); byte(b.size); out.write(b); byte(0) }
                'v' -> { val x = v as Variant; write("g", x.sig); write(x.sig, x.value) }
                '(' -> {
                    align(8)
                    val types = Sig(t.substring(1, t.length - 1))
                    for (item in v as List<*>) write(types.next()!!, item)
                }
                'a' -> {
                    val elem = t.substring(1)
                    align(4)
                    val lenAt = out.size()
                    u32(0)
                    align(if (elem[0] in "x t d ( {") 8 else 1)
                    val start = out.size()
                    if (elem[0] == '{') {
                        val kt = elem.substring(1, 2); val vt = elem.substring(2, elem.length - 1)
                        for ((k, x) in v as Map<*, *>) { align(8); write(kt, k); write(vt, x) }
                    } else for (item in v as List<*>) write(elem, item)
                    val len = out.size() - start
                    val b = out.toByteArray()
                    for (k in 0 until 4) b[lenAt + k] = ((len ushr (8 * k)) and 0xff).toByte()
                    out.reset(); out.write(b)
                }
                else -> throw IllegalArgumentException("D-Bus type $t")
            }
        }
    }

    private class Reader(val b: ByteBuffer) {
        var pos = 0
        fun align(n: Int) { pos = (pos + n - 1) / n * n }

        fun read(t: String): Any? = when (t[0]) {
            'y' -> b.get(pos++).toInt() and 0xff
            'b' -> { align(4); (b.getInt(pos) != 0).also { pos += 4 } }
            'n' -> { align(2); b.getShort(pos).toInt().also { pos += 2 } }
            'q' -> { align(2); (b.getShort(pos).toInt() and 0xffff).also { pos += 2 } }
            'i', 'u', 'h' -> { align(4); b.getInt(pos).also { pos += 4 } }
            'x', 't' -> { align(8); b.getLong(pos).also { pos += 8 } }
            'd' -> { align(8); b.getDouble(pos).also { pos += 8 } }
            's', 'o' -> { align(4); val n = b.getInt(pos); pos += 4; str(n) }
            'g' -> { val n = b.get(pos++).toInt() and 0xff; str(n) }
            'v' -> read(read("g") as String)
            '(' -> {
                align(8)
                val types = Sig(t.substring(1, t.length - 1))
                buildList { while (true) add(read(types.next() ?: break)) }
            }
            'a' -> {
                val elem = t.substring(1)
                align(4)
                val len = b.getInt(pos); pos += 4
                if (len < 0 || len > b.limit() - pos) throw java.io.IOException("bad D-Bus array")
                align(if (elem[0] in "x t d ( {") 8 else 1)
                val end = pos + len
                if (elem[0] == '{') {
                    val kt = elem.substring(1, 2); val vt = elem.substring(2, elem.length - 1)
                    val map = LinkedHashMap<Any?, Any?>()
                    while (pos < end) { align(8); val k = read(kt); map[k] = read(vt) }
                    map
                } else buildList { while (pos < end) add(read(elem)) }
            }
            else -> throw java.io.IOException("D-Bus type $t")
        }

        private fun str(n: Int): String {
            if (n < 0 || pos + n > b.limit()) throw java.io.IOException("bad D-Bus string")
            val s = String(b.array(), pos, n, Charsets.UTF_8)
            pos += n + 1
            return s
        }
    }

    companion object {
        const val CALL = 1
        const val RETURN = 2
        const val ERROR = 3
        const val SIGNAL = 4
        const val BUS = "org.freedesktop.DBus"
        const val BUS_PATH = "/org/freedesktop/DBus"
        private const val MAX_MESSAGE = 128 * 1024 * 1024
    }
}
