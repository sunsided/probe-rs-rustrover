package dev.markusmayer.proberover

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import dev.markusmayer.proberover.actions.AttachToRunningTargetAction
import dev.markusmayer.proberover.openocd.FakeTools
import dev.markusmayer.proberover.openocd.OpenOcdLauncher
import dev.markusmayer.proberover.openocd.OpenOcdSession
import dev.markusmayer.proberover.openocd.StartOpenOcdTask
import dev.markusmayer.proberover.openocd.StartOpenOcdTaskProvider
import dev.markusmayer.proberover.wokwi.WokwiDebugConfiguration
import org.jdom.Element
import org.rust.cargo.runconfig.command.CargoCommandConfigurationType
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** Headless RustRover tests for the OpenOCD backend, against a scripted fake `openocd`. */
class OpenOcdInRustRoverTest : BasePlatformTestCase() {

    private val launcher get() = project.getService(OpenOcdLauncher::class.java)
    private fun freePort() = ServerSocket(0).use { it.localPort }
    private fun <T> offEdt(block: () -> T): T = ApplicationManager.getApplication().executeOnPooledThread<T>(block).get(30, TimeUnit.SECONDS)

    /** Exceptions are carried out of the pooled thread as a result: the platform logs the ones thrown there as errors. */
    private fun tryLaunch(userArgs: String, flash: Boolean): Result<OpenOcdSession> =
        offEdt { runCatching { launcher.launch("OpenOCD: blinky", FakeTools.openOcd(), userArgs, "/fw/blinky", freePort(), freePort(), flash) } }

    private fun launch(flash: Boolean = true): OpenOcdSession = tryLaunch("-f board.cfg", flash).getOrThrow()

    /** The message of the [ExecutionException] a launch with [userArgs] fails with. */
    private fun launchError(userArgs: String): String {
        val result = tryLaunch(userArgs, flash = true)
        result.getOrNull()?.end()
        return (result.exceptionOrNull() as ExecutionException).message.orEmpty()
    }

    private fun openOcdConfiguration(cargoConfiguration: String): RunnerAndConfigurationSettings {
        val settings = WokwiDebugConfiguration.createOrUpdate(project, "OpenOCD: $cargoConfiguration", 0, "")!!
        val task = StartOpenOcdTaskProvider().createTask(settings.configuration)!!.apply {
            isEnabled = true
            this.cargoConfiguration = cargoConfiguration
        }
        RunManagerEx.getInstanceEx(project).setBeforeRunTasks(settings.configuration, listOf(task))
        return settings
    }

    override fun tearDown() {
        try {
            RunManager.getInstance(project).allSettings.toList().forEach(RunManager.getInstance(project)::removeConfiguration)
        } finally {
            super.tearDown()
        }
    }

    fun `test a launch flashes, an attach doesn't, and the session reads memory until it ends`() {
        val launched = launch()
        try {
            assertTrue(launched.isConnected)
            assertEquals(1, launched.read(0x10, 4).get(10, TimeUnit.SECONDS)[0].toInt())
            assertEquals(0xef.toByte(), launched.read(0x20000000, 4).get(10, TimeUnit.SECONDS)[0])
        } finally {
            launched.end()
        }
        launched.waitForExit()
        assertFalse(launched.isConnected)

        val attached = launch(flash = false)
        try {
            assertEquals(0, attached.read(0x10, 4).get(10, TimeUnit.SECONDS)[0].toInt())
        } finally {
            attached.end()
        }
    }

    fun `test a failed start reports OpenOCD's own words`() {
        val message = launchError("-f broken.cfg")
        assertTrue(message, "unable to find a matching CMSIS-DAP device" in message)
    }

    fun `test an answer from someone else's OpenOCD is refused`() {
        val message = launchError("-f stale.cfg")
        assertTrue(message, "Another program answered" in message)
    }

    fun `test each launch points the configuration at its ELF and GDB port`() {
        val settings = openOcdConfiguration("blinky")
        launcher.pointAt(settings.configuration, "/fw/target/debug/blinky", 50123)
        val xml = Element("configuration").also(settings.configuration::writeExternal)
        assertEquals("/fw/target/debug/blinky", xml.getAttributeValue("symbolFile"))
        assertEquals("localhost:50123", xml.getAttributeValue("remoteCommand"))
        assertEquals("GDB", xml.getAttributeValue("debuggerKind"))
    }

    fun `test a fresh configuration passes RustRover's check and survives being saved`() {
        val settings = openOcdConfiguration("blinky")
        // The ELF and the port are only filled in by the first launch; the IDE checks the configuration before that.
        settings.checkSettings(com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance())

        val manager = com.intellij.execution.impl.RunManagerImpl.getInstanceImpl(project)
        val saved = com.intellij.openapi.util.JDOMUtil.write(manager.state)
        assertTrue(saved, "cargoConfiguration" in saved && "blinky" in saved)
        manager.loadState(manager.state)
        val reloaded = RunManager.getInstance(project).allSettings.single { it.name == "OpenOCD: blinky" }
        assertEquals("blinky", StartOpenOcdTaskProvider.taskOf(reloaded.configuration)?.cargoConfiguration)
    }

    fun `test only a single built executable is flashed`() {
        assertEquals("/fw/app", launcher.singleExecutable("blinky", listOf("/fw/app", "/fw/app")))
        val several = runCatching { launcher.singleExecutable("blinky", listOf("/fw/app", "/fw/other")) }.exceptionOrNull()
        assertTrue(several?.message, "built 2 executables (app, other)" in several?.message.orEmpty())
        assertTrue(runCatching { launcher.singleExecutable("blinky", emptyList()) }.exceptionOrNull() is ExecutionException)
    }

    fun `test the step remembers its Cargo configuration and follows a rename`() {
        val type = ConfigurationTypeUtil.findConfigurationType(CargoCommandConfigurationType::class.java)
        val blinky = RunManager.getInstance(project).createConfiguration("blinky", type.factory).also(RunManager.getInstance(project)::addConfiguration)
        val openOcd = openOcdConfiguration("blinky")
        val task = StartOpenOcdTaskProvider.taskOf(openOcd.configuration)!!

        val restored = StartOpenOcdTask().apply { loadState(XmlSerializer.deserialize(XmlSerializer.serialize(task.state), StartOpenOcdTask.State::class.java)) }
        assertEquals("blinky", restored.cargoConfiguration)

        val oldId = blinky.uniqueID
        blinky.name = "led"
        project.messageBus.syncPublisher(com.intellij.execution.RunManagerListener.TOPIC).runConfigurationChanged(blinky, oldId)
        assertEquals("led", task.cargoConfiguration)
    }

    fun `test Attach to Running Target is offered on an OpenOCD configuration`() {
        val action = AttachToRunningTargetAction()
        fun enabled() = TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project)).also(action::update).presentation.isEnabled

        RunManager.getInstance(project).selectedConfiguration = WokwiDebugConfiguration.createOrUpdate(project, "Wokwi", 3333, "")
        assertFalse("a plain Remote Debug configuration", enabled())
        RunManager.getInstance(project).selectedConfiguration = openOcdConfiguration("blinky")
        assertTrue(enabled())
    }
}
