package app.printburrow

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import phoneprint.job.Ahead
import phoneprint.job.Format
import phoneprint.job.RenderTarget
import phoneprint.job.Renderer
import phoneprint.raster.DocumentException
import phoneprint.raster.Exif
import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.PageSource
import phoneprint.raster.Paper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/*
 * PDFs and photos come from strangers, and the code in Android that reads them has had holes. So they are opened in a
 * process of their own that may do nothing: no network, no files, no permissions. It gets one open document and a pipe,
 * and sends back rows of pixels. Every document gets a fresh process, which is ended afterwards.
 */

private const val OPEN = IBinder.FIRST_CALL_TRANSACTION
private const val END = IBinder.FIRST_CALL_TRANSACTION + 1
private const val MARK_PAGE = 1
private const val MARK_END = 0
private const val MARK_ERROR = 2
private const val MARK_COUNT = 3
private const val ROW_WHITE: Byte = 0
private const val ROW_DOTS: Byte = 1
private const val PAGE_NS = 180_000_000_000L
private const val ALL_NS = 2 * 3600_000_000_000L

/** The side of the app: asks for a drawing and reads the rows. */
class SafeRenderer(private val context: Context) : Renderer {
    override fun open(file: File, format: Format, target: RenderTarget): PageSource = Remote(file, format, target)

    private inner class Remote(file: File, format: Format, private val target: RenderTarget) : PageSource, ServiceConnection {
        private val ready = CountDownLatch(1)
        @Volatile private var binder: IBinder? = null
        @Volatile private var closed = false
        /** How long the drawing process has kept us waiting: for this page, and for the whole document. */
        @Volatile private var busySince = 0L
        @Volatile private var pageTime = 0L
        @Volatile private var allTime = 0L
        @Volatile private var over = false
        private var input: DataInputStream? = null
        private var page: RemotePage? = null
        override var count: Int? = null; private set

        init {
            try {
                if (!context.bindService(Intent(context, DrawingService::class.java), this, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)) throw IOException("drawing service")
                if (!ready.await(20, TimeUnit.SECONDS)) throw IOException("drawing service does not start")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { document ->
                    val ask = Parcel.obtain(); val answer = Parcel.obtain()
                    try {
                        val m = target.media
                        document.writeToParcel(ask, 0)
                        ask.writeInt(format.ordinal)
                        ask.writeIntArray(intArrayOf(m.paper.width, m.paper.height, m.left, m.top, m.right, m.bottom, m.dpi))
                        ask.writeInt(if (target.colour) 1 else 0); ask.writeInt(if (target.fill) 1 else 0)
                        ask.writeIntArray(target.pages.flatMap { listOf(it.first, it.last) }.toIntArray())
                        binder!!.transact(OPEN, ask, answer, 0)
                        val pipe = ParcelFileDescriptor.CREATOR.createFromParcel(answer)
                        input = DataInputStream(Pipe(pipe).buffered(256 * 1024))
                    } finally { ask.recycle(); answer.recycle() }
                }
                Thread(::watch, "drawing-watch").apply { isDaemon = true }.start()
            } catch (e: Exception) { close(); throw DocumentException("The phone could not open this document") }
        }

        /** A document made to keep the phone busy for ever is stopped. */
        private fun watch() {
            while (!closed) {
                Thread.sleep(1000)
                val since = busySince
                val now = if (since == 0L) 0L else System.nanoTime() - since
                if (pageTime + now > PAGE_NS || allTime + now > ALL_NS) { over = true; return end() }
            }
        }

        /** Never waits in the system for a process that may have been taken over and just does not answer. */
        private inner class Pipe(private val pipe: ParcelFileDescriptor) : java.io.InputStream() {
            private val poll = arrayOf(StructPollfd().apply { fd = pipe.fileDescriptor; events = OsConstants.POLLIN.toShort() })
            private val one = ByteArray(1)
            override fun read() = if (read(one, 0, 1) < 1) -1 else one[0].toInt() and 255
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                try {
                    while (true) {
                        if (over || closed) throw IOException("too slow")
                        if (Os.poll(poll, 1000) > 0) return Os.read(pipe.fileDescriptor, b, off, len).let { if (it == 0) -1 else it }
                    }
                } catch (e: ErrnoException) { throw IOException(e) }
            }
            override fun close() = pipe.close()
        }

        private fun <T> read(block: (DataInputStream) -> T): T {
            busySince = System.nanoTime().let { if (it == 0L) 1 else it }
            try { return block(input!!) }
            catch (e: DocumentException) { throw e }
            catch (e: IOException) { throw DocumentException("This document is damaged, or too complex for this phone") }
            finally { val t = System.nanoTime() - busySince; pageTime += t; allTime += t; busySince = 0 }
        }

        override fun next(): Page? {
            page?.skipRest()
            pageTime = 0
            return read { d ->
                when (d.readInt()) {
                    MARK_COUNT -> { count = d.readInt(); if (d.readInt() == MARK_PAGE) incoming(d) else throw IOException("page") }
                    MARK_PAGE -> incoming(d)
                    MARK_ERROR -> throw DocumentException(d.readUTF())
                    else -> null
                }
            }
        }

        private fun incoming(d: DataInputStream): Page {
            val w = d.readInt(); val h = d.readInt()
            val m = target.media
            if (w !in 1..m.fullWidth * 2 || h !in 1..m.fullHeight * 2) throw IOException("size")
            return RemotePage(w, h, m.dpi).also { page = it }
        }

        private inner class RemotePage(w: Int, h: Int, dpi: Int) : Page(w, h, dpi, dpi, if (target.colour) 3 else 1) {
            private var left = h
            override fun read(row: ByteArray) {
                // White rows come as one byte.
                this@Remote.read { white = it.readByte() == ROW_WHITE; if (white) row.fill(-1) else it.readFully(row, 0, stride) }
                left--
            }
            fun skipRest() { val row = ByteArray(stride); while (left > 0) read(row) }
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) { binder = service; ready.countDown() }
        override fun onServiceDisconnected(name: ComponentName) {}

        private fun end() {
            val p = Parcel.obtain()
            try { binder?.transact(END, p, null, IBinder.FLAG_ONEWAY) } catch (e: RemoteException) { } finally { p.recycle() }
        }

        override fun close() {
            if (closed) return
            closed = true
            end()
            try { input?.close() } catch (e: IOException) { }
            try { context.unbindService(this) } catch (e: IllegalArgumentException) { }
        }
    }
}

/** The side that touches the document. Runs in the process without rights. */
class DrawingService : Service() {
    override fun onBind(intent: Intent?): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
            OPEN -> {
                val document = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                val format = Format.values()[data.readInt()]
                val m = data.createIntArray()!!
                val colour = data.readInt() == 1; val fill = data.readInt() == 1
                val pages = data.createIntArray()!!.toList().chunked(2).map { it[0]..it[1] }
                val target = RenderTarget(Media(Paper("", "", m[0], m[1]), m[2], m[3], m[4], m[5], m[6]), colour, fill, pages)
                val pipe = ParcelFileDescriptor.createPipe()
                Thread({ draw(document, format, target, pipe[1]) }, "drawing").start()
                pipe[0].writeToParcel(reply!!, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                true
            }
            END -> { Process.killProcess(Process.myPid()); true }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    private fun draw(document: ParcelFileDescriptor, format: Format, target: RenderTarget, to: ParcelFileDescriptor) {
        val pipe = ParcelFileDescriptor.AutoCloseOutputStream(to)
        // Up to 8 MB ahead: the next part of the page is drawn while the last one is being printed.
        val ahead = Ahead(min(128, memory.memoryClass), "drawn") { b, n -> pipe.write(b, 0, n) }
        val out = DataOutputStream(ahead)
        try {
            try {
                if (format == Format.PDF) pdf(document, target, out) else photo(document, target, out)
                out.writeInt(MARK_END)
            } catch (e: DocumentException) { out.writeInt(MARK_ERROR); out.writeUTF(e.message ?: "") }
            catch (e: OutOfMemoryError) { out.writeInt(MARK_ERROR); out.writeUTF("This document is too large for this phone's memory") }
            out.flush()
        } catch (e: IOException) { /* The other side has stopped listening. */ }
        finally { ahead.close(); pipe.close() }
    }

    private val memory get() = getSystemService(ACTIVITY_SERVICE) as ActivityManager

    /**
     * Memory for one strip of a page. Pages are drawn in strips, because a whole one at 600 dpi needs 140 MB. Larger strips
     * were tried and are not faster, and the printer would have to wait longer for the first one.
     */
    private fun rowsInStrip(width: Int, height: Int): Int {
        val room = min(48L, max(8L, memory.memoryClass / 6L)) * 1024 * 1024
        return (room / (width * 4L)).toInt().coerceIn(min(64, height), height)
    }

    private fun pdf(document: ParcelFileDescriptor, target: RenderTarget, out: DataOutputStream) {
        val pdf = try { PdfRenderer(document) } catch (e: SecurityException) { throw DocumentException("This PDF is locked with a password") }
        catch (e: Exception) { throw DocumentException("This PDF is damaged") }
        val media = target.media
        val paperWidth = media.paper.width * 72 / 2540.0; val paperHeight = media.paper.height * 72 / 2540.0
        var strip: Bitmap? = null
        val count = (1..pdf.pageCount).count(target::wants)
        if (count > 0) { out.writeInt(MARK_COUNT); out.writeInt(count) }
        for (n in 0 until pdf.pageCount) {
            if (!target.wants(n + 1)) continue
            val page = try { pdf.openPage(n) } catch (e: Exception) { throw DocumentException("Page ${n + 1} of this PDF is damaged") }
            val turned = (page.width > page.height) != (paperWidth > paperHeight)
            val w = (if (turned) page.height else page.width).toDouble(); val h = (if (turned) page.width else page.height).toDouble()
            // Large pages are made to fit; smaller ones keep their real size.
            val fit = min(1.0, min(paperWidth / w, paperHeight / h)).let { if (it > 0.99) 1.0 else it }
            val scale = (fit * media.dpi / 72).toFloat()
            val width = (w * scale).toInt().coerceIn(1, media.fullWidth * 2); val height = (h * scale).toInt().coerceIn(1, media.fullHeight * 2)
            out.writeInt(MARK_PAGE); out.writeInt(width); out.writeInt(height)
            val rows = rowsInStrip(width, height)
            if (strip == null || strip.width != width || strip.height != rows) { strip?.recycle(); strip = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888) }
            val sender = Rows(strip!!, target.colour, out)
            var top = 0
            while (top < height) {
                strip.eraseColor(Color.WHITE)
                val m = Matrix()
                if (turned) { m.postRotate(90f); m.postTranslate(page.height.toFloat(), 0f) }
                m.postScale(scale, scale); m.postTranslate(0f, -top.toFloat())
                page.render(strip, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                sender.send(min(rows, height - top))
                top += rows
            }
            page.close()
        }
    }

    private fun photo(document: ParcelFileDescriptor, target: RenderTarget, out: DataOutputStream) {
        val fd = document.fileDescriptor
        fun rewind() = Os.lseek(fd, 0, OsConstants.SEEK_SET)
        rewind()
        val turn = Exif.orientation(FileInputStream(fd))
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        rewind(); BitmapFactory.decodeFileDescriptor(fd, null, o)
        val sw = o.outWidth; val sh = o.outHeight
        if (sw <= 0 || sh <= 0) throw DocumentException("This picture is damaged, or of a kind this phone cannot read")
        val media = target.media
        // Only as many pixels as the paper can show, and as the memory can hold.
        val room = min(160L, max(24L, memory.memoryClass / 2L)) * 1024 * 1024 / 4
        val long = max(media.width, media.height); val short = min(media.width, media.height)
        var sample = 1
        while (max(sw, sh) / (sample * 2) >= long && min(sw, sh) / (sample * 2) >= short || (sw.toLong() / sample) * (sh / sample) > room) sample *= 2
        o.inJustDecodeBounds = false; o.inSampleSize = sample; o.inPreferredConfig = Bitmap.Config.ARGB_8888
        rewind()
        val picture = BitmapFactory.decodeFileDescriptor(fd, null, o) ?: throw DocumentException("This picture is damaged, or of a kind this phone cannot read")

        val m = Matrix()
        val w = picture.width.toFloat(); val h = picture.height.toFloat()
        when (turn) {
            2 -> { m.postScale(-1f, 1f); m.postTranslate(w, 0f) }
            3 -> { m.postRotate(180f); m.postTranslate(w, h) }
            4 -> { m.postScale(1f, -1f); m.postTranslate(0f, h) }
            5 -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            6 -> { m.postRotate(90f); m.postTranslate(h, 0f) }
            7 -> { m.postRotate(-90f); m.postScale(-1f, 1f); m.postTranslate(h, w) }
            8 -> { m.postRotate(-90f); m.postTranslate(0f, w) }
        }
        var pw = if (turn >= 5) h else w; var ph = if (turn >= 5) w else h
        if (pw > ph != media.width > media.height) { m.postRotate(90f); m.postTranslate(ph, 0f); val t = pw; pw = ph; ph = t }
        val sx = media.width / pw; val sy = media.height / ph
        val s = if (target.fill) max(sx, sy) else min(sx, sy)
        m.postScale(s, s); m.postTranslate(media.x + (media.width - pw * s) / 2, media.y + (media.height - ph * s) / 2)

        val width = media.fullWidth; val height = media.fullHeight
        out.writeInt(MARK_COUNT); out.writeInt(1)
        out.writeInt(MARK_PAGE); out.writeInt(width); out.writeInt(height)
        val rows = rowsInStrip(width, height)
        val strip = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip); val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val sender = Rows(strip, target.colour, out)
        var top = 0
        while (top < height) {
            strip.eraseColor(Color.WHITE)
            canvas.save()
            canvas.translate(0f, -top.toFloat())
            canvas.clipRect(media.x, media.y, media.x + media.width, media.y + media.height)
            canvas.drawBitmap(picture, m, paint)
            canvas.restore()
            sender.send(min(rows, height - top))
            top += rows
        }
    }

    /** Sends a drawn strip as grey or RGB bytes. */
    private class Rows(private val strip: Bitmap, private val colour: Boolean, private val out: DataOutputStream) {
        private val width = strip.width
        private val some = 32
        private val pixels = IntArray(width * some)
        private val bytes = ByteArray(1 + width * if (colour) 3 else 1).also { it[0] = ROW_DOTS }

        fun send(rows: Int) {
            var y = 0
            while (y < rows) {
                val n = min(some, rows - y)
                strip.getPixels(pixels, 0, width, 0, y, width, n)
                for (r in 0 until n) row(r * width)
                y += n
            }
        }

        private fun row(start: Int) {
            val pixels = pixels; val bytes = bytes
            val end = start + width
            var i = start
            while (i < end && pixels[i] == Color.WHITE) i++
            if (i == end) return out.write(ROW_WHITE.toInt())
            var o = 1
            if (colour) for (at in start until end) { val p = pixels[at]; bytes[o] = (p shr 16).toByte(); bytes[o + 1] = (p shr 8).toByte(); bytes[o + 2] = p.toByte(); o += 3 }
            else for (at in start until end) { val p = pixels[at]; bytes[o++] = (((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) shr 8).toByte() }
            out.write(bytes, 0, o)
        }
    }
}
