package com.topjohnwu.magisk.core.ktx

import com.topjohnwu.magisk.core.Config
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reboots the device, or restarts just the Android runtime.
 *
 * @param reason `"userspace"` for a framework-only restart, `"recovery"` for the recovery
 *   image, anything else for a normal reboot of the given reason.
 */
fun reboot(reason: String = if (Config.recovery) "recovery" else "") {
    if (reason == "userspace") {
        // HarmonyOS ignores the PowerManager userspace reason (it logs "confirm:false" and
        // returns), so drive init directly. The kernel and magiskd stay up; zygote,
        // system_server, SystemUI and adbd are recreated. Zygisk is injected into the new
        // zygote, so it survives; Xposed has to be started again afterwards.
        Shell.cmd("/system/bin/stop; sleep 2; /system/bin/start").submit()
        return
    }
    if (reason == "recovery") {
        // KEYCODE_POWER = 26; also hides the "Factory data reset" message some UIs show.
        Shell.cmd("/system/bin/input keyevent 26").submit()
    }
    Shell.cmd("/system/bin/svc power reboot $reason || /system/bin/reboot $reason").submit()
}

suspend fun Shell.Job.await() = withContext(Dispatchers.IO) { exec() }