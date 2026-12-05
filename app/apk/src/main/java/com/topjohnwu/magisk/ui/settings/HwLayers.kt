package com.topjohnwu.magisk.ui.settings

import android.content.Context
import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.superuser.Shell
import java.io.File

/**
 * Optional layers on top of the temporary root.
 *
 * The three levels are independent:
 *  - root alone is enough to install Magisk modules and run boot scripts;
 *  - Zygisk Next ([ZYGISK]) adds Zygisk but no Xposed framework;
 *  - Vector ([XPOSED]) is the Xposed framework started on top of Zygisk.
 *
 * The module payloads ship inside the APK ([ensurePayloads]) and are unpacked under
 * `/data/adb/modules` the first time a layer starts, so a fresh phone only needs the root
 * flow plus one tap.
 *
 * The actual work runs in a shell script in `/data/local/tmp`, detached from the app: a
 * zygote restart kills the app (and every other process), and the script has to survive
 * that. The same script can be reproduced from a PC with `tools/wlz.py`.
 */
object HwLayers {

    const val ZYGISK = "zygisk"
    const val XPOSED = "xposed"
    const val STOP = "stop"

    private const val SCRIPT_PATH = "/data/local/tmp/hw_layers.sh"
    private const val LOG_PATH = "/data/local/tmp/hw_layers.log"

    /** Staging area for the bundled payloads; root can read the app's external files. */
    private const val PAYLOAD_DIR = "/sdcard/Android/data/com.hw.m43499/files/layers"

    private val BUNDLED = listOf("zygisksu", "zygisk_vector")

    // ${'$'} keeps Kotlin from interpolating the shell variables.
    private val SCRIPT = """
        #!/system/bin/sh
        # hw_layers.sh <zygisk|xposed|stop> -- optional layers on top of temp root
        IMAGE="${'$'}{MAGISKTMP:-/data/local/mg7}"
        MODS=/data/adb/modules
        ZN=${'$'}MODS/zygisksu
        VEC=${'$'}MODS/zygisk_vector
        PAYLOADS=$PAYLOAD_DIR
        log() { echo "[${'$'}(date +%H:%M:%S)] ${'$'}*"; }

        # Unpack one bundled payload unless the module is already installed.
        install_layer() {
          [ -f "${'$'}MODS/${'$'}1/module.prop" ] && return 0
          [ -f "${'$'}PAYLOADS/${'$'}2" ] || { log "${'$'}3 payload missing"; return 1; }
          log "installing built-in ${'$'}3"
          mkdir -p "${'$'}MODS" || return 1
          tar -xzf "${'$'}PAYLOADS/${'$'}2" -C "${'$'}MODS" || { log "cannot unpack ${'$'}3"; return 1; }
          chmod -R 0755 "${'$'}MODS/${'$'}1" 2>/dev/null
          return 0
        }

        # Zygisk Next refuses to work while Magisk's own Zygisk is on.
        magisk_off_zygisk() {
          [ -x "${'$'}IMAGE/magisk" ] || return 0
          MAGISKTMP="${'$'}IMAGE" "${'$'}IMAGE/magisk" --sqlite \
            "update settings set value=0 where key='zygisk'" >/dev/null 2>&1
          MAGISKTMP="${'$'}IMAGE" "${'$'}IMAGE/magisk" resetprop -n ro.dalvik.vm.native.bridge 0 \
            >/dev/null 2>&1
          return 0
        }

        case "${'$'}1" in
          zygisk|xposed)
            # The libsu shell exports MAGISKTMP and the daemon must not inherit
            # it; more importantly, passing ZYGISK_ENABLED=1/KLOG_ENABLED=1 to
            # post-fs-data.sh produces a zn-daemon that never starts its zygote
            # monitor (service-stage exits silently, inject_state stays 4).
            # Keep the daemon stage identical to the boot path below.
            unset MAGISKTMP
            install_layer zygisksu zygisksu.tgz "Zygisk Next" || exit 2
            magisk_off_zygisk
            [ -x "${'$'}ZN/bin/zygiskd" ] || { log "Zygisk Next binary missing"; exit 2; }
            # A zygote restart only injects while the daemon's zygote monitor runs.
            # `wlz.py root` normally leaves the monitor up already (its late_start
            # replay runs service.sh), so reuse it. Otherwise restart the daemon
            # pair -- through the root relay when it exists, because the app shell's
            # SELinux context cannot always exec the module's binaries.
            rm -f "${'$'}ZN/disable"
            HU=/dev/.hwroot_dev/hu
            if "${'$'}ZN/bin/zygiskd" status 2>/dev/null | grep -q "inject_state:1"; then
              log "zygote monitor already running, keeping the daemon"
            else
              if [ -x "${'$'}HU" ]; then
                log "restarting the daemon pair through the root relay"
                "${'$'}HU" -c "unset MAGISKTMP; rm -f ${'$'}ZN/disable; killall -9 zn-daemon 2>/dev/null; sleep 1; MODDIR=${'$'}ZN sh ${'$'}ZN/post-fs-data.sh >/dev/null 2>&1"
                i=0
                while [ "${'$'}i" -lt 20 ] && ! pidof zn-daemon >/dev/null; do
                  sleep 1
                  i=$((i + 1))
                done
                pidof zn-daemon
                attempt=0
                while [ "${'$'}attempt" -lt 2 ]; do
                  "${'$'}HU" -c "unset MAGISKTMP; cd ${'$'}ZN; setsid nohup ./bin/zygiskd service-stage >>/data/local/tmp/hw_layers.log 2>&1 & sleep 8"
                  "${'$'}ZN/bin/zygiskd" status 2>/dev/null | grep -q "inject_state:1" && break
                  log "zygote monitor not up yet, retrying"
                  attempt=$((attempt + 1))
                done
              else
                kill -9 ${'$'}(pidof zn-daemon) 2>/dev/null
                sleep 1
                log "starting zn-daemon (tmp=${'$'}IMAGE)"
                MODDIR="${'$'}ZN" sh "${'$'}ZN/post-fs-data.sh" </dev/null >/dev/null 2>&1
                sleep 3
                pidof zn-daemon || { log "zn-daemon did not stay up"; exit 3; }
                log "starting the zygote monitor"
                ( cd "${'$'}ZN" && setsid nohup ./bin/zygiskd service-stage \
                    </dev/null >>/data/local/tmp/hw_layers.log 2>&1 & )
              fi
              i=0
              while [ "${'$'}i" -lt 20 ]; do
                sleep 1
                "${'$'}ZN/bin/zygiskd" status 2>/dev/null | grep -q "inject_state:1" && break
                i=$((i+1))
              done
              if ! "${'$'}ZN/bin/zygiskd" status 2>/dev/null | grep -q "inject_state:1"; then
                log "zygote monitor did not start"
                st=$("${'$'}ZN/bin/zygiskd" status 2>&1 | tr '\n' ' ')
                log "status: ${'$'}st"
              fi
            fi
            sleep 4   # let the inline hooks in init settle before the next spawn
            if [ "${'$'}1" = "xposed" ]; then
              install_layer zygisk_vector zygisk_vector.tgz "Vector" || exit 4
              # vectord must be running before system_server comes up, otherwise the
              # framework stays at "No response from the bridge".
              log "starting vectord"
              kill -9 ${'$'}(pidof vectord) 2>/dev/null
              sleep 1
              nohup setsid /system/bin/sh "${'$'}VEC/service.sh" </dev/null >/dev/null 2>&1 &
              sleep 8
              pidof vectord || log "vectord did not stay up"
            fi
            # Restart the primary zygote. system_server is forked from it, and only a
            # fresh fork maps the injected loader; restarting zygote_secondary alone
            # leaves system_server without Zygisk.
            log "restarting zygote (the framework restarts too, ~60 s)"
            setprop ctl.restart zygote
            sleep 25
            injected=""
            for p in ${'$'}(pidof zygote64); do
              grep -qa libzygisk /proc/${'$'}p/maps 2>/dev/null && injected=yes
            done
            if [ -n "${'$'}injected" ]; then
              log "zygisk: libzygisk mapped into the new zygote"
            else
              log "zygisk: no libzygisk in zygote maps"
            fi
            ;;
          stop)
            kill -9 ${'$'}(pidof vectord) 2>/dev/null
            killall -9 zn-daemon 2>/dev/null
            log "stopped"
            ;;
          *)
            echo "usage: ${'$'}0 {zygisk|xposed|stop}"
            exit 64
            ;;
        esac
    """.trimIndent()

    /**
     * Copies the bundled layer payloads into the app's external files dir once per build,
     * so the root-side script can unpack them without the app staying alive.
     */
    fun ensurePayloads(context: Context) {
        runCatching {
            val dir = File(PAYLOAD_DIR)
            if (!dir.isDirectory) dir.mkdirs()
            val stamp = File(dir, ".builtin")
            val want = BuildConfig.APP_VERSION_CODE.toString()
            if (stamp.isFile && stamp.readText().trim() == want) return
            BUNDLED.forEach { name ->
                val target = File(dir, "$name.tgz")
                context.assets.open("layers/$name.tgz").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            stamp.writeText(want)
        }
    }

    /**
     * Writes [SCRIPT] and starts the requested layer detached, so it survives the zygote
     * restart that kills this process.
     */
    fun run(context: Context, level: String): Boolean {
        ensurePayloads(context)
        val shell = runCatching { Shell.getShell() }.getOrNull() ?: return false
        if (!shell.isRoot) return false
        val write = shell.newJob().add(
            "mkdir -p /data/local/tmp && cat > $SCRIPT_PATH <<'HWLAYERS'\n" +
                SCRIPT + "\nHWLAYERS\nchmod 0755 $SCRIPT_PATH && echo written"
        ).exec()
        if (!write.isSuccess) return false
        return shell.newJob().add(
            "(setsid nohup sh $SCRIPT_PATH $level </dev/null >>$LOG_PATH 2>&1 &) ; echo started"
        ).exec().isSuccess
    }
}
