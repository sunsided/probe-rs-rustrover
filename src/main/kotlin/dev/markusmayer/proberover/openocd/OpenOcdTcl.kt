package dev.markusmayer.proberover.openocd

import com.google.gson.JsonParser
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

/** What the plugin passes to OpenOCD and Cargo and reads back from them. */
object OpenOcd {
    const val GDB_PORT = 3333
    const val TCL_PORT = 6666
    const val TOKEN_VARIABLE = "proberover_session"

    /**
     * OpenOCD's arguments: the user's adapter and target selection, then flash [elf] and leave the chip halted at its
     * reset vector for GDB. A failed `program` ends OpenOCD, which is how a failed launch is noticed. [token] tells
     * our OpenOCD from another one that already holds the TCL port.
     */
    fun arguments(userArgs: String, elf: String, token: String): List<String> =
        ParametersListUtil.parse(userArgs) + listOf(
            "-c", "gdb_port $GDB_PORT",
            "-c", "tcl_port $TCL_PORT",
            "-c", "set $TOKEN_VARIABLE $token",
            "-c", "program {$elf} verify",
            "-c", "reset halt",
        )

    /**
     * `cargo build` arguments that build what a Cargo run configuration runs, from its Cargo [parameters]: those of
     * `run --release --bin app -- …` without the command and without the firmware's own arguments.
     */
    // shortcut: only the parameters are carried over, not the configuration's toolchain channel or environment;
    // build through the Rust plugin's build pipeline if those start to matter.
    fun cargoBuildArgs(parameters: List<String>): List<String> = listOf("build") + parameters

    /** The executable Cargo built, from `cargo build --message-format=json` output: the last artifact that has one. */
    fun builtExecutable(cargoJson: String): String? =
        cargoJson.lineSequence().filter { it.startsWith("{") }.mapNotNull { line ->
            val message = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@mapNotNull null
            if (message.get("reason")?.asString != "compiler-artifact") return@mapNotNull null
            message.get("executable")?.takeIf { it.isJsonPrimitive }?.asString
        }.lastOrNull()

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
