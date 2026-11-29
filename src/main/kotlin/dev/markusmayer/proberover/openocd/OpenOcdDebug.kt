package dev.markusmayer.proberover.openocd

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.execution.ParametersListUtil
import dev.markusmayer.proberover.actions.ProbeRsNotifications
import dev.markusmayer.proberover.elf.ElfSymbols
import dev.markusmayer.proberover.session.ProbeRsSessions
import dev.markusmayer.proberover.settings.ProbeRsConfigurable
import dev.markusmayer.proberover.settings.ProbeRsProjectService
import dev.markusmayer.proberover.wokwi.WokwiDebugConfiguration
import org.jdom.Element
import org.rust.cargo.runconfig.command.CargoCommandConfiguration
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** The before-launch step of an OpenOCD debug configuration: what to build, and where. */
class StartOpenOcdTask : BeforeRunTask<StartOpenOcdTask>(StartOpenOcdTaskProvider.ID), PersistentStateComponent<StartOpenOcdTask.State> {
    class State {
        /** `cargo` arguments that build the firmware, e.g. `build --release --bin app`. */
        var cargoArgs: String = ""
        var workingDirectory: String = ""
    }

    private var state = State()
    override fun getState() = state
    override fun loadState(s: State) { state = s }

    var cargoArgs: String
        get() = state.cargoArgs
        set(value) { state.cargoArgs = value }
    var workingDirectory: String
        get() = state.workingDirectory
        set(value) { state.workingDirectory = value }
}

/**
 * Builds the firmware, starts OpenOCD, flashes, and holds the launch until OpenOCD is ready for GDB. Offered on
 * RustRover's Remote Debug configurations only.
 */
class StartOpenOcdTaskProvider : BeforeRunTaskProvider<StartOpenOcdTask>() {
    override fun getId(): Key<StartOpenOcdTask> = ID
    override fun getName(): String = "Build, Flash and Start OpenOCD"

    override fun createTask(runConfiguration: RunConfiguration): StartOpenOcdTask? =
        if (runConfiguration.type.id == WokwiDebugConfiguration.REMOTE_DEBUG_TYPE_ID) StartOpenOcdTask() else null

    override fun executeTask(context: DataContext, configuration: RunConfiguration, environment: ExecutionEnvironment, task: StartOpenOcdTask): Boolean =
        configuration.project.service<OpenOcdLauncher>().start(configuration, task)

    companion object {
        val ID: Key<StartOpenOcdTask> = Key.create("dev.markusmayer.proberover.StartOpenOcd")
    }
}

/** Starts and ends the project's OpenOCD process around its Remote Debug session. One at a time. */
@Service(Service.Level.PROJECT)
class OpenOcdLauncher(private val project: Project) {
    @Volatile private var session: OpenOcdSession? = null

    /** Runs on a background thread, before GDB starts. False cancels the launch; the reason is shown as a notification. */
    fun start(configuration: RunConfiguration, task: StartOpenOcdTask): Boolean {
        session?.let {
            it.end()
            it.waitForExit()
        }
        return try {
            val service = project.service<ProbeRsProjectService>()
            val userArgs = service.getState().openOcdArgs?.takeIf { it.isNotBlank() }
                ?: throw ExecutionException("Set the OpenOCD arguments (adapter and target) in Settings | Build, Execution, Deployment | probe-rs.")
            val openOcd = service.openOcdExecutable() ?: throw ExecutionException("OpenOCD wasn't found on PATH. Install it, or set its path in the settings.")
            val elf = build(service, task)
            setSymbolFile(configuration, elf)
            session = launch(configuration.name, openOcd, userArgs, elf).also { started ->
                ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) ProbeRsSessions.get(project).started(started) }, ModalityState.any())
            }
            true
        } catch (e: Exception) {
            if (e !is ExecutionException && e !is IOException) throw e
            ProbeRsNotifications.group().createNotification("OpenOCD debugging couldn't start", e.message.orEmpty(), NotificationType.ERROR)
                .addAction(NotificationAction.createSimple("Open settings") { ShowSettingsUtil.getInstance().showSettingsDialog(project, ProbeRsConfigurable::class.java) })
                .notify(project)
            false
        }
    }

    // shortcut: the build's output is only shown when it fails; run it in the Build tool window if that's missed.
    private fun build(service: ProbeRsProjectService, task: StartOpenOcdTask): String {
        val cargo = service.findExecutable(null, "cargo") ?: throw ExecutionException("cargo wasn't found on PATH.")
        val command = GeneralCommandLine(listOf(cargo) + ParametersListUtil.parse(task.cargoArgs) + "--message-format=json-render-diagnostics")
            .withWorkDirectory(task.workingDirectory.ifBlank { project.basePath })
        val output = CapturingProcessHandler(command).runProcess(BUILD_TIMEOUT_MS)
        if (output.exitCode != 0 || output.isTimeout) throw ExecutionException("cargo ${task.cargoArgs} failed:" + tail(output.stderrLines))
        return OpenOcd.builtExecutable(output.stdout) ?: throw ExecutionException("cargo ${task.cargoArgs} built no executable.")
    }

    /** RustRover's Remote Debug configuration is internal API, so its symbol file is set through its XML form. */
    private fun setSymbolFile(configuration: RunConfiguration, elf: String) {
        val element = Element("configuration").also(configuration::writeExternal)
        element.setAttribute("symbolFile", elf)
        configuration.readExternal(element)
    }

    private fun launch(name: String, openOcd: String, userArgs: String, elf: String): OpenOcdSession {
        val lines = ArrayList<String>()
        var started: OpenOcdSession? = null
        val token = java.util.UUID.randomUUID().toString()
        val process = OSProcessHandler(GeneralCommandLine(listOf(openOcd) + OpenOcd.arguments(userArgs, elf, token)).withWorkDirectory(project.basePath))
        process.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                // Until the session exists the output is kept for it, and for the notification if the start fails.
                synchronized(lines) { started?.output(event.text) ?: lines.add(event.text) }
            }
            override fun processTerminated(event: ProcessEvent) {
                session?.takeIf { it.configurationName == name }?.end()
            }
        })
        process.startNotify()
        fun failed(why: String = "OpenOCD didn't get ready for GDB:"): Nothing {
            process.destroyProcess()
            throw ExecutionException(why + tail(synchronized(lines) { lines.flatMap(String::lines) }))
        }
        try {
            // The TCL port answers once the startup commands are through: the chip is flashed and halted.
            val tcl = OpenOcdTcl(connect(process) ?: failed())
            val answered = tcl.command("set ${OpenOcd.TOKEN_VARIABLE}", START_TIMEOUT_MS) { !process.isProcessTerminated }
            if (answered.trim() != token) {
                tcl.close()
                failed("Another OpenOCD is using port ${OpenOcd.TCL_PORT}. Stop it and try again.")
            }
            val rttBlock = runCatching { ElfSymbols.read(File(elf)) }.getOrNull()?.firstOrNull { it.name == "_SEGGER_RTT" }
            return OpenOcdSession(project, name, elf, rttBlock, process, tcl).also { session ->
                synchronized(lines) {
                    lines.forEach(session::output)
                    started = session
                }
            }
        } catch (_: IOException) {
            failed()
        }
    }

    private fun connect(process: OSProcessHandler): Socket? {
        val deadline = System.nanoTime() + START_TIMEOUT_MS * 1_000_000
        while (!process.isProcessTerminated && System.nanoTime() < deadline) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", OpenOcd.TCL_PORT), 500)
                return socket
            } catch (_: IOException) {
                socket.close()
                Thread.sleep(200)
            }
        }
        return null
    }

    private fun tail(lines: List<String>): String =
        lines.filter { it.isNotBlank() }.takeLast(12).joinToString("") { "<br>" + StringUtil.escapeXmlEntities(it) }

    /** The debug process of the configuration [name] started: GDB is attached to our OpenOCD. */
    fun debugStarted(name: String) {
        session?.takeIf { it.configurationName == name }?.debugStarted()
    }

    /** The debug process of the configuration [name] ended, or never started. */
    fun debugEnded(name: String) {
        session?.takeIf { it.configurationName == name }?.end()
    }

    private companion object {
        const val BUILD_TIMEOUT_MS = 15 * 60_000
        const val START_TIMEOUT_MS = 5 * 60_000L
    }
}

/**
 * Creates an "OpenOCD: …" Remote Debug (GDB) configuration for the selected Cargo run configuration. Debugging it
 * builds and flashes the firmware through OpenOCD and attaches RustRover's GDB to OpenOCD's GDB server.
 */
class CreateOpenOcdDebugConfigurationAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val cargo = RunManager.getInstance(project).selectedConfiguration?.configuration as? CargoCommandConfiguration ?: return
        val task = StartOpenOcdTask().apply {
            isEnabled = true
            cargoArgs = ParametersListUtil.join(OpenOcd.cargoBuildArgs(cargo.parametersHolder?.commandParameters?.getParameters().orEmpty()))
            workingDirectory = cargo.workingDirectory.orEmpty()
        }
        val created = WokwiDebugConfiguration.createOrUpdate(project, "OpenOCD: ${cargo.name}", OpenOcd.GDB_PORT, "")
        val group = ProbeRsNotifications.group()
        if (created == null) {
            group.createNotification("RustRover's Remote Debug isn't available", "This IDE has no Remote Debug configuration for Rust.", NotificationType.WARNING).notify(project)
            return
        }
        RunManagerEx.getInstanceEx(project).setBeforeRunTasks(created.configuration, listOf(task))
        val needsArgs = project.service<ProbeRsProjectService>().getState().openOcdArgs.isNullOrBlank()
        group.createNotification(
            "OpenOCD debug configuration ready",
            "Debug \"${created.name}\": it runs <code>cargo ${task.cargoArgs}</code>, flashes through OpenOCD and attaches GDB." +
                if (needsArgs) "<br>First set the OpenOCD arguments for your adapter and chip in the settings." else "",
            if (needsArgs) NotificationType.WARNING else NotificationType.INFORMATION,
        ).addAction(NotificationAction.createSimple("Open settings") { ShowSettingsUtil.getInstance().showSettingsDialog(project, ProbeRsConfigurable::class.java) })
            .notify(project)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val detected = project?.let { runCatching { it.service<ProbeRsProjectService>().detect() }.getOrNull() }
        e.presentation.isEnabledAndVisible = detected != null && (detected.isEmbeddedTarget || detected.probeRs != null)
        e.presentation.isEnabled = e.presentation.isVisible &&
            RunManager.getInstance(project!!).selectedConfiguration?.configuration is CargoCommandConfiguration
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
