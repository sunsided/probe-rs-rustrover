package dev.markusmayer.proberover.openocd

import com.intellij.util.execution.ParametersListUtil
import dev.markusmayer.proberover.peripherals.MemoryAccess
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** An RTT up channel, as OpenOCD lists it. */
data class RttChannel(val index: Int, val name: String)

/** What the plugin passes to OpenOCD and reads back from it. */
object OpenOcd {
    const val TOKEN_VARIABLE = "proberover_session"

    /**
     * OpenOCD's arguments: the user's adapter and target selection and this launch's ports, then, with [flash], flash
     * [elf] and leave the chip halted at its reset vector for GDB. Without it the running firmware is left alone.
     * A failed `program` ends OpenOCD, which is how a failed launch is noticed. [token] tells our OpenOCD from another
     * one that answers on the same port.
     */
    fun arguments(userArgs: String, elf: String, token: String, gdbPort: Int, tclPort: Int, flash: Boolean): List<String> =
        ParametersListUtil.parse(userArgs) + listOf(
            "-c", "gdb_port $gdbPort",
            "-c", "tcl_port $tclPort",
            "-c", "telnet_port disabled",
            "-c", "set $TOKEN_VARIABLE $token",
        ) + if (flash) listOf("-c", "program {$elf} verify", "-c", "reset halt") else emptyList()

    /**
     * The up channels in the output of `rtt channels`, which lists them as `<index>: <name> <size> <flags>` between
     * `Up-channels:` and `Down-channels:`. Channels without a buffer aren't in use and are left out.
     */
    fun rttUpChannels(reply: String): List<RttChannel> =
        reply.lineSequence().map(String::trim)
            .dropWhile { it != "Up-channels:" }.drop(1)
            .takeWhile { it != "Down-channels:" }
            .mapNotNull { RTT_CHANNEL.matchEntire(it) }
            .filter { it.groupValues[3].toLong() > 0 }
            .map { RttChannel(it.groupValues[1].toInt(), it.groupValues[2]) }
            .toList()

    private val RTT_CHANNEL = Regex("""(\d+): (.*) (\d+) (\d+)""")

    /** Bytes per access: whole words where the range allows it, since many peripheral registers only take those. */
    fun accessWidth(address: Long, count: Int): Int = if (address % 4 == 0L && count % 4 == 0) 4 else 1

    fun readCommand(address: Long, count: Int): String {
        val width = accessWidth(address, count)
        return "read_memory 0x${address.toString(16)} ${width * 8} ${count / width}"
    }

    /** The bytes of a `read_memory` reply (`0x… 0x…`), little-endian like every chip the plugin targets. */
    fun decodeRead(reply: String, width: Int, count: Int): ByteArray {
        val values = reply.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { runCatching { java.lang.Long.decode(it) }.getOrElse { throw IOException(reply.trim()) } }
        if (values.size * width != count) throw IOException(reply.trim().ifEmpty { "OpenOCD returned no data" })
        val bytes = ByteArray(count)
        values.forEachIndexed { i, value -> repeat(width) { b -> bytes[i * width + b] = (value shr (8 * b)).toByte() } }
        return bytes
    }

    fun writeCommand(address: Long, data: ByteArray): String {
        val width = accessWidth(address, data.size)
        val values = (0 until data.size / width).joinToString(" ") { i ->
            var value = 0L
            repeat(width) { b -> value = value or ((data[i * width + b].toLong() and 0xFF) shl (8 * b)) }
            "0x" + value.toString(16)
        }
        return "write_memory 0x${address.toString(16)} ${width * 8} {$values}"
    }
}

/**
 * OpenOCD's TCL RPC port: a command and its reply each end with `0x1a`. Reads and writes target memory with
 * `read_memory`/`write_memory` (OpenOCD 0.12 and later), which also works while GDB is attached and the target runs.
 */
class OpenOcdTcl(private val socket: Socket) : MemoryAccess, Closeable {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "OpenOCD TCL").apply { isDaemon = true } }
    private val input = BufferedInputStream(socket.getInputStream())

    init {
        socket.soTimeout = 500
    }

    /**
     * Runs one command and returns what it returned; an error comes back as its message. Gives up after [timeoutMs],
     * or sooner once [keepWaiting] says there is nothing to wait for.
     */
    @Synchronized
    fun command(command: String, timeoutMs: Long = 5_000, keepWaiting: () -> Boolean = { true }): String {
        socket.getOutputStream().apply {
            write(command.toByteArray())
            write(TERMINATOR)
            flush()
        }
        val reply = ByteArrayOutputStream()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val byte = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                if (System.nanoTime() < deadline && keepWaiting()) continue
                runCatching { socket.close() } // the reply may still arrive and would be taken for the next command's
                throw IOException("OpenOCD didn't answer \"$command\"")
            }
            if (byte < 0) throw IOException("OpenOCD closed the connection")
            if (byte == TERMINATOR) return reply.toString(Charsets.UTF_8)
            reply.write(byte)
        }
    }

    override fun read(address: Long, count: Int): CompletableFuture<ByteArray> = async {
        OpenOcd.decodeRead(command(OpenOcd.readCommand(address, count)), OpenOcd.accessWidth(address, count), count)
    }

    override fun write(address: Long, data: ByteArray): CompletableFuture<Unit> = async {
        val reply = command(OpenOcd.writeCommand(address, data)).trim()
        if (reply.isNotEmpty()) throw IOException(reply)
    }

    /** After [close] the callers, timers on the EDT among them, get a failed future rather than an exception. */
    private fun <T> async(block: () -> T): CompletableFuture<T> =
        try {
            CompletableFuture.supplyAsync(block, executor)
        } catch (e: RejectedExecutionException) {
            CompletableFuture.failedFuture(IOException("The OpenOCD session has ended", e))
        }

    override fun close() {
        runCatching { socket.close() }
        executor.shutdown()
    }

    private companion object {
        const val TERMINATOR = 0x1a
    }
}
