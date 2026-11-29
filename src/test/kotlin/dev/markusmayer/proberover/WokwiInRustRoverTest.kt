package dev.markusmayer.proberover

import com.intellij.execution.RunManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.markusmayer.proberover.wokwi.WokwiConfig
import dev.markusmayer.proberover.wokwi.WokwiConfigReader
import dev.markusmayer.proberover.wokwi.WokwiDebugConfiguration
import org.jdom.Element

class WokwiInRustRoverTest : BasePlatformTestCase() {

    fun `test wokwi toml`() {
        val config = WokwiConfigReader.parse(
            """
            [wokwi]
            version = 1
            elf = "target/riscv32imc-unknown-none-elf/debug/blinky"
            firmware = "target/riscv32imc-unknown-none-elf/debug/blinky"
            gdbServerPort = 3334
            """.trimIndent(),
        )
        assertEquals(WokwiConfig("target/riscv32imc-unknown-none-elf/debug/blinky", "target/riscv32imc-unknown-none-elf/debug/blinky", 3334), config)
        assertNull(WokwiConfigReader.parse("[package]\nname = \"x\""))
    }

    fun `test creates a Remote Debug configuration attached to the Wokwi GDB server`() {
        assertNotNull("RustRover's Remote Debug type", WokwiDebugConfiguration.remoteDebugType())
        val settings = WokwiDebugConfiguration.createOrUpdate(project, WokwiConfig("/fw/blinky", null, 3334))!!
        try {
            val xml = Element("configuration").also(settings.configuration::writeExternal)
            assertEquals("GDB", xml.getAttributeValue("debuggerKind"))
            assertEquals("localhost:3334", xml.getAttributeValue("remoteCommand"))
            assertEquals("/fw/blinky", xml.getAttributeValue("symbolFile"))
            assertSame(settings, RunManager.getInstance(project).selectedConfiguration)
            // Running it again updates the same configuration.
            assertSame(settings, WokwiDebugConfiguration.createOrUpdate(project, WokwiConfig("/fw/blinky", null, null)))
            assertEquals("localhost:3333", Element("c").also(settings.configuration::writeExternal).getAttributeValue("remoteCommand"))
        } finally {
            RunManager.getInstance(project).removeConfiguration(settings)
        }
    }

    fun `test a Cargo run command becomes a build of the same binary`() {
        val holder = org.rust.cargo.runconfig.command.CargoParametersHolder("run --release --bin app -- --flag")
        assertEquals(
            listOf("build", "--release", "--bin", "app"),
            dev.markusmayer.proberover.openocd.OpenOcd.cargoBuildArgs(holder.commandParameters.getParameters()),
        )
    }

    fun `test an OpenOCD configuration carries its build and flash step`() {
        val settings = WokwiDebugConfiguration.createOrUpdate(project, "OpenOCD: blinky", 3333, "")!!
        try {
            val task = dev.markusmayer.proberover.openocd.StartOpenOcdTaskProvider().createTask(settings.configuration)!!.apply {
                isEnabled = true
                cargoArgs = "build --release"
                workingDirectory = "/fw"
            }
            val state = com.intellij.util.xmlb.XmlSerializer.serialize(task.state)
            val restored = dev.markusmayer.proberover.openocd.StartOpenOcdTask().apply {
                loadState(com.intellij.util.xmlb.XmlSerializer.deserialize(state, dev.markusmayer.proberover.openocd.StartOpenOcdTask.State::class.java))
            }
            assertEquals("build --release", restored.cargoArgs)
            assertEquals("/fw", restored.workingDirectory)
            com.intellij.execution.RunManagerEx.getInstanceEx(project).setBeforeRunTasks(settings.configuration, listOf(task))
            assertEquals(listOf(task), com.intellij.execution.RunManagerEx.getInstanceEx(project).getBeforeRunTasks(settings.configuration))
        } finally {
            RunManager.getInstance(project).removeConfiguration(settings)
        }
    }
}
