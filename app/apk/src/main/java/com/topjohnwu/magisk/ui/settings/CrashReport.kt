package com.topjohnwu.magisk.ui.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.topjohnwu.magisk.core.R
import com.topjohnwu.superuser.Shell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Collects whatever is useful to diagnose a crash after rooting this device:
 * pstore/ramoops, dmesg, logcat, Magisk daemon logs and a few kernel/property dumps.
 *
 * The phone has no magiskinit, so there is nothing that survives a reboot to
 * store a previous-boot log; pstore is the only source for the dead boot.
 */
object CrashReport {

    private const val STAGE = "/data/local/tmp/.magisk_trap"
    private const val DOWNLOAD = "/sdcard/Download"

    fun collect(context: Context) {
        Toast.makeText(context, "collecting…", Toast.LENGTH_SHORT).show()
        thread(name = "crash-report") {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val name = "magisk-trap-$stamp.zip"
            val msg = try {
                collectBlocking(context, stamp, name)?.let {
                    context.getString(R.string.crash_collect_done, it)
                } ?: context.getString(R.string.crash_collect_failed)
            } catch (t: Throwable) {
                context.getString(R.string.crash_collect_failed)
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun collectBlocking(context: Context, stamp: String, name: String): String? {
        val stage = File(context.getExternalFilesDir(null), "trap").apply {
            deleteRecursively()
            mkdirs()
        }
        val script = """
            set +e
            D=$STAGE
            rm -rf ${'$'}D
            mkdir -p ${'$'}D/proc ${'$'}D/logs ${'$'}D/pstore ${'$'}D/magisk ${'$'}D/sepolicy
            chmod 777 ${'$'}D
            getprop > ${'$'}D/props.txt 2>&1
            cat /proc/version > ${'$'}D/proc/version.txt 2>&1
            cat /proc/cmdline > ${'$'}D/proc/cmdline.txt 2>&1
            cat /proc/uptime > ${'$'}D/proc/uptime.txt 2>&1
            cat /proc/last_kmsg > ${'$'}D/proc/last_kmsg.txt 2>/dev/null
            cat /sys/fs/pstore/console-ramoops-0 > ${'$'}D/proc/console-ramoops-0.txt 2>/dev/null
            ls -la /sys/fs/pstore > ${'$'}D/pstore/list.txt 2>&1
            cp -f /sys/fs/pstore/* ${'$'}D/pstore/ 2>/dev/null
            cat /sys/fs/selinux/enforce > ${'$'}D/sepolicy/enforce.txt 2>&1
            cat /proc/self/attr/current > ${'$'}D/sepolicy/self_attr.txt 2>&1
            ls -Z /vendor/bin > ${'$'}D/sepolicy/vendor_bin.txt 2>&1
            mount > ${'$'}D/mount.txt 2>&1
            cat /proc/modules > ${'$'}D/proc/modules.txt 2>&1
            dmesg > ${'$'}D/logs/dmesg.txt 2>&1
            logcat -b all -d -t 30000 > ${'$'}D/logs/logcat.txt 2>&1
            cp -f /data/adb/magisk.db ${'$'}D/magisk/ 2>/dev/null
            cp -f /data/adb/*.log ${'$'}D/magisk/ 2>/dev/null
            cp -f /data/local/tmp/*.txt ${'$'}D/magisk/ 2>/dev/null
            ls -la /data/adb > ${'$'}D/magisk/ls_adb.txt 2>&1
            ls -la /data/adb/modules > ${'$'}D/magisk/ls_modules.txt 2>&1
            ls -la /data/local/tmp > ${'$'}D/magisk/ls_tmp.txt 2>&1
            cat /dev/dtag > ${'$'}D/magisk/dtag.txt 2>&1
            /data/local/mg7/magisk -v > ${'$'}D/magisk/magisk_v.txt 2>&1
            /vendor/bin/su -v > ${'$'}D/magisk/su_v.txt 2>&1
            /vendor/bin/su -c id > ${'$'}D/magisk/su_id.txt 2>&1
            rm -rf ${stage.absolutePath}
            mkdir -p ${stage.absolutePath}
            cp -r ${'$'}D/. ${stage.absolutePath}/
            chmod -R 777 ${stage.absolutePath}
            chown -R ${context.applicationInfo.uid}:${context.applicationInfo.uid} ${stage.absolutePath}
            echo OK
        """.trimIndent()

        val result = Shell.cmd(script).exec()
        if (!result.isSuccess) return null

        val zip = File(context.cacheDir, name)
        zipOut(stage, zip)
        stage.deleteRecursively()

        val out = "$DOWNLOAD/$name"
        val cp = Shell.cmd("cp -f '${zip.absolutePath}' '$out' && chmod 666 '$out' && echo OK").exec()
        return if (cp.isSuccess) name else null
    }

    private fun zipOut(src: File, dest: File) {
        ZipOutputStream(dest.outputStream().buffered()).use { zos ->
            src.walkTopDown().forEach { f ->
                if (f == src) return@forEach
                val path = f.relativeTo(src).path.replace('\\', '/')
                if (f.isDirectory) {
                    zos.putNextEntry(ZipEntry("$path/"))
                    zos.closeEntry()
                } else {
                    zos.putNextEntry(ZipEntry(path))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }
}