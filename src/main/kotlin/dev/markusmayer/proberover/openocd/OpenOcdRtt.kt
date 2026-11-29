package dev.markusmayer.proberover.openocd

import dev.markusmayer.proberover.elf.ElfSymbol
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * RTT through OpenOCD, without any UI: finds the firmware's channels, has OpenOCD serve each on a TCP port, and
 * reports their output line by line. A channel named `defmt` (what `defmt-rtt` calls its channel) carries encoded
 * frames, which `defmt-print` turns into the log lines probe-rs would have printed.
 */
class OpenOcdRtt(
    private val tcl: OpenOcdTcl,
    /** The firmware's `_SEGGER_RTT` control block. */
    private val block: ElfSymbol,
    private val elf: String,
    /** The `defmt-print` executable, if it is installed. */
    private val defmtPrint: String?,
    private val listener: Listener,
    private val pollMs: Long = 500,
) : Closeable {

    /** Called on background threads. */
    interface Listener {
        /** A channel was found; its lines follow. [decoded] channels take no input. */
        fun channel(channel: RttChannel, decoded: Boolean)
        fun line(channel: Int, line: String)
        /** Something about RTT itself: an OpenOCD error, `defmt-print`'s complaints. */
        fun message(text: String)
    }

    @Volatile private var closed = false
    private val starting = AtomicBoolean()
    private var configured = false  // only touched while [starting]
    @Volatile private var started = false
    private var reported = ""       // only touched while [starting]
    private val sockets = ConcurrentHashMap<Int, Socket>()
    private val decoders = ConcurrentHashMap<Int, Process>()

    /**
     * Looks for the firmware's channels for a few seconds and starts reading them. True once RTT runs; false when the
     * firmware hasn't set up its control block yet, which it only does while running: call again when the target
     * resumes. Also false while another call is still looking: every step resumes the target, and the calls shouldn't
     * queue up.
     */
    fun start(): Boolean {
        if (started) return true
        if (!starting.compareAndSet(false, true)) return false
        try {
            if (!configured) {
                command("rtt setup 0x${block.address.toString(16)} ${block.size} \"SEGGER RTT\"")
                configured = true
            }
            val channels = waitForChannels()
            if (channels.isEmpty()) return false
            started = true
            // One channel failing shouldn't cost the others, and trying it again would only fail again.
            for (channel in channels) {
                try {
                    open(channel)
                } catch (e: IOException) {
                    sockets.remove(channel.index)?.let { runCatching { it.close() } }
                    listener.message("RTT channel ${channel.index} (${channel.name}): ${e.message}\n")
                }
            }
            if (closed) close() // closed meanwhile: it didn't see the sockets opened since
            return true
        } finally {
            starting.set(false)
        }
    }

    private fun open(channel: RttChannel) {
        val port = ServerSocket(0).use { it.localPort }
        command("rtt server start $port ${channel.index}")
        val socket = Socket("127.0.0.1", port).also { sockets[channel.index] = it }
        val decoded = channel.name == DEFMT_CHANNEL
        listener.channel(channel, decoded)
        if (!decoded) lines(socket.getInputStream(), "RTT ${channel.index}") { listener.line(channel.index, it) }
        else decode(channel.index, socket)
    }

    /** Sends a line to the down channel with the same number as the up channel [channel]. */
    fun write(channel: Int, text: String) {
        val out = sockets[channel]?.getOutputStream() ?: throw IOException("RTT channel $channel isn't connected")
        out.write((text + "\n").toByteArray())
        out.flush()
    }

    /** The firmware fills in the control block after it starts, so `rtt start` is repeated until channels show up. */
    private fun waitForChannels(): List<RttChannel> {
        var reply = ""
        repeat(ATTEMPTS) {
            if (closed) return emptyList()
            reply = tcl.command("rtt start").trim()
            val channels = OpenOcd.rttUpChannels(tcl.command("capture \"rtt channels\""))
            if (channels.isNotEmpty()) return channels
            Thread.sleep(pollMs)
        }
        // `rtt start` fails on every try until the firmware runs, so what it said is shown once, not per try.
        if (reply.isNotEmpty() && reply != reported) {
            reported = reply
            listener.message("rtt start: $reply\n")
        }
        return emptyList()
    }

    private fun decode(channel: Int, socket: Socket) {
        if (defmtPrint == null) {
            listener.line(channel, "This channel carries defmt frames, and defmt-print isn't installed to decode them.")
            return
        }
        val decoder = ProcessBuilder(defmtPrint, "-e", elf).start().also { decoders[channel] = it }
        thread(isDaemon = true, name = "RTT $channel to defmt-print") {
            runCatching { decoder.outputStream.use { socket.getInputStream().copyToFlushing(it) } }
        }
        lines(decoder.inputStream, "defmt-print $channel") { listener.line(channel, it) }
        lines(decoder.errorStream, "defmt-print $channel errors") { listener.message("defmt-print: $it\n") }
    }

    /** Frames arrive a few bytes at a time and the decoder should see each as it comes. */
    private fun InputStream.copyToFlushing(out: java.io.OutputStream) {
        val buffer = ByteArray(4096)
        while (true) {
            val n = read(buffer)
            if (n < 0) return
            out.write(buffer, 0, n)
            out.flush()
        }
    }

    private fun lines(input: InputStream, name: String, each: (String) -> Unit) {
        thread(isDaemon = true, name = name) { runCatching { input.bufferedReader().forEachLine(each) } }
    }

    /** Runs an OpenOCD command that answers nothing when it works. */
    private fun command(command: String) {
        tcl.command(command).trim().takeIf { it.isNotEmpty() }?.let { listener.message("$command: $it\n") }
    }

    override fun close() {
        closed = true
        sockets.values.forEach { runCatching { it.close() } }
        decoders.values.forEach(Process::destroy)
    }

    companion object {
        const val DEFMT_CHANNEL = "defmt"
        private const val ATTEMPTS = 10
    }
}
