package dev.markusmayer.proberover.runconfig

import com.intellij.execution.ExecutionListener
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.markusmayer.proberover.openocd.OpenOcdLauncher
import dev.markusmayer.proberover.settings.ProbeRsProjectService
import org.rust.cargo.runconfig.command.CargoCommandConfiguration

/**
 * Remembers which Cargo configuration was last started with the Debug executor. The Rust plugin's driver provider
 * isn't told which configuration it is debugging, but the platform announces every launch before the debugger starts.
 */
@Service(Service.Level.PROJECT)
class ProbeRsLaunchTracker {
    private data class Launch(val configurationName: String, val atNanos: Long)

    @Volatile private var last: Launch? = null
    @Volatile private var attach: Launch? = null

    /** The debug launch of [configurationName] that follows should attach to the running firmware instead of flashing it. */
    fun requestAttach(configurationName: String) {
        attach = Launch(configurationName, System.nanoTime())
    }

    /**
     * Whether an attach was requested in the last minute for the launch of [configurationName]; null when the caller
     * can't tell which configuration it serves. Handed out once: any launch uses the request up, so one that was meant
     * for a launch that never came about can't turn a later Debug of another configuration into an attach.
     */
    fun consumeAttach(configurationName: String?): Boolean {
        val request = attach ?: return false
        attach = null
        return System.nanoTime() - request.atNanos < 60_000_000_000L &&
            (configurationName == null || configurationName == request.configurationName)
    }

    fun record(configurationName: String) {
        last = Launch(configurationName, System.nanoTime())
    }

    /** The configuration of the debug launch scheduled in the last minute, if any. Each launch is handed out once. */
    fun consume(): String? {
        val launch = last ?: return null
        last = null
        return launch.configurationName.takeIf { System.nanoTime() - launch.atNanos < 60_000_000_000L }
    }
}

class ProbeRsExecutionListener(private val project: Project) : ExecutionListener {
    override fun processStartScheduled(executorId: String, env: ExecutionEnvironment) {
        if (executorId != DefaultDebugExecutor.EXECUTOR_ID) return
        val configuration = env.runProfile as? CargoCommandConfiguration ?: return
        project.service<ProbeRsLaunchTracker>().record(configuration.name)
    }

    // An OpenOCD session lives as long as the debug process of its Remote Debug configuration.

    override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) =
        project.service<OpenOcdLauncher>().debugStarted(env.runProfile.name)

    override fun processNotStarted(executorId: String, env: ExecutionEnvironment) {
        // A launch that failed before its backend asked must not leave its attach request to the next Debug.
        project.service<ProbeRsLaunchTracker>().consumeAttach(env.runProfile.name)
        project.service<OpenOcdLauncher>().debugEnded(env.runProfile.name)
    }

    override fun processTerminated(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int) =
        project.service<OpenOcdLauncher>().debugEnded(env.runProfile.name)
}

/** The per-configuration overrides for the Cargo configuration named [name], if any were set in Settings. */
fun Project.embeddedRunSettings(name: String): EmbeddedRunSettings? =
    service<ProbeRsProjectService>().getState().perConfiguration[name]
