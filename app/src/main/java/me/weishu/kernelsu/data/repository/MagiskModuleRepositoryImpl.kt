package me.weishu.kernelsu.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.backend.MagiskAlphaBackend
import me.weishu.kernelsu.data.model.Module
import me.weishu.kernelsu.data.model.ModuleUpdateInfo
import java.io.File

/**
 * Magisk Alpha implementation of ModuleRepository for the Miuix Module screen.
 * Replaces ksud/listModules with direct reads of /data/adb/modules and module.prop.
 */
class MagiskModuleRepositoryImpl : ModuleRepository {

    private fun prop(path: String): Map<String, String> {
        val file = File(path, "module.prop")
        if (!file.isFile) return emptyMap()
        val map = HashMap<String, String>()
        runCatching {
            file.forEachLine { line ->
                val i = line.indexOf('=')
                if (i > 0) map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
            }
        }
        return map
    }

    override suspend fun getModules(): Result<List<Module>> = withContext(Dispatchers.IO) {
        runCatching {
            MagiskAlphaBackend.modules().map { entry ->
                val dir = File(entry.path)
                val p = prop(entry.path)
                val webroot = File(dir, "webroot")
                val action = File(dir, "action.sh")
                Module(
                    id = entry.id,
                    name = entry.name.ifBlank { entry.id },
                    author = entry.author.ifBlank { "Unknown" },
                    version = entry.version.ifBlank { "Unknown" },
                    versionCode = entry.versionCode.toIntOrNull() ?: 0,
                    description = entry.description,
                    enabled = entry.enabled,
                    update = entry.update,
                    remove = entry.remove,
                    updateJson = p["updateJson"].orEmpty(),
                    hasWebUi = webroot.isDirectory && (webroot.list()?.isNotEmpty() == true),
                    hasActionScript = action.isFile,
                    metamodule = p["metamodule"] == "1",
                    actionIconPath = p["actionIcon"]?.takeIf { it.isNotBlank() },
                    webUiIconPath = p["webuiIcon"]?.takeIf { it.isNotBlank() },
                    preinit = "",
                )
            }
        }
    }

    /** Update metadata is network-only; delegate to the original repository logic. */
    override suspend fun checkUpdate(module: Module): Result<ModuleUpdateInfo> =
        ModuleRepositoryImpl().checkUpdate(module)
}
