# magisk-hw-43499

`topjohnwu/magisk` 31.1 的**单机型分支**，只服务一台机器：

- Huawei Nova 6 5G（**WLZ-AN00**）
- HarmonyOS 4.2（Android 12，kernel 5.10.43）

这台机器不能解锁 bootloader、不能刷分区，root 只能来自 userspace 内核漏洞，重启即失效。
上游 Magisk 假设 boot 镜像可改、由 magiskinit 在 ramdisk 里完成启动阶段；本分支把那一段
整体搬进用户态守护进程，做到「没有 magiskinit 也能起 magiskd 并发布 su」。

配套的一键工具（宿主机侧）在另一个仓库
[wlz-an00-43499](https://github.com/hsushjk/wlz-an00-43499)，`tools/wlz.py` 负责从
adb 把整条链路拉起来。

## 与上游的差异

### 构建

- `native` 只编 `magisk` 目标：vendored xz-embedded 用了新的内核 API（`kmalloc_obj`），
  `magiskinit` / `magiskboot` 编不过，本机也用不到。`app/build-logic/.../Setup.kt`
  只打包 `magisk`、`libinit-ld.so` 两个产物。
- `config.prop` 固定 `abiList=arm64-v8a`；`version` 用 `31.1`，让 `magisk -v` 输出
  `31.1:MAGISK:R`、`su -v` 输出 `31.1:MAGISKSU`，模块安装的版本比较与官方一致。
- **必须 release 构建**（`py -3 build.py -r native magisk`）：debug 版在本机一启动就
  SIGTRAP。

### 守护进程（`native/src/core/daemon.rs`、`bootstages.rs`）

- `daemon_entry()`：绑 socket 前自己 `mkdir` `.magisk`、`.magisk/device`、`.magisk/bin`，
  打上 `u:object_r:magisk_file:s0`，把 `MAGISKTMP` 写回环境；然后 `hw_mark_ready()` +
  `hw_auto_stage()`（开机后补跑 `post-fs-data` / `late_start`）。
- `hw_install_su()`：把 `/proc/self/exe` 复制成 `<MAGISKTMP>/.magisk/bin/su`，再发布一份
  到 `.magisk/alt/su`（`0700` 的目录内核不允许执行，`0755` 的新路径可以）。
- `hw_link_legacy_tmp()`：把 `/dev/.hagisk` 指到镜像目录，兼容旧路径。
- 安全模式只看按键组合（`key_combo`），不再因为 `boot_cnt` 累计而永久进安全模式。
- `is_client()`：除自身 inode 外还认 `su` 的 inode、`/proc/<pid>/cmdline` 的 `su`，并在
  `cred.uid < 10000` 时放行普通 App 作为客户端（真正的 root 授权仍由 `policies` 表决定）。

### `su`（`native/src/core/su/su.cpp`、`daemon.rs`）

- 客户端没有 `MAGISKTMP` 时自举：`hw_discover_magisk_tmp()` 依次读 `/dev/dtag`、
  `/dev/wakeup_gpio`、`/dev/.hagisk_dev/dir`（由一键工具写入镜像根），拿到后 `setenv`。
- 挂载命名空间：客户端已经能看到 `<MAGISKTMP>` 时直接用全局命名空间，避免 pty 在
  client ns 里打不开、只得到空 shell。

### App（`app/core/.../Info.kt`、`ShellInit.kt`、`Layers.kt`、`XSU.kt`，`app/apk/.../home`）

- `Info.init()` 先 `magisk -v` / `magisk -V`，失败则 `su --sqlite "select name, value from
  hw_info"` 读版本号（守护写进这张表），因此没有 `/data/adb/magisk` 也能显示已安装。
- `Info.hwArmLibsuRoot()`：反射把 libsu 的 `currentRootState` 置 1，绕过它一次性缓存
  「没有 root」的判断。
- `ensureEnv()`：跳过上游的运行环境检查（本机永远凑不齐 magiskinit / boot_patch / preinit）。
- Zygisk 状态：本机用 [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext) 代替内置 Zygisk，
  判据是 `pidof zn-daemon`；模块列表的「zygisk 未启用」因此不会误报。
- Xposed 状态：[Vector](https://github.com/JingMatrix/Vector) 2.x 不注册 `serial_vector`
  服务，判据改用 `/data/adb/lspd/cli status --json` 的 `success`。
- 设置里的「临时 root 扩展」三行（启动 Zygisk / 启动 Zygisk+Xposed / 停止）不依赖 App
  常驻，重启 zygote 会杀掉 App 自身，日志写 `/data/local/tmp/hw_layers.log`。
- 电源菜单的「软重启」执行 `stop; sleep 2; start`：只重建 Android 框架，内核与内存里的
  root 保留，Zygisk 注入随之重建；Xposed 需要重新启动（见配套仓库文档）。

## 构建

```powershell
$env:ANDROID_HOME     = 'C:\...\sdk'            # 含 build-tools / platform
$env:ANDROID_NDK_HOME = 'C:\...\ndk\magisk'     # NDK r29+，与 wlz 仓库共用
$env:PATH = "$env:USERPROFILE\.cargo\bin;$env:PATH"
$env:JAVA_HOME = 'C:\...\jdk-17'                # 17 或 25 均可，需 ≥17

py -3 build.py -r native magisk                 # native/out/arm64-v8a/magisk
py -3 build.py app                              # out/app-debug.apk
```

`config.prop` 不入库；从 `config.prop.sample` 复制，至少写：

```
version=31.1
abiList=arm64-v8a
```

安装：`adb push out\app-debug.apk /data/local/tmp/` 然后
`adb shell pm install -r -d /data/local/tmp/app-debug.apk`。这台机器上 `adb install`
偶尔谎报成功（进程已替换、包管理器状态没刷新），以 `pm list packages` 为准。

## 许可

与上游一致：GPLv3。本分支只做机型适配，**不是**上游官方版本；遇到问题不要向上游报告，
反馈请留在本仓库或配套的 wlz-an00-43499 仓库。
## App 包名

本分支的 App 固定使用 `com.hw.m43499`（个人 release 签名）。源码里由两处决定：
`app/build-logic/src/main/java/Setup.kt` 的 `applicationId` 与
`app/core/build.gradle.kts` 的 `APP_PACKAGE_NAME`；native 侧还有
`native/src/include/consts.rs` 的 `APP_PACKAGE_NAME`（daemon 用它找管理器和 provider）。
换包名时这几处必须一起改，否则 daemon 认不出管理器。
