package phoneprint.ipp

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.Calendar
import java.util.TimeZone

/** The message was not valid IPP, or broke one of our limits. */
class IppException(message: String, val status: Int = Status.BAD_REQUEST) : IOException(message)

object Tag {
    const val OPERATION = 0x01
    const val JOB = 0x02
    const val END = 0x03
    const val PRINTER = 0x04
    const val UNSUPPORTED_GROUP = 0x05

    const val UNSUPPORTED = 0x10
    const val UNKNOWN = 0x12
    const val NO_VALUE = 0x13
    const val INTEGER = 0x21
    const val BOOLEAN = 0x22
    const val ENUM = 0x23
    const val OCTETS = 0x30
    const val DATE = 0x31
    const val RESOLUTION = 0x32
    const val RANGE = 0x33
    const val BEGIN_COLLECTION = 0x34
    const val TEXT_LANG = 0x35
    const val NAME_LANG = 0x36
    const val END_COLLECTION = 0x37
    const val TEXT = 0x41
    const val NAME = 0x42
    const val KEYWORD = 0x44
    const val URI = 0x45
    const val URI_SCHEME = 0x46
    const val CHARSET = 0x47
    const val LANGUAGE = 0x48
    const val MIME = 0x49
    const val MEMBER_NAME = 0x4a
}

object Op {
    const val PRINT_JOB = 0x0002
    const val VALIDATE_JOB = 0x0004
    const val CREATE_JOB = 0x0005
    const val SEND_DOCUMENT = 0x0006
    const val CANCEL_JOB = 0x0008
    const val GET_JOB_ATTRIBUTES = 0x0009
    const val GET_JOBS = 0x000a
    const val GET_PRINTER_ATTRIBUTES = 0x000b
    const val CANCEL_MY_JOBS = 0x0039
    const val CLOSE_JOB = 0x003b
    const val IDENTIFY_PRINTER = 0x003c
}

object Status {
    const val OK = 0x0000
    const val OK_IGNORED = 0x0001
    const val BAD_REQUEST = 0x0400
    const val FORBIDDEN = 0x0401
    const val NOT_POSSIBLE = 0x0404
    const val TIMEOUT = 0x0405
    const val NOT_FOUND = 0x0406
    const val ENTITY_TOO_LARGE = 0x0408
    const val FORMAT_NOT_SUPPORTED = 0x040a
    const val ATTRIBUTES_NOT_SUPPORTED = 0x040b
    const val CHARSET_NOT_SUPPORTED = 0x040d
    const val COMPRESSION_NOT_SUPPORTED = 0x040f
    const val INTERNAL_ERROR = 0x0500
    const val OPERATION_NOT_SUPPORTED = 0x0501
    const val VERSION_NOT_SUPPORTED = 0x0503
    const val NOT_ACCEPTING = 0x0506
    const val BUSY = 0x0507
    const val MULTIPLE_DOCUMENTS_NOT_SUPPORTED = 0x0509
}

data class Resolution(val x: Int, val y: Int, val perInch: Boolean = true)
data class IntRangeValue(val low: Int, val high: Int)
class Collection(val attrs: List<Attr>) {
    operator fun get(name: String) = attrs.firstOrNull { it.name == name }
}

/** One value: its wire tag, and an Int, Boolean, String, ByteArray, Resolution, IntRangeValue, Collection or null. */
class Value(val tag: Int, val v: Any?)

class Attr(val name: String, val values: List<Value>) {
    constructor(name: String, tag: Int, vararg v: Any?) : this(name, v.map { Value(tag, it) })

    val tag get() = values.firstOrNull()?.tag ?: Tag.NO_VALUE
    val string get() = values.firstOrNull()?.v as? String
    val int get() = values.firstOrNull()?.v as? Int
    val bool get() = values.firstOrNull()?.v as? Boolean
    val collection get() = values.firstOrNull()?.v as? Collection
    val strings get() = values.mapNotNull { it.v as? String }
}

class Group(val tag: Int, val attrs: MutableList<Attr> = ArrayList()) {
    operator fun get(name: String) = attrs.firstOrNull { it.name == name }
}

class Message(val major: Int, val minor: Int, val code: Int, val requestId: Int, val groups: MutableList<Group> = ArrayList()) {
    fun group(tag: Int) = groups.firstOrNull { it.tag == tag }
    fun op(name: String) = group(Tag.OPERATION)?.get(name)

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeByte(major); out.writeByte(minor); out.writeShort(code); out.writeInt(requestId)
        for (g in groups) {
            out.writeByte(g.tag)
            for (a in g.attrs) writeAttr(out, a.name, a.values)
        }
        out.writeByte(Tag.END)
        return bytes.toByteArray()
    }

    companion object {
        // Real clients send a few dozen attributes. These limits only stop hostile messages.
        private const val MAX_BYTES = 256 * 1024
        private const val MAX_VALUES = 4000
        private const val MAX_DEPTH = 6

        /** Reads the attributes and leaves [input] at the first byte of the document. */
        fun decode(input: InputStream): Message = Decoder(input).message()

        private fun writeAttr(out: DataOutputStream, name: String, values: List<Value>) {
            values.forEachIndexed { i, value -> writeValue(out, if (i == 0) name else "", value) }
        }

        private fun writeValue(out: DataOutputStream, name: String, value: Value) {
            out.writeByte(value.tag)
            val n = name.toByteArray()
            out.writeShort(n.size); out.write(n)
            when (val v = value.v) {
                null -> out.writeShort(0)
                is Int -> { out.writeShort(4); out.writeInt(v) }
                is Boolean -> { out.writeShort(1); out.writeByte(if (v) 1 else 0) }
                is String -> { val b = v.toByteArray(); out.writeShort(b.size); out.write(b) }
                is ByteArray -> { out.writeShort(v.size); out.write(v) }
                is Resolution -> { out.writeShort(9); out.writeInt(v.x); out.writeInt(v.y); out.writeByte(if (v.perInch) 3 else 4) }
                is IntRangeValue -> { out.writeShort(8); out.writeInt(v.low); out.writeInt(v.high) }
                is Collection -> {
                    out.writeShort(0)
                    for (member in v.attrs) {
                        writeValue(out, "", Value(Tag.MEMBER_NAME, member.name))
                        member.values.forEach { writeValue(out, "", it) }
                    }
                    out.writeByte(Tag.END_COLLECTION); out.writeShort(0); out.writeShort(0)
                }
                else -> error("cannot encode ${v.javaClass}")
            }
        }

        /** An IPP dateTime (RFC 2579) for a time in milliseconds. */
        fun date(millis: Long): ByteArray {
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
            val y = c.get(Calendar.YEAR)
            return byteArrayOf(
                (y shr 8).toByte(), y.toByte(), (c.get(Calendar.MONTH) + 1).toByte(), c.get(Calendar.DAY_OF_MONTH).toByte(),
                c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), c.get(Calendar.SECOND).toByte(),
                (c.get(Calendar.MILLISECOND) / 100).toByte(), '+'.code.toByte(), 0, 0,
            )
        }
    }

    private class Decoder(input: InputStream) {
        private val input = DataInputStream(input)
        private var budget = MAX_BYTES
        private var valuesLeft = MAX_VALUES

        fun message(): Message {
            try {
                val m = Message(byte(), byte(), short(), int())
                var group: Group? = null
                var name = ""
                var values = ArrayList<Value>()
                fun flush() {
                    if (values.isNotEmpty()) (group ?: throw IppException("attribute outside a group")).attrs += Attr(name, values)
                    values = ArrayList()
                }
                while (true) {
                    val tag = byte()
                    if (tag < 0x10) {
                        flush()
                        if (tag == Tag.END) return m
                        group = Group(tag).also { m.groups += it }
                        if (m.groups.size > 100) throw IppException("too many groups")
                        name = ""
                        continue
                    }
                    val n = String(bytes(short()))
                    if (n.isNotEmpty()) { flush(); name = n } else if (values.isEmpty()) throw IppException("value without a name")
                    values.add(value(tag, 0))
                }
            } catch (e: EOFException) {
                throw IppException("message ended early")
            }
        }

        private fun value(tag: Int, depth: Int): Value {
            if (--valuesLeft < 0) throw IppException("too many values")
            val length = short()
            if (tag == Tag.BEGIN_COLLECTION) {
                bytes(length)
                return Value(tag, collection(depth + 1))
            }
            val b = bytes(length)
            fun int(at: Int) = (b[at].toInt() and 255 shl 24) or (b[at + 1].toInt() and 255 shl 16) or (b[at + 2].toInt() and 255 shl 8) or (b[at + 3].toInt() and 255)
            fun need(size: Int) { if (b.size != size) throw IppException("wrong length for tag $tag") }
            val v: Any? = when (tag) {
                Tag.INTEGER, Tag.ENUM -> { need(4); int(0) }
                Tag.BOOLEAN -> { need(1); b[0].toInt() != 0 }
                Tag.RESOLUTION -> { need(9); Resolution(int(0), int(4), b[8].toInt() == 3) }
                Tag.RANGE -> { need(8); IntRangeValue(int(0), int(4)) }
                Tag.TEXT_LANG, Tag.NAME_LANG -> withoutLanguage(b)
                Tag.DATE, Tag.OCTETS -> b
                in 0x10..0x1f -> null
                in 0x40..0x5f -> String(b)
                else -> b
            }
            return Value(if (tag == Tag.TEXT_LANG) Tag.TEXT else if (tag == Tag.NAME_LANG) Tag.NAME else tag, v)
        }

        private fun withoutLanguage(b: ByteArray): String {
            fun len(at: Int) = if (at + 2 <= b.size) (b[at].toInt() and 255 shl 8) or (b[at + 1].toInt() and 255) else throw IppException("bad text with language")
            val text = 2 + len(0)
            val size = len(text)
            if (text + 2 + size != b.size) throw IppException("bad text with language")
            return String(b, text + 2, size)
        }

        private fun collection(depth: Int): Collection {
            if (depth > MAX_DEPTH) throw IppException("collections nested too deeply")
            val attrs = ArrayList<Attr>()
            var name: String? = null
            var values = ArrayList<Value>()
            fun flush() {
                name?.let { attrs += Attr(it, values) }
                values = ArrayList()
            }
            while (true) {
                val tag = byte()
                if (tag < 0x10) throw IppException("collection not closed")
                bytes(short())
                when (tag) {
                    Tag.END_COLLECTION -> { bytes(short()); flush(); return Collection(attrs) }
                    Tag.MEMBER_NAME -> { flush(); name = String(bytes(short())) }
                    else -> { if (name == null) throw IppException("collection value without a name"); values.add(value(tag, depth)) }
                }
            }
        }

        private fun spend(n: Int) { budget -= n; if (budget < 0) throw IppException("message too large", Status.ENTITY_TOO_LARGE) }
        private fun byte(): Int { spend(1); return input.readUnsignedByte() }
        private fun short(): Int { spend(2); return input.readUnsignedShort() }
        private fun int(): Int { spend(4); return input.readInt() }
        private fun bytes(n: Int): ByteArray { spend(n); return ByteArray(n).also { input.readFully(it) } }
    }
}
