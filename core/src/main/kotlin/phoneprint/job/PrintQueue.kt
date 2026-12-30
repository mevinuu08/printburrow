package phoneprint.job

import phoneprint.device.PortStatus
import phoneprint.device.PrinterGoneException
import phoneprint.device.PrinterLink
import phoneprint.driver.PrintSetup
import phoneprint.raster.DocumentException
import phoneprint.raster.FittedPage
import phoneprint.raster.Limits
import phoneprint.raster.Page
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** The numbers are the ones IPP uses. */
enum class JobState(val code: Int, val finished: Boolean) {
    WAITING(3, false), HELD(4, false), PRINTING(5, false), STOPPED(6, false), CANCELLED(7, true), FAILED(8, true), DONE(9, true)
}

data class JobOptions(
    val copies: Int = 1,
    val colour: Boolean = true,
    val duplex: Boolean = false,
    val duplexShortEdge: Boolean = false,
    val fill: Boolean = false,
    val pages: List<IntRange> = emptyList(),
)

class Job(val id: Int, val name: String, val user: String, val client: String, val options: JobOptions) {
    val created = System.currentTimeMillis()
    @Volatile var state = JobState.WAITING; internal set
    /** Why it failed, or what it is waiting for, in words for people. */
    @Volatile var message = ""; internal set
    @Volatile var pagesDone = 0; internal set
    @Volatile var started = 0L; internal set
    @Volatile var finished = 0L; internal set
    @Volatile var bytes = 0L; internal set
    @Volatile var format: Format? = null; internal set
    /** Create-Job was used and the document has not come yet. */
    @Volatile var incoming = false; internal set
    @Volatile internal var cancelledAt = 0L
    internal var file: File? = null
    /** For a document that comes page after page: how many pages have begun, and how many are all there. */
    @Volatile internal var pagesBegun = 0
    @Volatile internal var pagesHere = 0
    /** Why the rest of a document that is already being printed will not come. */
    internal var lost: String? = null
    /** The printer has nothing to do until the next page is here. */
    @Volatile internal var starved = false
    val cancelled get() = cancelledAt != 0L

    /** How it is going, for people. */
    val words: String get() = when (state) {
        JobState.WAITING -> if (incoming) "Arriving" else "Waiting"
        JobState.HELD -> message
        JobState.PRINTING -> if (cancelled) "Stopping" else if (starved) "Waiting for page ${pagesDone + 1} to arrive" else if (pagesDone > 0) "Printing, page ${pagesDone + 1}" else "Printing"
        JobState.STOPPED, JobState.FAILED -> message
        JobState.CANCELLED -> message.ifEmpty { "Cancelled" }
        JobState.DONE -> if (pagesDone == 1) "Printed, 1 page" else "Printed, $pagesDone pages"
    }
}

/** A printer that is plugged in, and how to print on it given a job's wishes. Null means it cannot be used. */
class Connected(val link: PrinterLink, val setup: (JobOptions) -> PrintSetup?)

class RefusedException(val busy: Boolean, message: String) : IOException(message)

/**
 * Keeps jobs and prints them one at a time. Documents are files in [spool] and are deleted as soon as the
 * job ends. The list of recent jobs is only in memory.
 */
class PrintQueue(
    private val spool: File,
    private val renderer: Renderer,
    private val maxBytes: () -> Long,
    private val onChange: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val lock = Object()
    private val jobs = ArrayList<Job>()
    private var nextId = 1
    private var printer: Connected? = null
    private var running = true
    /** When a printer has waited this long for the next page, its job is ended. Printers give up by themselves too, and less neatly. */
    @Volatile internal var patienceMs = 5_000L
    /** How long the others wait for the next page of a slow document. */
    @Volatile internal var othersWaitMs = 120_000L
    @Volatile var status: PortStatus? = null; private set
    @Volatile var paused = false
        set(value) { field = value; synchronized(lock) { lock.notifyAll() }; onChange() }

    init {
        // Anything left over is from a crash or a dead battery.
        spool.deleteRecursively()
        spool.mkdirs()
        Thread(::printLoop, "print").apply { isDaemon = true }.start()
        Thread(::watchLoop, "printer-status").apply { isDaemon = true }.start()
    }

    fun close() {
        synchronized(lock) {
            running = false
            jobs.filter { !it.state.finished }.forEach { it.cancelledAt = 1 }
            lock.notifyAll()
        }
        spool.listFiles()?.forEach { it.delete() }
    }

    fun list(): List<Job> = synchronized(lock) { jobs.toList() }
    fun find(id: Int): Job? = synchronized(lock) { jobs.firstOrNull { it.id == id } }
    val current: Job? get() = list().firstOrNull { it.state == JobState.PRINTING || it.state == JobState.STOPPED }

    fun connect(p: Connected?) {
        synchronized(lock) { printer = p; status = null; lock.notifyAll() }
        onChange()
    }

    /** Makes a job without a document yet. */
    fun create(name: String, user: String, client: String, options: JobOptions, held: Boolean): Job {
        val job = synchronized(lock) {
            expire()
            forgetOld()
            // Devices that nobody has allowed yet have a small space of their own, so they cannot keep the others out.
            val open = jobs.filter { !it.state.finished && (it.state == JobState.HELD) == held }
            if (held && (open.size >= MAX_HELD || open.count { it.client == client } >= MAX_HELD_PER_CLIENT)) throw RefusedException(true, "Too many documents are waiting for permission")
            if (open.size >= MAX_OPEN) throw RefusedException(true, "Too many documents are waiting")
            if (open.count { it.client == client } >= MAX_OPEN_PER_CLIENT) throw RefusedException(true, "Too many documents are waiting from this device")
            Job(nextId++, clean(name, "Document"), clean(user, "Someone"), client, options).also {
                it.incoming = true
                if (held) { it.state = JobState.HELD; it.message = "Waiting for your OK on the phone" }
                jobs += it
                lock.notifyAll()
            }
        }
        onChange()
        return job
    }

    /**
     * Stores the document. When this returns all of it is here. A document that comes page after page is printed
     * while it arrives, but a page only once it is complete, so that a lost connection never leaves half a page.
     */
    fun receive(job: Job, input: InputStream) = receive(job) { input }

    /** [open] may fail, for example on something that was said to be compressed and is not. Then the job fails too. */
    fun receive(job: Job, open: () -> InputStream) {
        val file = File(spool, UUID.randomUUID().toString())
        try {
            synchronized(lock) {
                if (!job.incoming || job.file != null) throw RefusedException(false, "This job already has its document")
                job.file = file
            }
            Arriving(open(), file, maxBytes(), { !job.state.finished }) { spaceFor(job) }.use { arriving ->
                val head = arriving.peek(1024)
                val format = Format.sniff(head, head.size)
                if (format?.pageByPage == true) {
                    job.format = format
                    // Damage is not reported here: the pages before it are good, and printing finds it again.
                    try { pageByPage(arriving, format)!!.follow({ job.pagesBegun++; pageCame() }, { job.pagesHere++; pageCame() }) } catch (e: DocumentException) { arriving.failure?.let { throw it } }
                }
                arriving.takeRest()
                job.bytes = arriving.total
                if (job.bytes == 0L) throw DocumentException("The document is empty")
                job.format = format ?: throw DocumentException("This kind of document is not supported")
            }
        } catch (e: IOException) {
            if (e !is RefusedException) lose(job, file, if (e is DocumentException || e is TooLargeException) e.message!! else "The connection was lost while the document was arriving")
            throw e
        } catch (e: RuntimeException) {
            lose(job, file, "The document could not be read")
            throw IOException(e)
        }
        synchronized(lock) {
            job.incoming = false
            if (job.state.finished) { file.delete(); job.file = null }
            lock.notifyAll()
        }
        onChange()
    }

    private fun pageCame() = synchronized(lock) { lock.notifyAll() }

    /** The rest of the document will not come. If it is being printed, the printing thread ends it, after the page it is at: the sender will probably send everything again. */
    private fun lose(job: Job, file: File, why: String) = synchronized(lock) {
        if (job.state == JobState.PRINTING || job.state == JobState.STOPPED) { job.lost = why; lock.notifyAll() } else { finish(job, JobState.FAILED, why); file.delete() }
    }

    /** Whether the next sheet of paper can be printed, when [done] pages have been. */
    private fun sheetIsHere(job: Job, done: Int, setup: PrintSetup): Boolean {
        if (!job.incoming) return true
        if (job.format?.pageByPage != true || job.lost != null) return false
        // Both sides, or the second could end up on a sheet of its own. The first side was not started without the second.
        val need = if (!setup.duplex) done + 1 else done + 2 - done % 2
        // Some printers want to know whether one, two or more pages follow.
        return job.pagesHere >= need && (!setup.language.countsPages || job.pagesBegun >= done + 3)
    }

    /**
     * Waits for the next sheet. False when the job was cancelled. [rest] is called when that takes long: the printer
     * should then be left as after a finished job.
     */
    private fun awaitSheet(job: Job, done: Int, setup: PrintSetup, out: OutputStream, rest: () -> Unit): Boolean {
        if (synchronized(lock) { sheetIsHere(job, done, setup) }) return true
        out.flush() // The page before this one must not wait too.
        val from = System.nanoTime()
        try {
            while (true) {
                synchronized(lock) {
                    while (true) {
                        if (job.cancelled) return false
                        if (sheetIsHere(job, done, setup)) return true
                        job.lost?.let { throw DocumentException(it) }
                        val waited = (System.nanoTime() - from) / 1_000_000
                        if (waited >= othersWaitMs && jobs.any { it.state == JobState.WAITING && !it.incoming }) throw DocumentException("The document arrived too slowly, and others were waiting")
                        if (!job.starved && waited >= patienceMs) { job.starved = true; break }
                        lock.wait(if (job.starved) 1000 else patienceMs - waited)
                    }
                }
                rest()
                onChange()
            }
        } finally { job.starved = false }
    }

    /** Whether this job, with what has arrived of it, still fits next to the other waiting documents. */
    private fun spaceFor(job: Job): Boolean {
        val open = synchronized(lock) { jobs.filter { it.file != null } }
        fun size(l: List<Job>) = l.sumOf { it.file?.length() ?: 0L }
        return size(open) < MAX_SPOOL && (job.state != JobState.HELD || size(open.filter { it.state == JobState.HELD }) < MAX_HELD_SPOOL)
    }

    /** Lets held jobs from this device print. */
    fun release(client: String) {
        synchronized(lock) {
            jobs.filter { it.client == client && it.state == JobState.HELD }.forEach { it.state = JobState.WAITING; it.message = "" }
            lock.notifyAll()
        }
        onChange()
    }

    /** False when it was already finished. */
    fun cancel(job: Job, by: String = "Cancelled"): Boolean {
        synchronized(lock) {
            if (job.state.finished) return false
            job.cancelledAt = System.nanoTime().let { if (it == 0L) 1 else it }
            // A job that is being printed is ended by the printing thread, which must first leave the printer in order.
            if (job.state != JobState.PRINTING && job.state != JobState.STOPPED) finish(job, JobState.CANCELLED, by) else job.message = "Stopping"
            lock.notifyAll()
        }
        onChange()
        return true
    }

    private fun finish(job: Job, state: JobState, message: String) {
        synchronized(lock) {
            if (job.state.finished) return
            job.state = state
            job.message = message
            job.finished = System.currentTimeMillis()
            job.incoming = false
            job.file?.delete()
            job.file = null
        }
        onChange()
    }

    private fun forgetOld() {
        val done = jobs.filter { it.state.finished }
        val old = System.currentTimeMillis() - KEEP_MS
        jobs.removeAll(done.filterIndexed { i, j -> i < done.size - KEEP || j.finished < old }.toSet())
    }

    private fun printLoop() {
        while (true) {
            var job: Job? = null
            var target: Connected? = null
            synchronized(lock) {
                while (running) {
                    target = printer
                    job = if (target == null || paused) null else next(target!!)
                    if (job != null) break
                    // Something may have to be dropped after a while. With nothing there, a phone that waits all day can rest.
                    lock.wait(if (jobs.any { !it.state.finished }) 5_000 else 600_000)
                    expire()
                }
                if (!running) return
                job!!.state = JobState.PRINTING
                job!!.started = System.currentTimeMillis()
            }
            onChange()
            val j = job!!
            try {
                print(j, target!!)
                finish(j, if (j.cancelled) JobState.CANCELLED else JobState.DONE, if (j.cancelled) "Cancelled" else "")
            } catch (e: PrinterGoneException) {
                // Not started again by itself: pages that are already out would print twice.
                finish(j, if (j.cancelled) JobState.CANCELLED else JobState.FAILED, "The printer was unplugged while printing. Please print it again.")
                synchronized(lock) { if (printer === target) printer = null }
                onChange()
            } catch (e: DocumentException) {
                val why = e.message ?: "The document could not be read"
                finish(j, JobState.FAILED, if (j.lost == null || j.pagesDone == 0) why else "$why. Only ${if (j.pagesDone == 1) "the first page was" else "the first ${j.pagesDone} pages were"} printed.")
            } catch (e: IOException) {
                log("job ${j.id}: $e")
                finish(j, JobState.FAILED, "The printer stopped answering")
            } catch (e: OutOfMemoryError) {
                finish(j, JobState.FAILED, "The page is too complex for this phone")
            } catch (e: RuntimeException) {
                log("job ${j.id}: $e")
                finish(j, JobState.FAILED, "The document could not be printed")
            }
        }
    }

    /** Documents that are here go first, then one that is still arriving but has its first sheet. */
    private fun next(printer: Connected): Job? {
        val waiting = jobs.filter { it.state == JobState.WAITING }
        return waiting.firstOrNull { !it.incoming } ?: waiting.firstOrNull { j -> j.pagesHere > 0 && printer.setup(j.options)?.let { sheetIsHere(j, 0, it) } == true }
    }

    /** Jobs that wait forever, for a document or for permission, are dropped. */
    private fun expire() {
        val now = System.currentTimeMillis()
        jobs.filter { !it.state.finished && it.file == null && it.incoming && now - it.created > 5 * 60_000 }.forEach { finish(it, JobState.FAILED, "The document did not arrive") }
        jobs.filter { it.state == JobState.HELD && now - it.created > 30 * 60_000 }.forEach { finish(it, JobState.CANCELLED, "Nobody allowed it in time") }
        jobs.filter { it.state == JobState.WAITING && !it.incoming && now - it.created > 12 * 3600_000L }.forEach { finish(it, JobState.CANCELLED, "The printer was not connected for too long") }
    }

    private fun print(job: Job, printer: Connected) {
        val setup = printer.setup(job.options) ?: throw DocumentException("This printer is not supported")
        val driver = setup.language.driver
        val media = driver.media(setup)
        val target = RenderTarget(media, setup.colour, job.options.fill, job.options.pages)
        val out = LinkStream(job, printer.link)
        var started = false
        var sheets = 0
        var clean = false
        try {
            repeat(job.options.copies) {
                if (job.cancelled) return
                openDocument(job.file ?: return, job.format!!, target, renderer).use { doc ->
                    var number = 0
                    while (!job.cancelled) {
                        if (!awaitSheet(job, number, setup, out) { if (started && !setup.language.countsPages) { driver.end(out, setup); out.flush(); started = false } }) break
                        val page = doc.next() ?: break
                        // Nothing is sent before the first page is known to be readable.
                        if (!started) { driver.begin(out, setup); started = true }
                        number++
                        if (++sheets > MAX_SHEETS) throw DocumentException("Stopped after $MAX_SHEETS pages")
                        if (number > Limits.MAX_PAGES) throw DocumentException("The document has more than ${Limits.MAX_PAGES} pages")
                        val fitted = FittedPage(page, media, setup.colour, job.options.fill && job.format != Format.PDF)
                        val guarded = Guarded(fitted, job)
                        driver.page(out, setup, media, guarded, number, maxOf(0, (doc.count ?: job.pagesBegun) - number))
                        guarded.broken?.let { throw it }
                        if (!job.cancelled) { job.pagesDone++; onChange() }
                    }
                    if (number == 0 && !job.cancelled) throw DocumentException("The document has no pages")
                    if (started) { driver.end(out, setup); out.flush() }
                    started = false
                }
            }
            clean = true
        } catch (e: DocumentException) {
            if (started) try { driver.end(out, setup); out.flush() } catch (_: IOException) { started = false; throw e }
            clean = true
            throw e
        } finally {
            // After an error something may still be on its way, and nobody else may use the cable until it is.
            out.close()
            // Anything that ended half way: the next job must not be taken for the rest of this one.
            if (out.incomplete || !clean && !job.cancelled) printer.link.reset()
        }
    }

    /**
     * After a cancel, or an error half way down a page, the rest of the page is white. The printer always gets
     * a complete page, so it cannot take the next job for the rest of a picture.
     */
    private class Guarded(private val page: Page, private val job: Job) : Page(page.width, page.height, page.dpiX, page.dpiY, page.channels) {
        var broken: DocumentException? = null; private set
        override fun read(row: ByteArray) {
            if (!job.cancelled && broken == null) try { page.read(row); white = page.white } catch (e: DocumentException) { broken = e }
            if (job.cancelled || broken != null) { row.fill(-1); white = true }
        }
    }

    /**
     * The way to the printer. The page is made a little ahead of it, so a slow phone and a slow cable do not wait for
     * each other. Not far, because after a cancel the printer still gets this much.
     */
    private class LinkStream private constructor(private val ahead: Ahead, private val state: State) : OutputStream() {
        constructor(job: Job, link: PrinterLink) : this(State(job, link))
        private constructor(state: State) : this(Ahead(2, "to-printer", state::send), state)

        private class State(private val job: Job, private val link: PrinterLink) {
            @Volatile var incomplete = false
            /** A cancelled job gets a few seconds to end the page properly. A printer without paper may never take it. */
            private val giveUp = { job.cancelled && System.nanoTime() - job.cancelledAt > GRACE_NS }
            fun send(b: ByteArray, n: Int) {
                if (incomplete) return
                link.write(b, n, giveUp)
                if (giveUp()) incomplete = true
            }
        }

        val incomplete get() = state.incomplete
        override fun write(b: Int) = ahead.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = ahead.write(b, off, len)
        override fun flush() = ahead.flush()
        override fun close() = ahead.close()
    }

    /** Asks the printer how it is, more often while printing. */
    private fun watchLoop() {
        while (running) {
            val from = System.nanoTime()
            synchronized(lock) { if (running) lock.wait(if (printer == null) 600_000L else if (current == null) 4_000L else 800L) }
            if (System.nanoTime() - from < 200_000_000L) Thread.sleep(200) // Not too often, whatever wakes it.
            val p = printer ?: continue
            val s = try { p.link.status() } catch (e: Exception) { null }
            var changed = s != status
            synchronized(lock) {
                if (printer !== p) return@synchronized
                status = s
                current?.let {
                    if (it.cancelled) return@let
                    val bad = s != null && !s.ok
                    val now = if (bad) JobState.STOPPED else JobState.PRINTING
                    // Also when the paper was gone before the job came: the status is the same then, but the job is not.
                    if (it.state != now) changed = true
                    it.state = now
                    it.message = if (bad) describe(s!!) else ""
                }
            }
            if (changed) onChange()
        }
    }

    companion object {
        const val MAX_OPEN = 30
        const val MAX_OPEN_PER_CLIENT = 10
        const val MAX_HELD = 8
        const val MAX_HELD_PER_CLIENT = 3
        /** Copies of a long document count too. */
        const val MAX_SHEETS = 1000
        /** All waiting documents together, and those that still need permission. */
        private const val MAX_SPOOL = 600L shl 20
        private const val MAX_HELD_SPOOL = 100L shl 20
        private const val KEEP = 20
        private const val KEEP_MS = 24 * 3600_000L
        private const val GRACE_NS = 4_000_000_000L

        fun describe(s: PortStatus) = when {
            s.paperOut -> "The printer is out of paper"
            s.error -> "The printer reports a problem. Check for a paper jam, an open cover or low toner."
            !s.online -> "The printer is offline. Press its online or resume button."
            else -> ""
        }

        private fun clean(s: String, instead: String) = s.filter { !it.isISOControl() }.trim().take(120).ifEmpty { instead }
    }
}
