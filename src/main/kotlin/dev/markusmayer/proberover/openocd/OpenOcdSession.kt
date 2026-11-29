package dev.markusmayer.proberover.openocd

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebugSessionListener
import dev.markusmayer.proberover.actions.InstallProbeRs
import dev.markusmayer.proberover.actions.ProbeRsNotifications
import dev.markusmayer.proberover.elf.ElfSymbol
import dev.markusmayer.proberover.peripherals.MemoryAccess
import dev.markusmayer.proberover.session.ProbeRsSessions
import dev.markusmayer.proberover.session.RttPanel
import dev.markusmayer.proberover.session.TargetSession
import dev.markusmayer.proberover.session.addRttTab
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * One OpenOCD process serving a Remote Debug (GDB) session: target memory for the tool windows over the TCL port, and
 * in the debug session an **OpenOCD** tab with its output and an RTT tab per channel.
 */
class OpenOcdSession(
    private val project: Project,
    /** The Remote Debug configuration this OpenOCD was started for. */
    val configurationName: String,
    override val programBinary: String,
    /** The firmware's `_SEGGER_RTT` control block, if it has one. */
    private val rttBlock: ElfSymbol?,
    /** The `defmt-print` executable, if it is installed. */
    private val defmtPrint: String?,
    private val process: ProcessHandler,
    private val tcl: OpenOcdTcl,
) : TargetSession, MemoryAccess by tcl {

    @Volatile private var ended = false
    @Volatile private var rtt: OpenOcdRtt? = null

    private val pendingOutput = StringBuilder()     // guarded by itself
    @Volatile private var console: ConsoleView? = null

    override val isConnected: Boolean get() = !ended && !process.isProcessTerminated

    /** OpenOCD's own output and RTT setup problems, shown in the **OpenOCD** tab once there is one. */
    fun output(text: String) {
        val console = console
        if (console != null) console.print(text, ConsoleViewContentType.SYSTEM_OUTPUT)
        else synchronized(pendingOutput) { if (pendingOutput.length < 100_000) pendingOutput.append(text) }
    }

    /** RTT for this session, reporting to [listener]; null when the firmware has no RTT control block. */
    internal fun rtt(listener: OpenOcdRtt.Listener, pollMs: Long = 500): OpenOcdRtt? =
        rttBlock?.let { OpenOcdRtt(tcl, it, programBinary, defmtPrint, listener, pollMs) }?.also { rtt = it }

    /**
     * GDB is attached: follow the debug session's pause and resume, and show OpenOCD's output and RTT. The IDE's
     * debug session may not be registered yet when its process starts, so this looks for it for a few seconds.
     */
    fun debugStarted(attempt: Int = 0): Unit = edt {
        if (ended) return@edt
        val xSession = XDebuggerManager.getInstance(project).debugSessions.lastOrNull { !it.isStopped && it.sessionName == configurationName }
        val ui = xSession?.ui
        if (xSession == null || ui == null) {
            if (attempt < 40) AppExecutorUtil.getAppScheduledExecutorService().schedule({ debugStarted(attempt + 1) }, 250, TimeUnit.MILLISECONDS)
            return@edt
        }
        val openOcdConsole = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        val content = ui.createContent("dev.markusmayer.proberover.openocd", openOcdConsole.component, "OpenOCD", AllIcons.Debugger.Console, null)
        content.isCloseable = false
        Disposer.register(content, openOcdConsole)
        ui.addContent(content)
        console = openOcdConsole
        output(synchronized(pendingOutput) { pendingOutput.toString().also { pendingOutput.setLength(0) } })

        val rtt = rtt(RttTabs(xSession))
        // After a flash the target sits halted at reset, and the firmware sets RTT up only once it runs: so RTT is
        // tried now, which is enough when attaching, and again each time the target resumes.
        fun startRtt() {
            if (rtt == null) return
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { rtt.start() }.onFailure { if (!ended) output("RTT stopped: ${it.message}\n") }
            }
        }
        val sessions = ProbeRsSessions.get(project)
        xSession.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = edt { sessions.publisher().targetHalted(this@OpenOcdSession) }
            override fun sessionResumed() {
                startRtt()
                edt { sessions.publisher().targetResumed(this@OpenOcdSession) }
            }
        })
        startRtt()
    }

    /** An RTT tab per channel in the debug session. */
    private inner class RttTabs(private val xSession: XDebugSession) : OpenOcdRtt.Listener {
        private val panels = HashMap<Int, RttPanel>() // EDT only

        override fun channel(channel: RttChannel, decoded: Boolean) {
            if (decoded && defmtPrint == null) offerDefmtPrint()
            edt {
                val write: ((String) -> CompletableFuture<Unit>)? =
                    if (decoded) null else { text -> CompletableFuture.supplyAsync { rtt?.write(channel.index, text) ?: Unit } }
                val panel = RttPanel(project, channel.index, write)
                if (xSession.addRttTab(panel, channel.name, select = false)) panels[channel.index] = panel else Disposer.dispose(panel)
            }
        }

        override fun line(channel: Int, line: String) = edt { panels[channel]?.printLine(line + "\n") }

        override fun message(text: String) = output(text)
    }

    private fun offerDefmtPrint() {
        ProbeRsNotifications.group().createNotification(
            "defmt-print is needed for defmt logs",
            "OpenOCD delivers defmt frames undecoded. Install <code>defmt-print</code> and debug again to read them.",
            NotificationType.WARNING,
        ).addAction(NotificationAction.createSimpleExpiring("Install defmt-print") { InstallProbeRs.run(project, "defmt-print") })
            .notify(project)
    }

    /** Waits for OpenOCD to exit after [end], so its ports are free for the next one. */
    fun waitForExit() {
        process.waitFor(3_000)
    }

    /** Ends OpenOCD and tells the tool windows. Safe to call more than once. */
    fun end() {
        if (ended) return
        ended = true
        rtt?.close()
        tcl.close()
        process.destroyProcess()
        edt { ProbeRsSessions.get(project).ended(this) }
    }

    private fun edt(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) block() }, ModalityState.any())
    }
}
