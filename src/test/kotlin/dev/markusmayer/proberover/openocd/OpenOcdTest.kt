package dev.markusmayer.proberover.openocd

import dev.markusmayer.proberover.elf.ElfSymbol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenOcdTest {

    @Test
    fun `arguments flash the ELF and halt after the user's adapter and target`() {
        assertEquals(
            listOf(
                "-f", "interface/cmsis-dap.cfg", "-f", "my target.cfg",
                "-c", "gdb_port 50001", "-c", "tcl_port 50002", "-c", "telnet_port disabled", "-c", "set proberover_session t0k3n",
                "-c", "program {/fw/my app} verify", "-c", "reset halt",
            ),
            OpenOcd.arguments("-f interface/cmsis-dap.cfg -f \"my target.cfg\"", "/fw/my app", "t0k3n", 50001, 50002, flash = true),
        )
    }

    @Test
    fun `an attach request only serves the launch it was made for`() {
        val tracker = dev.markusmayer.proberover.runconfig.ProbeRsLaunchTracker()
        tracker.requestAttach("OpenOCD: blinky")
        assertTrue(tracker.consumeAttach("OpenOCD: blinky"))
        assertTrue("handed out once", !tracker.consumeAttach("OpenOCD: blinky"))

        // The attach launch of another configuration never came about: this Debug must flash, and so must the next.
        tracker.requestAttach("blinky")
        assertTrue(!tracker.consumeAttach("OpenOCD: blinky"))
        assertTrue(!tracker.consumeAttach("blinky"))

        tracker.requestAttach("blinky")
        assertTrue("a backend that can't name its launch still attaches", tracker.consumeAttach(null))
    }

    @Test
    fun `attaching leaves the firmware alone`() {
        assertEquals(
            listOf("-f", "board.cfg", "-c", "gdb_port 1", "-c", "tcl_port 2", "-c", "telnet_port disabled", "-c", "set proberover_session t"),
            OpenOcd.arguments("-f board.cfg", "/fw/app", "t", 1, 2, flash = false),
        )
    }

    @Test
    fun `up channels are read from OpenOCD's channel list`() {
        val reply = "Channels: up=3, down=1\nUp-channels:\n0: Terminal 1024 0\n1: my log 512 2\n2:  0 0\nDown-channels:\n0: Terminal 16 0\n"
        assertEquals(listOf(RttChannel(0, "Terminal"), RttChannel(1, "my log")), OpenOcd.rttUpChannels(reply))
        assertEquals(emptyList<RttChannel>(), OpenOcd.rttUpChannels("rtt: Control block not available"))
        assertEquals(emptyList<RttChannel>(), OpenOcd.rttUpChannels("Channels: up=0, down=0\nUp-channels:\nDown-channels:\n"))
    }

    /** RTT events as they arrive, for the tests below. */
    private class Events : OpenOcdRtt.Listener {
        val queue = LinkedBlockingQueue<String>()
        override fun channel(channel: RttChannel, decoded: Boolean) { queue += "channel ${channel.index} ${channel.name} decoded=$decoded" }
        override fun line(channel: Int, line: String) { queue += "$channel: $line" }
        override fun message(text: String) { queue += "message: ${text.trim()}" }
        fun next(): String = queue.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("no RTT event")
        /** The next events, in any order: channels are read on separate threads. */
        fun next(count: Int): Set<String> = (1..count).map { next() }.toSet()
    }

    /** Runs the fake OpenOCD and connects to its TCL port, as the launcher does. */
    private fun withFakeOpenOcd(block: (OpenOcdTcl) -> Unit) {
        val port = ServerSocket(0).use { it.localPort }
        val process = ProcessBuilder(FakeTools.openOcd(), "-c", "tcl_port $port", "-c", "set proberover_session t").redirectErrorStream(true).start()
        try {
            val deadline = System.nanoTime() + 10_000_000_000L
            var socket: Socket? = null
            while (socket == null) {
                socket = try { Socket("127.0.0.1", port) } catch (e: IOException) {
                    if (System.nanoTime() > deadline) throw e
                    Thread.sleep(50)
                    null
                }
            }
            OpenOcdTcl(socket).use(block)
        } finally {
            process.destroy()
        }
    }

    private val controlBlock = ElfSymbol("_SEGGER_RTT", 0x20000000, 48)

    @Test
    fun `RTT channels are found once the firmware is up, streamed, and take input`() = withFakeOpenOcd { tcl ->
        val events = Events()
        OpenOcdRtt(tcl, controlBlock, "/fw/app", FakeTools.defmtPrint(), events, pollMs = 10).use { rtt ->
            assertTrue(rtt.start())
            assertTrue("starting again is harmless", rtt.start())
            assertEquals(
                setOf(
                    "channel 0 Terminal decoded=false", "0: hello from the target",
                    "channel 1 defmt decoded=true", "1: 0.000001 INFO  decoded 3 bytes with /fw/app",
                ),
                events.next(4),
            )
            rtt.write(0, "ping")
            assertEquals("0: echo: ping", events.next())
        }
    }

    @Test
    fun `a defmt channel without defmt-print says what is missing`() = withFakeOpenOcd { tcl ->
        val events = Events()
        OpenOcdRtt(tcl, controlBlock, "/fw/app", null, events, pollMs = 10).use { rtt ->
            rtt.start()
            val seen = events.next(4)
            assertTrue(seen.toString(), "1: This channel carries defmt frames, and defmt-print isn't installed to decode them." in seen)
        }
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
