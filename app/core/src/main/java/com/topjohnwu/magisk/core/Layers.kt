package com.topjohnwu.magisk.core

import android.content.Context

/**
 * Live state of the two optional layers stacked on top of the temporary root.
 *
 * Neither layer can be started by magiskinit here (there is no boot ramdisk), so both are
 * ordinary processes owned by their modules: [ZYGISK_DAEMON] comes from Zygisk Next and
 * [XPOSED_DAEMON] from Vector. The process table is the source of truth for the home
 * screen cells; the actual layers are started from Settings or from the companion host
 * tool (`tools/wlz.py`).
 *
 * Zygisk is only reported as up when a live daemon exists *and* the loader is mapped into
 * a zygote. A running daemon alone means nothing: system_server will have been forked
 * without the bridge, and every Zygisk module (including Vector) silently does nothing.
 */
object Layers {

    const val ZYGISK_DAEMON = "zn-daemon"
    const val XPOSED_DAEMON = "vectord"

    const val VECTOR_PACKAGE = "org.matrix.vector.manager"

    private const val ZYGISK_DIR = "/data/adb/modules/zygisksu"
    private const val ZYGISK_INFO = "/data/adb/zygisksu/modules_info"

    @Volatile @JvmStatic var zygisk = false
        private set

    @Volatile @JvmStatic var xposed = false
        private set

    @Volatile @JvmStatic var selinux = ""
        private set

    private var suPath: String? = null

    /**
     * Runs one command through `su` in a one-shot child process and returns its output.
     *
     * This deliberately bypasses libsu: its root state is cached at startup, and on this
     * build the cached shell could report success while every job returned an empty stream.
     * A short-lived `su -c` child is predictable and cheap enough for a poll that runs
     * every few seconds.
     */
    private fun probe(cmd: String): String {
        val su = suPath ?: run {
            val candidate = listOf(
                "/vendor/bin/su",
                "/data/local/mg7/.magisk/alt/su",
                "su"
            ).firstOrNull { it == "su" || java.io.File(it).canExecute() }
            candidate?.also { suPath = it } ?: return ""
        }
        return runCatching {
            val proc = ProcessBuilder(su, "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            if (!proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) proc.destroy()
            text.trim()
        }.getOrDefault("")
    }

    fun refresh() {
        val raw = probe(
            "echo Z:\$(pidof $ZYGISK_DAEMON); " +
                "echo L:\$(for p in \$(pidof zygote64 zygote); do " +
                "grep -qa libzygisk /proc/\$p/maps 2>/dev/null && echo y; done); " +
                "echo X:\$(pidof $XPOSED_DAEMON); " +
                "echo V:\$(/data/adb/lspd/cli status --json 2>/dev/null | grep -c 'success.*true'); " +
                "echo S:\$(getenforce)"
        )
        fun field(key: String) = raw.lineSequence()
            .firstOrNull { it.startsWith("$key:") }
            ?.removePrefix("$key:").orEmpty().trim().orEmpty()

        // `pidof` prints every pid on one line ("6225 6853"), so split before testing.
        fun pids(value: String) =
            value.split(' ', '\n', '\t', '\r').any { it.toIntOrNull() != null }

        zygisk = pids(field("Z")) && field("L").contains('y')
        // Vector's control socket reports success only after the framework is really bound.
        xposed = pids(field("X")) && (field("V").toIntOrNull() ?: 0) > 0
        selinux = field("S").lineSequence().firstOrNull().orEmpty().trim()
    }

    /** Text shown when the Zygisk cell is tapped: version, daemon, loaded modules. */
    fun zygiskDetails(context: Context): String {
        // One su round trip: four separate spawns take seconds and the dialog would look
        // stuck on its spinner.
        val raw = probe(
            "echo V:\$(sed -n 's/^version=//p' $ZYGISK_DIR/module.prop); " +
                "echo P:\$(pidof $ZYGISK_DAEMON); " +
                "echo M:\$(cat $ZYGISK_INFO | tr '\\n' '|')"
        )
        val ver = raw.lineSequence().firstOrNull { it.startsWith("V:") }
            ?.removePrefix("V:").orEmpty().trim()
        val pid = raw.lineSequence().firstOrNull { it.startsWith("P:") }
            ?.removePrefix("P:").orEmpty().trim()
        val mods = raw.lineSequence().firstOrNull { it.startsWith("M:") }
            ?.removePrefix("M:").orEmpty().replace('|', '\n').trim()
        return buildString {
            append(context.getString(R.string.layers_version, ver.ifEmpty { context.getString(R.string.layers_unknown) }))
                .append('\n')
            append(
                if (pid.isNotEmpty()) context.getString(R.string.layers_daemon_running, pid)
                else context.getString(R.string.layers_daemon_stopped)
            ).append('\n')
            append(context.getString(R.string.layers_modules, mods.ifEmpty { context.getString(R.string.layers_modules_none) }))
        }
    }
}