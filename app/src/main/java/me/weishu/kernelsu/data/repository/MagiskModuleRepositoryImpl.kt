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

    override suspend fun getModules(): Result<List<Module>> = withContext(Dispatchers.IO) {
        runCatching {
            MagiskAlphaBackend.modules().map { entry ->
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
                    updateJson = entry.updateJson,
                    hasWebUi = entry.hasWebUi,
                    hasActionScript = entry.hasActionScript,
                    metamodule = entry.metamodule,
                    actionIconPath = entry.actionIcon,
                    webUiIconPath = entry.webUiIcon,
                    preinit = "",
                )
            }
        }
    }

    /** Update metadata is network-only; delegate to the original repository logic. */
    override suspend fun checkUpdate(module: Module): Result<ModuleUpdateInfo> =
        ModuleRepositoryImpl().checkUpdate(module)
}
