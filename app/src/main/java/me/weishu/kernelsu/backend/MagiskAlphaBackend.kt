package me.weishu.kernelsu.backend

import android.content.Context
import me.weishu.kernelsu.Natives
import java.io.File

/**
 * Backend adapter for the Miuix manager fork.
 *
 * The KernelSU Miuix UI and ViewModels stay untouched; this object is the single place that
 * talks to the Magisk Alpha userspace daemon instead of KernelSU supercall IOCTLs.
 * Alpha's magiskinit / magiskd / Zygisk binaries are never replaced or rebuilt here.
 */
object MagiskAlphaBackend {

    private const val MAGISK = "/debug_ramdisk/magisk"
    private const val SU = "/debug_ramdisk/su"
    private const val STOCK_DIR = "/data/adb/miuixmagisk"
    private const val STOCK_PATH = "$STOCK_DIR/stock_boot.img"
    @Volatile private var bootstrapDone = false

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun streamExec(command: String, log: (String) -> Unit): Int {
        return try {
            val process = ProcessBuilder(SU, "-c", command).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { log(it) } }
            process.waitFor()
        } catch (_: Throwable) {
            -1
        }
    }

    private val BOOTSTRAP_FILES = listOf(
        "magisk64", "magisk32", "magiskinit", "magiskboot",
        "magiskpolicy", "busybox", "init-ld",
        "boot_patch.sh", "util_functions.sh",
    )
    private val PATCH_SCRIPTS = listOf("boot_patch.sh", "util_functions.sh")

    /**
     * Unrooted in-app boot patching, equivalent to MagiskInstaller.patchBoot().
     * Alpha native binaries are packaged as jniLibs and executed from nativeLibraryDir; the
     * shell scripts are extracted to app files. No su / root is required for this step.
     */
    fun patchBoot(context: Context, input: File, output: File, log: (String) -> Unit = {}): Boolean {
        if (!input.isFile) return false
        val work = File(context.filesDir, "alpha_patch").apply { mkdirs() }
        try {
            for (name in PATCH_SCRIPTS) {
                context.assets.open("magisk/$name").use { ins ->
                    File(work, name).outputStream().use { outs -> ins.copyTo(outs) }
                }
            }
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val links = mapOf(
                "magisk" to "libmagisk.so",
                "magiskinit" to "libmagiskinit.so",
                "magiskboot" to "libmagiskboot.so",
                "magiskpolicy" to "libmagiskpolicy.so",
                "busybox" to "libbusybox.so",
                "init-ld" to "libinit-ld.so",
            )
            for ((name, lib) in links) {
                val link = File(work, name)
                link.delete()
                val target = File(nativeDir, lib)
                try {
                    java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
                } catch (_: Throwable) {
                    target.copyTo(link, overwrite = true)
                    link.setExecutable(true)
                }
            }
            input.copyTo(File(work, "boot.img"), overwrite = true)
            val newBoot = File(work, "new-boot.img").apply { delete() }
            val workStock = File(work, "stock_boot.img").apply { delete() }
            val pb = ProcessBuilder("/system/bin/sh", "boot_patch.sh", "boot.img")
                .directory(work)
                .redirectErrorStream(true)
            pb.environment().apply {
                put("BOOTMODE", "true")
                put("KEEPVERITY", "false")
                put("KEEPFORCEENCRYPT", "false")
                put("PATCHVBMETAFLAG", "false")
                put("RECOVERYMODE", "false")
                put("LEGACYSAR", "false")
            }
            val process = pb.start()
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { log(it) } }
            if (process.waitFor() != 0) return false
            if (!newBoot.isFile || newBoot.length() == 0L) return false
            // boot_patch.sh only writes stock_boot.img when the input was a stock image.
            // Never overwrite the stock backup with an already-patched image.
            val backup = File(context.filesDir, "stock_boot.img")
            if (workStock.isFile && workStock.length() > 0L && !backup.isFile) {
                workStock.copyTo(backup, overwrite = true)
                persistStockBackup(context)
            }
            newBoot.copyTo(output, overwrite = true)
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    /**
     * Magisk's "Direct Install": dump the active slot boot image, patch it (stock or already
     * patched is handled by boot_patch.sh) and write the result back to the same partition.
     * Works while root is live even if the partition was just restored to stock; never reboots.
     */
    fun directInstall(context: Context, log: (String) -> Unit): Boolean {
        val slot = run("getprop ro.boot.slot_suffix").firstOrNull()?.trim().orEmpty()
        val target = "/dev/block/by-name/boot$slot"
        if (exec("test -e $target").first != 0) {
            log("找不到 boot 分区: $target")
            return false
        }
        log("目标分区: $target")
        val input = File(context.cacheDir, "direct_input_boot.img")
        val output = File(context.cacheDir, "direct_new_boot.img")
        input.delete()
        output.delete()
        log("读取当前 boot 分区...")
        val dumpCode = streamExec(
            "dd if=$target of=${shellQuote(input.absolutePath)} bs=1048576 2>&1; sync",
            log
        )
        if (dumpCode != 0 || !input.isFile || input.length() == 0L) {
            log("读取当前 boot 分区失败（退出码 $dumpCode）")
            input.delete()
            return false
        }
        log("修补 boot 镜像...")
        val patched = patchBoot(context, input, output) { log(it) }
        input.delete()
        if (!patched || !output.isFile || output.length() == 0L) {
            log("修补 boot 镜像失败")
            output.delete()
            return false
        }
        log("写入 $target ...")
        val writeCode = streamExec(
            "dd if=${shellQuote(output.absolutePath)} of=$target bs=1048576 2>&1; sync",
            log
        )
        if (writeCode != 0) {
            log("写入 $target 失败（退出码 $writeCode）")
            output.delete()
            return false
        }
        val expected = run("sha256sum ${shellQuote(output.absolutePath)}")
            .firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
        val actual = run("head -c \$(wc -c < ${shellQuote(output.absolutePath)}) $target | sha256sum")
            .firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
        output.delete()
        if (expected.isNotEmpty() && actual.isNotEmpty() && expected != actual) {
            log("校验失败: 镜像 $expected，分区 $actual")
            return false
        }
        if (expected.isNotEmpty()) log("SHA256 校验通过: $expected")
        log("直接安装完成：已写入当前槽位 boot$slot，未自动重启，请手动重启生效。")
        return true
    }

    /**
     * Equivalent of the official Magisk app's first-start setup. The patched boot only brings up
     * magiskinit/magiskd in /debug_ramdisk; the manager must populate /data/adb/magisk so that
     * Magisk's module loader and its core su injection (e.g. /product/bin/su) become functional.
     */
    fun ensureInstalled(context: Context) {
        if (bootstrapDone) return
        val ready = exec(
            "test -x /data/adb/magisk/magisk64 && test -x /data/adb/magisk/magisk32 && " +
                "test -x /data/adb/magisk/magiskinit && test -x /data/adb/magisk/magiskboot && " +
                "test -x /data/adb/magisk/magiskpolicy && test -x /data/adb/magisk/busybox && " +
                "test -f /data/adb/magisk/util_functions.sh && test -f /data/adb/magisk/boot_patch.sh"
        ).first == 0
        if (ready) {
            persistStockBackup(context)
            bootstrapDone = true
            return
        }
        val tmp = File(context.cacheDir, "magisk_bootstrap").apply { mkdirs() }
        try {
            for (name in BOOTSTRAP_FILES) {
                context.assets.open("magisk/$name").use { input ->
                    File(tmp, name).outputStream().use { output -> input.copyTo(output) }
                }
            }
        } catch (_: Throwable) {
            return
        }
        val dir = tmp.absolutePath
        val result = exec(
            "mkdir -p /data/adb/magisk && cp $dir/* /data/adb/magisk/ && " +
                "chmod 755 /data/adb/magisk/* && chown -R 0:0 /data/adb/magisk && " +
                "restorecon -R /data/adb/magisk"
        )
        if (result.first == 0) bootstrapDone = true
        persistStockBackup(context)
    }

    /** Keep the stock boot backup in a root-owned location so restore does not depend on /sdcard. */
    private fun persistStockBackup(context: Context) {
        if (exec("test -s $STOCK_PATH").first == 0) return
        val sources = listOf(
            File(context.filesDir, "stock_boot.img").absolutePath,
            "/sdcard/Download/boot.img",
        )
        val source = sources.firstOrNull { exec("test -s ${shellQuote(it)}").first == 0 } ?: return
        exec("mkdir -p $STOCK_DIR && cp ${shellQuote(source)} $STOCK_PATH && chmod 600 $STOCK_PATH")
    }

    data class MagiskState(
        val daemonVersion: String = "",
        val suVersion: String = "",
        val isRooted: Boolean = false,
        val activeSlot: String = "",
    )

    data class ModuleEntry(
        val id: String,
        val name: String,
        val version: String,
        val versionCode: String,
        val author: String,
        val description: String,
        val enabled: Boolean,
        val remove: Boolean,
        val update: Boolean,
        val path: String,
        val hasWebUi: Boolean = false,
        val hasActionScript: Boolean = false,
        val metamodule: Boolean = false,
        val actionIcon: String? = null,
        val webUiIcon: String? = null,
        val updateJson: String = "",
    )

    private fun exec(vararg cmd: String): Pair<Int, List<String>> {
        return try {
            val process = ProcessBuilder(SU, "-c", cmd.joinToString(" ")).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().use { it.readLines() }
            val code = process.waitFor()
            code to out
        } catch (_: Throwable) {
            -1 to emptyList()
        }
    }

    private fun run(vararg cmd: String): List<String> = exec(*cmd).let { if (it.first == 0) it.second else emptyList() }

    fun state(): MagiskState {
        val daemon = run("$MAGISK -v").firstOrNull()?.trim().orEmpty()
        val rooted = daemon.isNotEmpty()
        val su = run("$SU -v").firstOrNull()?.trim().orEmpty()
        val slot = run("getprop ro.boot.slot_suffix").firstOrNull()?.trim().orEmpty()
        return MagiskState(daemon, su, rooted, slot)
    }

    /** `/data/adb/modules` is the same directory Alpha's magiskd uses for mounted modules. */
    fun modules(): List<ModuleEntry> {
        val ids = run("ls -1 /data/adb/modules").map { it.trim() }.filter { it.isNotEmpty() }
        return ids.mapNotNull { id ->
            val path = "/data/adb/modules/$id"
            val propLines = run("cat $path/module.prop")
            if (propLines.isEmpty()) return@mapNotNull null
            val map = HashMap<String, String>()
            propLines.forEach { line ->
                val i = line.indexOf('=')
                if (i > 0) map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
            }
            fun exists(name: String) = exec("test -e $path/$name").first == 0
            ModuleEntry(
                id = map["id"] ?: id,
                name = map["name"] ?: id,
                version = map["version"] ?: "",
                versionCode = map["versionCode"] ?: "",
                author = map["author"] ?: "",
                description = map["description"] ?: "",
                enabled = !exists("disable"),
                remove = exists("remove"),
                update = exists("update"),
                path = path,
                hasWebUi = run("ls -1 $path/webroot").isNotEmpty(),
                hasActionScript = exists("action.sh"),
                metamodule = map["metamodule"] == "1",
                actionIcon = map["actionIcon"]?.takeIf { it.isNotBlank() },
                webUiIcon = map["webuiIcon"]?.takeIf { it.isNotBlank() },
                updateJson = map["updateJson"].orEmpty(),
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** Alpha v31.1 uses an explicit superuser allow-list stored in magisk.db (policy table). */
    fun suPolicies(): List<Pair<Int, Int>> {
        // uid to policy (1 = allow, 2 = deny), read through Alpha's own sqlite gateway.
        return run("$MAGISK --sqlite \"SELECT uid,policy FROM policies\"").mapNotNull { line ->
            val parts = line.trim().split('|')
            val map = parts.mapNotNull { token ->
                val i = token.indexOf('=')
                if (i > 0) token.substring(0, i) to token.substring(i + 1) else null
            }.toMap()
            val uid = map["uid"]?.toIntOrNull() ?: parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val policy = map["policy"]?.toIntOrNull() ?: parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            uid to policy
        }
    }

    /** Explicitly grant (allow=true) or revoke a UID in Alpha's superuser allow-list. */
    fun setSuPolicy(uid: Int, allow: Boolean): Boolean {
        // Magisk SuPolicy: QUERY=0, DENY=1, ALLOW=2, RESTRICT=3
        val policy = if (allow) 2 else 1
        val sql = "INSERT OR REPLACE INTO policies(uid,policy,until,logging,notification) VALUES($uid,$policy,0,1,1)"
        return exec("$MAGISK --sqlite \"$sql\"").first == 0
    }

    private fun lastSqliteOk(sql: String): Boolean {
        return exec("$MAGISK --sqlite \"$sql\"").first == 0
    }

    fun setModuleEnabled(id: String, enabled: Boolean): Boolean {
        val path = "/data/adb/modules/$id"
        if (exec("test -d $path").first != 0) return false
        val cmd = if (enabled) "rm -f $path/disable" else "touch $path/disable"
        return exec(cmd).first == 0
    }

    fun markModuleRemove(id: String): Boolean {
        val path = "/data/adb/modules/$id"
        if (exec("test -d $path").first != 0) return false
        return exec("touch $path/remove").first == 0
    }

    fun cancelModuleRemove(id: String): Boolean {
        val path = "/data/adb/modules/$id"
        if (exec("test -d $path").first != 0) return false
        return exec("rm -f $path/remove").first == 0
    }

    /** Install a module zip with Alpha's own magisk installer, preserving its scripts/hooks. */
    fun installModule(zipPath: String): Boolean {
        if (!File(zipPath).isFile) return false
        return try {
            exec("$MAGISK --install-module \"$zipPath\"").first == 0
        } catch (_: Throwable) {
            false
        }
    }

    fun installModuleWithLog(zipPath: String, log: (String) -> Unit): Boolean {
        if (!File(zipPath).isFile) {
            log("模块文件不存在: $zipPath")
            return false
        }
        return streamExec("$MAGISK --install-module ${shellQuote(zipPath)}", log) == 0
    }

    private fun findStockBackup(context: Context): String? {
        val candidates = listOf(
            STOCK_PATH,
            File(context.filesDir, "stock_boot.img").absolutePath,
            "/sdcard/Download/boot.img",
        )
        return candidates.firstOrNull { exec("test -s ${shellQuote(it)}").first == 0 }
    }

    /**
     * Write the saved stock boot image back to the current slot. Does NOT reboot: the caller
     * (or the user manually) decides when to reboot, so OTA / slot switching can still happen.
     */
    fun restoreStockImage(context: Context, log: (String) -> Unit = {}): Boolean {
        val source = findStockBackup(context)
        if (source == null) {
            log("未找到原厂 boot 备份（/data/adb/miuixmagisk/stock_boot.img、应用目录、Download/boot.img）")
            return false
        }
        val slot = run("getprop ro.boot.slot_suffix").firstOrNull()?.trim().orEmpty()
        val target = "/dev/block/by-name/boot$slot"
        if (exec("test -e $target").first != 0) {
            log("找不到 boot 分区: $target")
            return false
        }
        log("备份来源: $source")
        log("目标分区: $target")
        if (source != STOCK_PATH) {
            val staged = exec("mkdir -p $STOCK_DIR && cp ${shellQuote(source)} $STOCK_PATH && chmod 600 $STOCK_PATH")
            if (staged.first != 0) {
                log("复制备份到 $STOCK_PATH 失败: ${staged.second.joinToString("\n")}")
                return false
            }
        }
        val writeCode = streamExec("dd if=$STOCK_PATH of=$target bs=1048576 2>&1; sync", log)
        if (writeCode != 0) {
            log("写入 $target 失败（退出码 $writeCode）")
            return false
        }
        val expected = run("sha256sum $STOCK_PATH").firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
        val actual = run("head -c \$(wc -c < $STOCK_PATH) $target | sha256sum")
            .firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
        if (expected.isNotEmpty() && actual.isNotEmpty() && expected != actual) {
            log("校验失败: 备份 $expected，分区 $actual")
            return false
        }
        if (expected.isNotEmpty()) log("SHA256 校验通过: $expected")
        log("原厂镜像已恢复到 ${target}，未自动重启。")
        return true
    }

    /**
     * Complete uninstall: restore stock boot when a backup exists, then remove all Magisk data.
     * Never reboots automatically; the current session keeps root until the user reboots.
     */
    fun uninstallMagisk(context: Context, log: (String) -> Unit = {}): Boolean {
        val source = findStockBackup(context)
        if (source != null) {
            log("完全卸载：先恢复原厂 boot 镜像...")
            if (!restoreStockImage(context, log)) {
                log("警告：原厂镜像恢复失败，继续清理 Magisk 数据")
            }
        } else {
            log("警告：未找到原厂 boot 备份，将只清理 Magisk 数据；重启前请确认已刷回原厂 boot。")
        }
        log("清理 /data/adb 下的 Magisk 数据与模块...")
        val cleanCode = streamExec(
            "rm -rf /data/adb/magisk /data/adb/modules /data/adb/modules_update " +
                "/data/adb/post-fs-data.d /data/adb/service.d " +
                "/data/adb/magisk.db /data/adb/magisk.db-shm /data/adb/magisk.db-wal " +
                "$STOCK_DIR",
            log
        )
        if (cleanCode != 0) {
            log("清理 Magisk 数据失败（退出码 $cleanCode）")
            return false
        }
        log("Magisk 数据、模块已清理；未自动重启，重启后生效。")
        return true
    }

    /** Real reboot used by every Flash / Uninstall / Module page reboot button. */
    fun reboot(reason: String = ""): Boolean {
        val arg = if (reason == "soft_reboot") "" else reason.trim()
        val cmd = if (arg.isEmpty()) "svc power reboot" else "svc power reboot ${shellQuote(arg)}"
        return exec(cmd).first == 0
    }

    fun isMagiskAlphaActive(): Boolean = state().daemonVersion.contains("MAGISK", ignoreCase = true)

    /** KernelSU's per-app "unmount modules" flag has no direct Alpha equivalent; DenyList/zgisk
     *  hiding is managed inside Alpha's policies, so the generic Miuix list defaults to false. */
    fun uidShouldUmount(uid: Int): Boolean = false

    /** KSU profile-shaped view of Alpha's superuser allow-list for Miuix profile screens. */
    fun getAppProfile(key: String, uid: Int): Natives.Profile {
        val allow = suPolicies().firstOrNull { it.first == uid }?.second == 2
        return Natives.Profile(name = key, currentUid = uid, allowSu = allow)
    }

    fun setAppProfile(profile: Natives.Profile): Boolean =
        setSuPolicy(profile.currentUid, profile.allowSu)
}
