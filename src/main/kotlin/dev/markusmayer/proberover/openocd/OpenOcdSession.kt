package dev.markusmayer.proberover.openocd

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebugSessionListener
import dev.markusmayer.proberover.elf.ElfSymbol
import dev.markusmayer.proberover.peripherals.MemoryAccess
import dev.markusmayer.proberover.session.ProbeRsSessions
import dev.markusmayer.proberover.session.RttPanel
import dev.markusmayer.proberover.session.TargetSession
import dev.markusmayer.proberover.session.addRttTab
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * One OpenOCD process serving a Remote Debug (GDB) session: target memory for the tool windows over the TCL port, and
 * RTT channel 0 as a tab in the debug session.
 */
class OpenOcdSession(
    private val project: Project,
    /** The Remote Debug configuration this OpenOCD was started for. */
    val configurationName: String,
    override val programBinary: String,
    /** The firmware's `_SEGGER_RTT` control block, if it has one. */
    private val rttBlock: ElfSymbol?,
    private val process: ProcessHandler,
    private val tcl: OpenOcdTcl,
) : TargetSession, MemoryAccess by tcl {

    @Volatile private var ended = false
    @Volatile private var rttSocket: Socket? = null
    @Volatile private var rttSeen = false

    private val pendingOutput = StringBuilder()     // guarded by itself
    @Volatile private var console: ConsoleView? = null

    override val isConnected: Boolean get() = !ended && !process.isProcessTerminated

    /** OpenOCD's own output and RTT setup problems, shown in the debug session's console once there is one. */
    fun output(text: String) {
        val console = console
        if (console != null) console.print(text, ConsoleViewContentType.SYSTEM_OUTPUT)
        else synchronized(pendingOutput) { if (pendingOutput.length < 100_000) pendingOutput.append(text) }
    }

    /**
     * GDB is attached: follow the debug session's pause and resume, and show OpenOCD's output and RTT. The IDE's
     * debug session may not be registered yet when its process starts, so this looks for it for a few seconds.
     */
    fun debugStarted(attempt: Int = 0): Unit = edt {
        if (ended) return@edt
        val xSession = XDebuggerManager.getInstance(project).debugSessions.lastOrNull { !it.isStopped && it.sessionName == configurationName }
        if (xSession?.ui == null) {
            if (attempt < 40) AppExecutorUtil.getAppScheduledExecutorService().schedule({ debugStarted(attempt + 1) }, 250, TimeUnit.MILLISECONDS)
            return@edt
        }
        console = xSession.consoleView
        output(synchronized(pendingOutput) { pendingOutput.toString().also { pendingOutput.setLength(0) } })
        val sessions = ProbeRsSessions.get(project)
        xSession.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = edt { sessions.publisher().targetHalted(this@OpenOcdSession) }
            override fun sessionResumed() = edt { sessions.publisher().targetResumed(this@OpenOcdSession) }
        })
        val rttBlock = rttBlock ?: return@edt
        val panel = RttPanel(project, 0) { text ->
            CompletableFuture.supplyAsync {
                val out = rttSocket?.getOutputStream() ?: throw IllegalStateException("RTT isn't connected yet")
                out.write((text + "\n").toByteArray())
                out.flush()
            }
        }
        if (!xSession.addRttTab(panel, null, select = false)) {
            Disposer.dispose(panel)
            return@edt
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { streamRtt(rttBlock, panel) }.onFailure { if (!ended) output("RTT stopped: ${it.message}\n") }
        }
    }

    /** Runs an OpenOCD command for RTT; whatever it answers is an error message. */
    private fun rtt(command: String) {
        tcl.command(command).trim().takeIf { it.isNotEmpty() }?.let { output("$command: $it\n") }
    }

    // shortcut: channel 0 only, as plain text; add `rtt channels` discovery for more, and defmt-print for defmt.
    private fun streamRtt(block: ElfSymbol, panel: RttPanel) {
        val port = ServerSocket(0).use { it.localPort }
        rtt("rtt setup 0x${block.address.toString(16)} ${block.size} \"SEGGER RTT\"")
        rtt("rtt server start $port 0")
        val socket = Socket("127.0.0.1", port).also { rttSocket = it }
        ApplicationManager.getApplication().executeOnPooledThread { runCatching { startRttOnceInitialised() } }
        socket.getInputStream().bufferedReader().forEachLine { line ->
            rttSeen = true
            edt { panel.printLine(line + "\n") }
        }
    }

    /** The firmware fills in the control block after it starts, so `rtt start` is repeated until it finds one. */
    private fun startRttOnceInitialised() {
        repeat(120) {
            if (ended || rttSeen) return
            tcl.command("rtt start")
            val up = Regex("up=(\\d+)").find(tcl.command("capture \"rtt channels\""))?.groupValues?.get(1)?.toIntOrNull()
            if (up != null && up > 0) return
            Thread.sleep(500)
        }
        output("RTT: OpenOCD found no control block within a minute.\n")
    }

    /** Waits for OpenOCD to exit after [end], so its ports are free for the next one. */
    fun waitForExit() {
        process.waitFor(3_000)
    }

    /** Ends OpenOCD and tells the tool windows. Safe to call more than once. */
    fun end() {
        if (ended) return
        ended = true
        runCatching { rttSocket?.close() }
        tcl.close()
        process.destroyProcess()
        edt { ProbeRsSessions.get(project).ended(this) }
    }

    private fun edt(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) block() }, ModalityState.any())
    }
}
