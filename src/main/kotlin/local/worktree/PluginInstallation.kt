package local.worktree

import com.intellij.ide.plugins.InstalledPluginsTableModel
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.ide.plugins.PluginInstaller
import com.intellij.ide.plugins.loadDescriptorFromArtifact
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.ProjectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object PluginInstallation {
    suspend fun install(archive: String, directory: String, ideHome: String): Map<String, Any> {
        val staged = withContext(Dispatchers.IO) {
            require(Path.of(ideHome).toRealPath() == Path.of(PathManager.getHomePath()).toRealPath()) {
                "The MCP server belongs to a different IDE installation."
            }
            val source = Path.of(archive)
            require(source.isAbsolute && Files.isRegularFile(source) && source.toString().endsWith(".zip")) {
                "Supply an absolute path to a plugin ZIP."
            }
            // Keep the pending archive outside build/: another build must not delete it before restart.
            val copy = Files.createTempFile(Path.of(PathManager.getTempPath()), "worktree-update-", ".zip")
            try {
                Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING)
                val descriptor = loadDescriptorFromArtifact(copy, null)
                require(descriptor?.pluginId?.idString == "com.github.valtm.worktree.lifecycle") {
                    "The archive must contain Worktree Lifecycle MCP."
                }
                copy
            } catch (error: Exception) {
                Files.deleteIfExists(copy)
                throw error
            }
        }
        val projectPath = withContext(Dispatchers.IO) { Path.of(directory).toRealPath().toString() }
        return withContext(Dispatchers.EDT) {
            val project = ProjectManager.getInstance().openProjects.singleOrNull { it.basePath == projectPath }
            requireNotNull(project) { "The exact target project must be open in this IDE." }
            val model = InstalledPluginsTableModel(project)
            model.waitForSessionInitialization()
            var result: Map<String, Any> = mapOf("status" to "cancelled_or_rejected")
            PluginInstaller.installFromDisk(model, PluginEnabler.getInstance(), staged, project, null, { installed ->
                if (installed.pluginDescriptor.pluginId.idString == "com.github.valtm.worktree.lifecycle") {
                    check(installed.restartNeeded) { "Updating this running plugin must require a restart." }
                    result = mapOf(
                        "status" to "staged",
                        "version" to installed.pluginDescriptor.version,
                        "restartRequired" to true,
                        "archive" to staged.toString(),
                        "ideHome" to PathManager.getHomePath(),
                    )
                }
            }, { _, _ -> })
            result
        }
    }
}
