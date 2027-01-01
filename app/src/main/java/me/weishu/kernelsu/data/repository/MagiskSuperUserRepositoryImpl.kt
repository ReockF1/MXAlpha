package me.weishu.kernelsu.data.repository

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.backend.MagiskAlphaBackend
import me.weishu.kernelsu.data.model.AppInfo
import me.weishu.kernelsu.data.model.AppList
import me.weishu.kernelsu.data.model.InstalledPackage
import me.weishu.kernelsu.ksuApp

/**
 * Magisk Alpha implementation of the SuperUser repository.
 *
 * KernelSU's original implementation binds KsuService and reads the kernel allowlist through
 * IKsuInterface/Natives. This implementation keeps the same AppList/AppInfo contract consumed
 * by SuperUserMiuix and its ViewModels, but reads applications from PackageManager and maps
 * Alpha's `policies` table (1 = allow, 2 = deny) to Natives.Profile.allowSu.
 */
class MagiskSuperUserRepositoryImpl : SuperUserRepository {

    private fun policyMap(): Map<Int, Int> = MagiskAlphaBackend.suPolicies().toMap()

    private fun profileFor(pkg: String, uid: Int, policy: Int?): Natives.Profile? {
        if (policy != 1) return null
        return Natives.Profile(
            name = pkg,
            currentUid = uid,
            allowSu = true,
        )
    }

    override suspend fun getAppList(): Result<AppList> = withContext(Dispatchers.IO) {
        runCatching {
            val pm = ksuApp.packageManager
            val policies = policyMap()
            @Suppress("DEPRECATION")
            val packages: List<PackageInfo> = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            val webUIPackages = mutableListOf<InstalledPackage>()
            val suApps = mutableListOf<AppInfo>()

            for (pkg in packages) {
                val app = pkg.applicationInfo ?: continue
                val hasCode = (app.flags and ApplicationInfo.FLAG_HAS_CODE) != 0
                if (!hasCode && app.isResourceOverlay) continue
                val installed = InstalledPackage(pkg, app, pm)
                webUIPackages += installed
                if (!hasCode) continue
                val uid = app.uid
                suApps += AppInfo(
                    label = installed.label,
                    packageInfo = pkg,
                    profile = profileFor(pkg.packageName, uid, policies[uid]),
                )
            }
            AppList(webUIPackages, suApps.sortedBy { it.label.lowercase() }, listOf(0))
        }
    }

    override suspend fun refreshProfiles(currentApps: List<AppInfo>): Result<List<AppInfo>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val policies = policyMap()
                currentApps.map { app ->
                    app.copy(profile = profileFor(app.packageKeyOrName(), app.uid, policies[app.uid]))
                }
            }
        }

    private fun AppInfo.packageKeyOrName(): String = profileKey
}
