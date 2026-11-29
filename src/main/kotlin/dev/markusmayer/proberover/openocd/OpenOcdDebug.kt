package dev.markusmayer.proberover.openocd

import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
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
import dev.markusmayer.proberover.actions.ProbeRsNotifications
import dev.markusmayer.proberover.elf.ElfSymbols
import dev.markusmayer.proberover.runconfig.ProbeRsLaunchTracker
import dev.markusmayer.proberover.session.ProbeRsSessions
import dev.markusmayer.proberover.settings.ProbeRsConfigurable
import dev.markusmayer.proberover.settings.ProbeRsProjectService
import dev.markusmayer.proberover.wokwi.WokwiDebugConfiguration
import org.jdom.Element
import org.rust.cargo.runconfig.RsExecutableRunner
import org.rust.cargo.runconfig.buildtool.CargoBuildManager
import org.rust.cargo.runconfig.buildtool.CargoBuildTaskProvider
import org.rust.cargo.runconfig.command.CargoCommandConfiguration
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** The before-launch step of an OpenOCD debug configuration: which Cargo run configuration's firmware it debugs. */
class StartOpenOcdTask : BeforeRunTask<StartOpenOcdTask>(StartOpenOcdTaskProvider.ID), PersistentStateComponent<StartOpenOcdTask.State> {
    class State {
        /** The name of the Cargo run configuration whose binary is built, flashed and debugged. */
        var cargoConfiguration: String = ""
    }

    private var state = State()
    override fun getState() = state
    override fun loadState(s: State) { state = s }

    var cargoConfiguration: String
        get() = state.cargoConfiguration
        set(value) { state.cargoConfiguration = value }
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
        configuration.project.service<OpenOcdLauncher>().start(context, configuration, environment, task)

    companion object {
        val ID: Key<StartOpenOcdTask> = Key.create("dev.markusmayer.proberover.StartOpenOcd")

        /** The enabled OpenOCD step of [configuration], which makes it an OpenOCD debug configuration. */
        fun taskOf(configuration: RunConfiguration): StartOpenOcdTask? =
            RunManagerEx.getInstanceEx(configuration.project).getBeforeRunTasks(configuration, ID).firstOrNull { it.isEnabled }
    }
}

/** Starts and ends the project's OpenOCD process around its Remote Debug session. One at a time. */
@Service(Service.Level.PROJECT)
class OpenOcdLauncher(private val project: Project) {
    @Volatile private var session: OpenOcdSession? = null

    /** Runs on a background thread, before GDB starts. False cancels the launch; the reason is shown as a notification. */
    fun start(context: DataContext, configuration: RunConfiguration, environment: ExecutionEnvironment, task: StartOpenOcdTask): Boolean {
        // First of all: the request expires after a minute, and a build can take longer. An attach that turned into
        // a launch would flash and reset the firmware the user wanted to look at.
        val attach = project.service<ProbeRsLaunchTracker>().consumeAttach(configuration.name)
        session?.let {
            it.end()
            it.waitForExit()
        }
        return try {
            val service = project.service<ProbeRsProjectService>()
            val userArgs = service.getState().openOcdArgs?.takeIf { it.isNotBlank() }
                ?: throw ExecutionException("Set the OpenOCD arguments (adapter and target) in Settings | Build, Execution, Deployment | probe-rs.")
            val openOcd = service.openOcdExecutable() ?: throw ExecutionException("OpenOCD wasn't found on PATH. Install it, or set its path in the settings.")
            val elf = build(context, environment, task)
            val gdbPort = freePort()
            pointAt(configuration, elf, gdbPort)
            session = launch(configuration.name, openOcd, userArgs, elf, gdbPort, freePort(), flash = !attach).also { started ->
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

    /**
     * Builds the Cargo run configuration the task names with the Rust plugin's own Build step, the one a Cargo
     * configuration runs before launch: Build tool window, the configured toolchain and environment. Returns the ELF.
     */
    private fun build(context: DataContext, environment: ExecutionEnvironment, task: StartOpenOcdTask): String {
        val name = task.cargoConfiguration
        val cargo = RunManager.getInstance(project).allConfigurationsList.filterIsInstance<CargoCommandConfiguration>().firstOrNull { it.name == name }
            ?: throw ExecutionException("The Cargo configuration \"$name\" no longer exists. Run Create OpenOCD Debug Configuration again.")
        val provider = CargoBuildTaskProvider()
        val step = provider.createTask(cargo) ?: throw ExecutionException("\"$name\" can't be built.")
        // The step publishes what it built into the environment, where the Rust plugin's runners look for it too.
        with(RsExecutableRunner) { environment.prepareArtifacts() }
        if (!provider.executeTask(context, cargo, environment, step)) throw ExecutionException("Building \"$name\" failed or was cancelled. See the Build tool window.")
        return singleExecutable(name, with(RsExecutableRunner) { environment.artifacts }.orEmpty().mapNotNull { it.executable })
    }

    /** The one executable a build produced. Anything else would mean flashing a guess. */
    internal fun singleExecutable(name: String, executables: List<String>): String {
        val distinct = executables.distinct()
        return when (distinct.size) {
            1 -> distinct.single()
            0 -> throw ExecutionException("\"$name\" built no executable. OpenOCD debugging needs a <code>cargo run</code> configuration of a binary or example.")
            else -> throw ExecutionException(
                "\"$name\" built ${distinct.size} executables (${distinct.joinToString { File(it).name }}). " +
                    "Pick one in the Cargo configuration with <code>--bin</code> or <code>--example</code>.",
            )
        }
    }

    /** RustRover's Remote Debug configuration is internal API, so the ELF and this launch's GDB port are set through its XML form. */
    internal fun pointAt(configuration: RunConfiguration, elf: String, gdbPort: Int) {
        val element = Element("configuration").also(configuration::writeExternal)
        element.setAttribute("symbolFile", elf)
        element.setAttribute("remoteCommand", "localhost:$gdbPort")
        configuration.readExternal(element)
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** Starts OpenOCD and waits until it has flashed (with [flash]) and serves GDB. Throws [ExecutionException] with OpenOCD's last output otherwise. */
    internal fun launch(name: String, openOcd: String, userArgs: String, elf: String, gdbPort: Int, tclPort: Int, flash: Boolean): OpenOcdSession {
        val lines = ArrayList<String>()
        var started: OpenOcdSession? = null
        val token = java.util.UUID.randomUUID().toString()
        val arguments = OpenOcd.arguments(userArgs, elf, token, gdbPort, tclPort, flash)
        // Relative -f paths in the user's arguments are meant relative to the project.
        val process = OSProcessHandler(GeneralCommandLine(listOf(openOcd) + arguments).withWorkDirectory(project.basePath?.let(::File)?.takeIf(File::isDirectory)))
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
            val tcl = OpenOcdTcl(connect(process, tclPort) ?: failed())
            val answered = tcl.command("set ${OpenOcd.TOKEN_VARIABLE}", START_TIMEOUT_MS) { !process.isProcessTerminated }
            if (answered.trim() != token) {
                tcl.close()
                failed("Another program answered on OpenOCD's port $tclPort. Try again.")
            }
            val rttBlock = runCatching { ElfSymbols.read(File(elf)) }.getOrNull()?.firstOrNull { it.name == "_SEGGER_RTT" }
            val defmtPrint = project.service<ProbeRsProjectService>().findExecutable(null, "defmt-print")
            return OpenOcdSession(project, name, elf, rttBlock, defmtPrint, process, tcl).also { session ->
                synchronized(lines) {
                    lines.forEach(session::output)
                    started = session
                }
            }
        } catch (_: IOException) {
            failed()
        }
    }

    private fun connect(process: OSProcessHandler, tclPort: Int): Socket? {
        val deadline = System.nanoTime() + START_TIMEOUT_MS * 1_000_000
        while (!process.isProcessTerminated && System.nanoTime() < deadline) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", tclPort), 500)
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
        val group = ProbeRsNotifications.group()
        if (CargoBuildManager.getBuildConfiguration(cargo) == null) {
            group.createNotification("\"${cargo.name}\" isn't a cargo run configuration", "OpenOCD debugging needs a <code>cargo run</code> configuration of a binary or example.", NotificationType.WARNING).notify(project)
            return
        }
        // The port is a placeholder: every launch picks a free one.
        val created = WokwiDebugConfiguration.createOrUpdate(project, "OpenOCD: ${cargo.name}", 0, "")
        if (created == null) {
            group.createNotification("RustRover's Remote Debug isn't available", "This IDE has no Remote Debug configuration for Rust.", NotificationType.WARNING).notify(project)
            return
        }
        val task = StartOpenOcdTask().apply {
            isEnabled = true
            cargoConfiguration = cargo.name
        }
        RunManagerEx.getInstanceEx(project).setBeforeRunTasks(created.configuration, listOf(task))
        val needsArgs = project.service<ProbeRsProjectService>().getState().openOcdArgs.isNullOrBlank()
        group.createNotification(
            "OpenOCD debug configuration ready",
            "Debug \"${created.name}\": it builds \"${cargo.name}\", flashes through OpenOCD and attaches GDB. " +
                "Run | Attach to Running Target debugs without flashing." +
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
