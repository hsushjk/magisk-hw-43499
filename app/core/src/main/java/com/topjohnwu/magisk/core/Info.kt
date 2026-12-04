package com.topjohnwu.magisk.core

import android.app.KeyguardManager
import android.os.Build
import androidx.lifecycle.MutableLiveData
import com.topjohnwu.magisk.core.ktx.getProperty
import com.topjohnwu.magisk.core.model.UpdateInfo
import com.topjohnwu.magisk.core.repository.NetworkService
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils.fastCmd
import com.topjohnwu.superuser.ShellUtils.fastCmdResult
import kotlinx.coroutines.Runnable

object Info {

    private val EMPTY_UPDATE = UpdateInfo()
    var update = EMPTY_UPDATE
        private set

    suspend fun fetchUpdate(svc: NetworkService): UpdateInfo? {
        return if (update === EMPTY_UPDATE) {
            svc.fetchUpdate()?.apply { update = this }
        } else update
    }

    fun resetUpdate() {
        update = EMPTY_UPDATE
    }

    var isRooted = false
    var noDataExec = false
    var patchBootVbmeta = false

    @JvmStatic var env = Env()
        private set
    @JvmStatic var isSAR = false
        private set
    var legacySAR = false
        private set
    var isAB = false
        private set
    var slot = ""
        private set
    var isVendorBoot = false
        private set
    @JvmField val isZygiskEnabled = System.getenv("ZYGISK_ENABLED") == "1"
    @JvmStatic val isFDE get() = crypto == "block"
    @JvmStatic var ramdisk = false
        private set
    private var crypto = ""

    val isEmulator =
        Build.DEVICE.contains("vsoc")
            || getProperty("ro.kernel.qemu", "0") == "1"
            || getProperty("ro.boot.qemu", "0") == "1"

    val isGooglebook get() =
        AppContext.packageManager.hasSystemFeature("com.google.desktop.gms")

    val isPixel get() =
        Build.BRAND.equals("google", ignoreCase = true) && !isGooglebook && !isEmulator

    val isHeadlessSystemUser by lazy {
        getProperty("ro.fw.mu.headless_system_user", "false").toBoolean()
    }

    val isConnected = MutableLiveData(false)

    val showSuperUser: Boolean get() {
        return env.isActive && (Const.USER_ID == 0 || isHeadlessSystemUser
                || Config.suMultiuserMode == Config.Value.MULTIUSER_MODE_USER)
    }

    val isDeviceSecure get() =
        AppContext.getSystemService(KeyguardManager::class.java).isDeviceSecure

    class Env(
        val versionString: String = "",
        val isDebug: Boolean = false,
        code: Int = -1
    ) {
        val versionCode = when {
            code < Const.Version.MIN_VERCODE -> -1
            isRooted -> code
            else -> -1
        }
        val isUnsupported = code > 0 && code < Const.Version.MIN_VERCODE
        // The daemon lives in a directory we created ourselves (no ramdisk on
        // this phone), so its version is only known once `magisk -v` answered.
        val isActive = versionCode > 0 || isRooted
    }

    fun init(shell: Shell) {
        hwArmLibsuRoot()
        if (shell.isRoot) {
            val ver = fastCmd(shell, "magisk -v").split(":")
            val code = runCatching { fastCmd("magisk -V").toInt() }.getOrDefault(-1)
            env = Env(
                ver[0], ver.size >= 3 && ver[2] == "D",
                code
            )
            Config.denyList = fastCmdResult(shell, "magisk --denylist status")
        }

        val map = mutableMapOf<String, String>()
        val list = object : CallbackList<String>(Runnable::run) {
            override fun onAddElement(e: String) {
                val split = e.split("=")
                if (split.size >= 2) {
                    map[split[0]] = split[1]
                }
            }
        }
        shell.newJob().add("(app_init)").to(list).exec()

        fun getVar(name: String) = map[name] ?: ""
        fun getBool(name: String) = map[name].toBoolean()

        isSAR = getBool("SYSTEM_AS_ROOT")
        ramdisk = getBool("RAMDISKEXIST")
        isAB = getBool("ISAB")
        patchBootVbmeta = getBool("PATCHVBMETAFLAG")
        crypto = getVar("CRYPTOTYPE")
        slot = getVar("SLOT")
        legacySAR = getBool("LEGACYSAR")
        isVendorBoot = getBool("VENDORBOOT")

        // Default presets
        Config.recovery = getBool("RECOVERYMODE")
        Config.keepVerity = getBool("KEEPVERITY")
        Config.keepEnc = getBool("KEEPFORCEENCRYPT")
    }

// magisk-hw-43499: libsu remembers the very first `su` lookup in a static field
// and caches "no root" forever. On this phone the first lookup happens before
// the bring-up has published /vendor/bin/su, so hand it the "unknown, verify
// again" state and let it actually exec su.
@Suppress("PrivateAPI")
fun hwArmLibsuRoot() {
    try {
        val f = Class.forName("com.topjohnwu.superuser.internal.Utils")
            .getDeclaredField("currentRootState")
        f.isAccessible = true
        f.setInt(null, 1)
    } catch (t: Throwable) {
        android.util.Log.e("MAGISKDBG", "hwArmLibsuRoot failed: $t")
    }
}
}
