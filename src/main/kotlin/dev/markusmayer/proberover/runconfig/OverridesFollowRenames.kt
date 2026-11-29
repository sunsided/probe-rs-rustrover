package dev.markusmayer.proberover.runconfig

import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.markusmayer.proberover.openocd.StartOpenOcdTaskProvider
import dev.markusmayer.proberover.settings.ProbeRsProjectService
import org.rust.cargo.runconfig.command.CargoCommandConfiguration

/**
 * Keeps what refers to a Cargo run configuration by name attached to it when it's renamed: the per-configuration
 * probe-rs overrides (dropped when it's deleted) and the OpenOCD debug configurations that build it.
 */
class OverridesFollowRenames(private val project: Project) : RunManagerListener {

    override fun runConfigurationChanged(settings: RunnerAndConfigurationSettings, existingId: String?) {
        if (existingId == null || settings.configuration !is CargoCommandConfiguration) return
        val oldName = previousName(settings.uniqueID, settings.name, existingId) ?: return
        if (oldName == settings.name) return
        val overrides = project.service<ProbeRsProjectService>().getState().perConfiguration
        overrides.remove(oldName)?.let { overrides[settings.name] = it }
        RunManager.getInstance(project).allConfigurationsList
            .mapNotNull(StartOpenOcdTaskProvider::taskOf)
            .filter { it.cargoConfiguration == oldName }
            .forEach { it.cargoConfiguration = settings.name }
    }

    override fun runConfigurationRemoved(settings: RunnerAndConfigurationSettings) {
        if (settings.configuration !is CargoCommandConfiguration) return
        project.service<ProbeRsProjectService>().getState().perConfiguration.remove(settings.name)
    }

    companion object {
        /** A unique ID is a type-specific prefix followed by the name; the old ID has the same prefix. */
        fun previousName(newId: String, newName: String, oldId: String): String? {
            if (!newId.endsWith(newName)) return null
            val prefix = newId.removeSuffix(newName)
            return oldId.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
        }
    }
}
