package dev.markusmayer.proberover.openocd

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutionException
import kotlin.concurrent.thread

class OpenOcdTest {

    @Test
    fun `arguments flash the ELF and halt after the user's adapter and target`() {
        assertEquals(
            listOf(
                "-f", "interface/cmsis-dap.cfg", "-f", "my target.cfg",
                "-c", "gdb_port 3333", "-c", "tcl_port 6666", "-c", "set proberover_session t0k3n",
                "-c", "program {/fw/my app} verify", "-c", "reset halt",
            ),
            OpenOcd.arguments("-f interface/cmsis-dap.cfg -f \"my target.cfg\"", "/fw/my app", "t0k3n"),
        )
    }

    @Test
    fun `the built executable is the last artifact that has one`() {
        val json = """
            {"reason":"compiler-artifact","target":{"name":"dep"},"executable":null}
            {"reason":"compiler-artifact","target":{"name":"app"},"executable":"/fw/target/thumbv6m-none-eabi/debug/app"}
            {"reason":"build-finished","success":true}
        """.trimIndent()
        assertEquals("/fw/target/thumbv6m-none-eabi/debug/app", OpenOcd.builtExecutable(json))
        assertNull(OpenOcd.builtExecutable("""{"reason":"build-finished","success":true}"""))
    }

    @Test
    fun `aligned ranges are accessed as words, others as bytes`() {
        assertEquals("read_memory 0x41004400 32 2", OpenOcd.readCommand(0x41004400, 8))
        assertEquals("read_memory 0x20000001 8 3", OpenOcd.readCommand(0x20000001, 3))
        assertArrayEquals(byteArrayOf(0x78, 0x56, 0x34, 0x12, 0x01, 0, 0, 0), OpenOcd.decodeRead("0x12345678 0x1\n", 4, 8))
        assertEquals("write_memory 0x41004400 32 {0x12345678}", OpenOcd.writeCommand(0x41004400, byteArrayOf(0x78, 0x56, 0x34, 0x12)))
        assertEquals("write_memory 0x20000001 8 {0xff 0x2}", OpenOcd.writeCommand(0x20000001, byteArrayOf(-1, 2)))
        assertThrows(IOException::class.java) { OpenOcd.decodeRead("read_memory: failed to read memory", 4, 4) }
    }

    /** A TCL RPC server over a small word-addressed memory, enough of OpenOCD for the client. */
    private fun fakeOpenOcd(memory: MutableMap<Long, Long>): ServerSocket {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val command = StringBuilder()
                while (true) {
                    val byte = input.read()
                    if (byte < 0) return@use
                    if (byte != 0x1a) { command.append(byte.toChar()); continue }
                    val words = command.toString().replace("{", "").replace("}", "").split(" ")
                    command.setLength(0)
                    val address = words.getOrNull(1)?.let { runCatching { java.lang.Long.decode(it) }.getOrNull() } ?: 0L
                    val reply = when (words[0]) {
                        "read_memory" -> (0 until words[3].toInt()).joinToString(" ") { i -> "0x" + (memory[address + 4 * i] ?: 0L).toString(16) }
                        "write_memory" -> { words.drop(3).forEachIndexed { i, value -> memory[address + 4 * i] = java.lang.Long.decode(value) }; "" }
                        else -> "invalid command name \"${words[0]}\""
                    }
                    socket.getOutputStream().apply { write(reply.toByteArray()); write(0x1a); flush() }
                }
            }
        }
        return server
    }

    @Test
    fun `reads and writes memory over the TCL port`() {
        val memory = mutableMapOf(0x20000000L to 0xdeadbeefL)
        fakeOpenOcd(memory).use { server ->
            OpenOcdTcl(Socket("127.0.0.1", server.localPort)).use { tcl ->
                assertArrayEquals(byteArrayOf(0xef.toByte(), 0xbe.toByte(), 0xad.toByte(), 0xde.toByte()), tcl.read(0x20000000, 4).get())
                tcl.write(0x20000004, byteArrayOf(1, 0, 0, 0)).get()
                assertEquals(1L, memory[0x20000004L])
                assertEquals("invalid command name \"nosuch\"", tcl.command("nosuch"))
                // After the session ended, callers get a failed future, not an exception.
                tcl.close()
                assertThrows(ExecutionException::class.java) { tcl.read(0x20000000, 4).get() }
            }
        }
    }

    @Test
    fun `an OpenOCD error fails the read`() {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { socket ->
                do { val byte = socket.getInputStream().read() } while (byte >= 0 && byte != 0x1a)
                socket.getOutputStream().apply { write("invalid command name \"read_memory\"".toByteArray()); write(0x1a); flush() }
            }
        }
        server.use {
            OpenOcdTcl(Socket("127.0.0.1", server.localPort)).use { tcl ->
                val error = assertThrows(ExecutionException::class.java) { tcl.read(0x20000000, 4).get() }
                assertEquals("invalid command name \"read_memory\"", error.cause?.message)
            }
        }
    }
}
