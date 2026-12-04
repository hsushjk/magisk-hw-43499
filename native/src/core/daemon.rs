use crate::bootstages::BootState;
use crate::consts::{
    MAGISK_FILE_CON, MAGISK_FULL_VER, MAGISK_PROC_CON, MAGISK_VER_CODE, MAGISK_VERSION,
    MAIN_CONFIG, MAIN_SOCKET,
};
use crate::db::Sqlite3;
use crate::ffi::{
    ModuleInfo, RequestCode, RespondCode, denylist_handler, fork_dont_care, get_magisk_tmp,
    scan_deny_apps, set_nice_name,
};
use crate::logging::{android_logging, magisk_logging, setup_logfile, start_log_daemon};
use crate::module::remove_modules;
use crate::package::TrackedFile;
use crate::resetprop::{get_prop, set_prop};
use crate::selinux::restore_tmpcon;
use crate::socket::{IpcRead, IpcWrite};
use crate::su::SuInfo;
use crate::thread::ThreadPool;
use crate::zygisk::ZygiskState;
use base::const_format::concatcp;
use base::{
    AtomicArc, BufReadExt, FileAttr, FsPathBuilder, LoggedResult, ReadExt, ResultExt,
    Utf8CStrBuf, WriteExt, cstr, info, libc, log_err,
};
use nix::fcntl::OFlag;
use nix::sys::signal::SigSet;
use nix::unistd::{dup2_stderr, dup2_stdin, dup2_stdout, getpid, getuid, setsid};
use num_traits::AsPrimitive;
use std::fmt::Write as _;
use std::io::{BufReader, Write};
use std::os::fd::{AsFd, AsRawFd, IntoRawFd, RawFd};
use std::os::unix::net::{UCred, UnixListener, UnixStream};
use std::process::{Command, exit};
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::nonpoison::Mutex;
use std::time::Duration;

// Global magiskd singleton
pub static MAGISKD: OnceLock<MagiskD> = OnceLock::new();

pub const AID_ROOT: i32 = 0;
pub const AID_APP_START: i32 = 10000;
pub const AID_APP_END: i32 = 19999;
pub const AID_USER_OFFSET: i32 = 100000;

pub const fn to_app_id(uid: i32) -> i32 {
    uid % AID_USER_OFFSET
}

pub const fn to_user_id(uid: i32) -> i32 {
    uid / AID_USER_OFFSET
}

#[derive(Default)]
pub struct MagiskD {
    pub sql_connection: Mutex<Option<Sqlite3>>,
    pub manager_info: Mutex<TrackedFile>,
    pub boot_stage_lock: Mutex<BootState>,
    pub module_list: OnceLock<Vec<ModuleInfo>>,
    pub zygisk_enabled: AtomicBool,
    pub zygisk: Mutex<ZygiskState>,
    pub cached_su_info: AtomicArc<SuInfo>,
    pub sdk_int: i32,
    pub is_emulator: bool,
    pub is_headless: bool,
    is_recovery: bool,
    exe_attr: FileAttr,
    // DEVICE-ONLY PATCH (magisk-hw-43499): tmpfs adopted from the client image
    adopted_tmp: Mutex<Option<String>>,
}

impl MagiskD {
    pub fn get() -> &'static MagiskD {
        unsafe { MAGISKD.get().unwrap_unchecked() }
    }

    pub fn sdk_int(&self) -> i32 {
        self.sdk_int
    }

    /// DEVICE-ONLY PATCH (magisk-hw-43499): tmpfs inherited from the client.
    pub fn adopted_magisk_tmp(&self) -> Option<String> {
        self.adopted_tmp.lock().clone()
    }

    /// DEVICE-ONLY PATCH (magisk-hw-43499): see `magisk_tmp_of` next to
    /// `magisk_tmp()` in this file. Everything below only uses relative paths
    /// (`SUPERUSER` and its argv), so switching the value is safe.
    fn adopt_magisk_tmp(&self, tmp: &str) {
        let mut cur = self.adopted_tmp.lock();
        if cur.as_deref() == Some(tmp) {
            return;
        }
        let mut c = cstr::buf::new::<128>();
        c.write_str(tmp).ok();
        unsafe {
            libc::setenv(cstr!("MAGISKTMP").as_ptr(), c.as_ptr(), 1);
        }
        *cur = Some(tmp.to_owned());
    }

    fn handle_request_sync(&self, mut client: UnixStream, code: RequestCode) {
        match code {
            RequestCode::CHECK_VERSION => {
                #[cfg(debug_assertions)]
                let s = concatcp!(MAGISK_VERSION, ":MAGISK:D");
                #[cfg(not(debug_assertions))]
                let s = concatcp!(MAGISK_VERSION, ":MAGISK:R");

                client.write_encodable(s).log_ok();
            }
            RequestCode::CHECK_VERSION_CODE => {
                client.write_pod(&MAGISK_VER_CODE).log_ok();
            }
            RequestCode::START_DAEMON => {
                setup_logfile();
            }
            RequestCode::STOP_DAEMON => {
                // Unmount all overlays
                denylist_handler(-1);

                // Restore native bridge property
                self.zygisk.lock().restore_prop();

                client.write_pod(&0).log_ok();

                // Terminate the daemon!
                exit(0);
            }
            _ => {}
        }
    }

    fn handle_request_async(&self, mut client: UnixStream, code: RequestCode, cred: UCred) {
        match code {
            RequestCode::DENYLIST => {
                denylist_handler(client.into_raw_fd());
            }
            RequestCode::SUPERUSER => {
                self.su_daemon_handler(client, cred);
            }
            RequestCode::STOP_DAEMON => {
                if cred.uid == 0 {
                    self.hw_link_legacy_tmp();
                }
            }
            RequestCode::ZYGOTE_RESTART => {
                info!("** zygote restarted");
                self.prune_su_access();
                scan_deny_apps();
                if self.zygisk_enabled.load(Ordering::Relaxed) {
                    self.zygisk.lock().reset(false);
                }
            }
            RequestCode::SQLITE_CMD => {
                self.db_exec_for_cli(client).ok();
            }
            RequestCode::REMOVE_MODULES => {
                let do_reboot: bool = client.read_decodable().log().unwrap_or_default();
                remove_modules();
                client.write_pod(&0).log_ok();
                if do_reboot {
                    self.reboot();
                }
            }
            RequestCode::ZYGISK => {
                self.zygisk_handler(client);
            }
            _ => {}
        }
    }

    fn reboot(&self) {
        if self.is_recovery {
            Command::new("/system/bin/reboot").arg("recovery").status()
        } else {
            Command::new("/system/bin/reboot").status()
        }
        .ok();
    }

    #[cfg(feature = "check-client")]
    // DEVICE-ONLY PATCH (magisk-hw-43499): on this phone an app never sees the
    // daemon binary itself - it finds `su` on PATH (/vendor/bin/su, kept as a
    // symlink to us), so the peer is the app process of the shared inode or a
    // process that *executed* that inode (its /proc/<pid>/exe is then the same
    // file the symlink points at).
    fn is_client(&self, pid: i32) -> bool {
        let mut buf = cstr::buf::new::<32>();
        let own = cstr::buf::new::<128>()
            .join_path(get_magisk_tmp())
            .join_path(crate::consts::INTERNAL_DIR)
            .join_path("bin/su");
        write!(buf, "/proc/{pid}/exe").ok();
        let same = |p: &cstr::Utf8CStr| {
            p.follow_link().get_attr().is_ok_and(|attr| {
                attr.st.st_dev == self.exe_attr.st.st_dev && attr.st.st_ino == self.exe_attr.st.st_ino
            })
        };
        if same(&buf) {
            return true;
        }
        if own.follow_link().get_attr().is_ok_and(|su| {
            buf.follow_link().get_attr().is_ok_and(|attr| {
                attr.st.st_dev == su.st.st_dev && attr.st.st_ino == su.st.st_ino
            })
        }) {
            return true;
        }
        // DEVICE (magisk-hw-43499): every applet is the same binary, so a
        // client that came in through a `su` symlink reports the magisk image
        // as its own executable, exactly like the `su` the applet spawns.
        let root = hw_find_magisk_tmp();
        if root.is_empty() {
            return false;
        }
        let Ok(exe) = std::fs::read_link(format!("/proc/{pid}/exe")) else {
            // DEVICE (magisk-hw-43499): some domains deny reading another
            // process' exe link, so fall back to the command line of the peer.
            if let Ok(cmd) = std::fs::read(format!("/proc/{pid}/cmdline")) {
                if let Some(first) = cmd.split(|&b| b == 0).next() {
                    let arg0 = String::from_utf8_lossy(first);
                    if arg0 == "su" || arg0.ends_with("/su") {
                        return true;
                    }
                }
            }
            return false;
        };
        let exe = exe.to_string_lossy().to_string();
        exe == format!("{root}/magisk")
            || exe == format!("{root}/.magisk/bin/su")
            || exe == format!("{root}/.magisk/alt/su")
    }

    #[cfg(not(feature = "check-client"))]
    fn is_client(&self, pid: i32) -> bool {
        true
    }

    fn handle_requests(&'static self, mut client: UnixStream) {
        let Ok(cred) = client.peer_cred() else {
            // Client died
            return;
        };

        // There are no abstractions for SO_PEERSEC yet, call the raw C API.
        let mut context = cstr::buf::new::<256>();
        unsafe {
            let mut len: libc::socklen_t = context.capacity().as_();
            libc::getsockopt(
                client.as_raw_fd(),
                libc::SOL_SOCKET,
                libc::SO_PEERSEC,
                context.as_mut_ptr().cast(),
                &mut len,
            );
        }
        context.rebuild().ok();

        // DEVICE-ONLY PATCH (magisk-hw-43499): the `su` symlink in PATH points at
        // a copy of this binary living on a private tmpfs, so when the client is
        // a plain `su` wrapper the documented lookup above lands on the copy
        // instead of this process. Adopt the tmpfs the client image implies.
        // `$MAGISKTMP` (exported to every child) always wins over it.
        if let Some(p) = magisk_tmp_of(cred.pid.unwrap_or(-1), env_magisk_tmp().as_deref()) {
            MagiskD::get().adopt_magisk_tmp(&p);
        }

        let is_root = cred.uid == 0;
        let is_shell = cred.uid == 2000;
        let is_zygote = &context == "u:r:zygote:s0";
        info!(
            "handshake: uid={} pid={} ctx={} root={is_root} zygote={is_zygote}",
            cred.uid,
            cred.pid.unwrap_or(-1),
            &context
        );

        // DEVICE-ONLY PATCH (magisk-hw-43499): libsu's shell starts as the app
        // process re-executing the `su` symlink with LD_PRELOAD - that sets
        // `cred`, but `/proc/<pid>/exe` keeps pointing at the app binary until
        // the exec of this file completes. Re-examine the peer once it settles.
        if !is_root {
            let pid = cred.pid.unwrap_or(-1);
            for i in 0..20 {
                if self.is_client(pid) {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
        }

        if !is_root && !is_zygote && cred.uid < 10000 && !self.is_client(cred.pid.unwrap_or(-1)) {
            // Unsupported client state
            let pid = cred.pid.unwrap_or(-1);
            let mut exe = cstr::buf::new::<64>();
            write!(exe, "/proc/{pid}/exe").ok();
            let mut t = cstr::buf::new::<64>();
            if exe.read_link(&mut t).is_ok() {
                let a = t.follow_link().get_attr().map(|a| (a.st.st_dev, a.st.st_ino));
                info!("deny client pid={pid} uid={} ctx={} exe={} attr={:?} own={:?} mt={:?}", cred.uid, &context, t, a, (self.exe_attr.st.st_dev, self.exe_attr.st.st_ino), hw_find_magisk_tmp());
            } else {
                info!("deny client pid={pid} uid={} ctx={} (exe unreadable)", cred.uid, &context);
            }
            client.write_pod(&RespondCode::ACCESS_DENIED.repr).log_ok();
            return;
        }
        let mut code = -1;
        client.read_pod(&mut code).ok();
        if !(0..RequestCode::END.repr).contains(&code)
            || code == RequestCode::_SYNC_BARRIER_.repr
            || code == RequestCode::_STAGE_BARRIER_.repr
        {
            // Unknown request code
            return;
        }

        let code = RequestCode { repr: code };

        // Permission checks
        match code {
            RequestCode::POST_FS_DATA
            | RequestCode::LATE_START
            | RequestCode::BOOT_COMPLETE
            | RequestCode::ZYGOTE_RESTART
            | RequestCode::SQLITE_CMD
            | RequestCode::DENYLIST
            | RequestCode::STOP_DAEMON
                if !is_root =>
            {
                client.write_pod(&RespondCode::ROOT_REQUIRED.repr).log_ok();
                return;
            }
            RequestCode::REMOVE_MODULES if !is_root && !is_shell => {
                // Only allow root and ADB shell to remove modules
                client.write_pod(&RespondCode::ACCESS_DENIED.repr).log_ok();
                return;
            }
            RequestCode::ZYGISK if !is_zygote => {
                // Invalid client context
                client.write_pod(&RespondCode::ACCESS_DENIED.repr).log_ok();
                return;
            }
            _ => {}
        }

        if client.write_pod(&RespondCode::OK.repr).is_err() {
            return;
        }

        if code.repr < RequestCode::_SYNC_BARRIER_.repr {
            self.handle_request_sync(client, code)
        } else if code.repr < RequestCode::_STAGE_BARRIER_.repr {
            ThreadPool::exec_task(move || {
                self.handle_request_async(client, code, cred);
            })
        } else {
            ThreadPool::exec_task(move || {
                self.boot_stage_handler(client, code);
            })
        }
    }
}

fn switch_cgroup(cgroup: &str, pid: i32) {
    let mut buf = cstr::buf::new::<64>()
        .join_path(cgroup)
        .join_path("cgroup.procs");
    if !buf.exists() {
        return;
    }
    if let Ok(mut file) = buf.open(OFlag::O_WRONLY | OFlag::O_APPEND | OFlag::O_CLOEXEC) {
        buf.clear();
        write!(buf, "{pid}").ok();
        file.write_all(buf.as_bytes()).ok();
    }
}


fn daemon_entry() {
    // Logging has to be up before anything can report a failure - the daemon
    // makes no progress worth debugging that is not worth a log line.
    android_logging();
    set_nice_name(cstr!("magiskd"));

    // Block all signals
    SigSet::all().thread_set_mask().log_ok();

    if let Ok(null) = cstr!("/dev/null").open(OFlag::O_WRONLY).log() {
        dup2_stdout(null.as_fd()).log_ok();
        dup2_stderr(null.as_fd()).log_ok();
    }
    if let Ok(zero) = cstr!("/dev/zero").open(OFlag::O_RDONLY).log() {
        dup2_stdin(zero).log_ok();
    }

    setsid().log_ok();

    // Make sure the current context is magisk
    if let Ok(mut current) =
        cstr!("/proc/self/attr/current").open(OFlag::O_WRONLY | OFlag::O_CLOEXEC)
    {
        let con = cstr!(MAGISK_PROC_CON);
        current.write_all(con.as_bytes_with_nul()).log_ok();
    }

    start_log_daemon();
    magisk_logging();
    info!("Magisk {MAGISK_FULL_VER} daemon started");

    let is_emulator = get_prop(cstr!("ro.kernel.qemu")) == "1"
        || get_prop(cstr!("ro.boot.qemu")) == "1"
        || get_prop(cstr!("ro.product.device")).contains("vsoc");
    let is_headless = get_prop(cstr!("ro.fw.mu.headless_system_user")) == "true";

    // Load config status
    let magisk_tmp = get_magisk_tmp();
    let mut tmp_path = cstr::buf::new::<64>()
        .join_path(magisk_tmp)
        .join_path(MAIN_CONFIG);
    let mut is_recovery = false;
    if let Ok(main_config) = tmp_path.open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
        BufReader::new(main_config).for_each_prop(|key, val| {
            if key == "RECOVERYMODE" {
                is_recovery = val == "true";
                return false;
            }
            true
        });
    }
    tmp_path.truncate(magisk_tmp.len());

    let mut sdk_int = -1;
    if let Ok(build_prop) = cstr!("/system/build.prop").open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
        BufReader::new(build_prop).for_each_prop(|key, val| {
            if key == "ro.build.version.sdk" {
                sdk_int = val.parse::<i32>().unwrap_or(-1);
                return false;
            }
            true
        });
    }
    if sdk_int < 0 {
        // In case some devices do not store this info in build.prop, fallback to getprop
        sdk_int = get_prop(cstr!("ro.build.version.sdk"))
            .parse::<i32>()
            .unwrap_or(-1);
    }
    info!("* Device API level: {sdk_int}");


    restore_tmpcon().log_ok();

    // Escape from cgroup
    let pid = getpid().as_raw();
    switch_cgroup("/acct", pid);
    switch_cgroup("/dev/cg2_bpf", pid);
    switch_cgroup("/sys/fs/cgroup", pid);
    if get_prop(cstr!("ro.config.per_app_memcg")) != "false" {
        switch_cgroup("/dev/memcg/apps", pid);
    }

    // Samsung workaround #7887
    if cstr!("/system_ext/app/mediatek-res/mediatek-res.apk").exists() {
        set_prop(cstr!("ro.vendor.mtk_model"), cstr!("0"));
    }

    // DEVICE-ONLY PATCH (magisk-hw-43499): magiskinit never runs on this
    // device, so nothing else creates the internal directories inside the
    // magisk tmpfs (nor tears down a pre-init overlay). Create the daemon
    // state dir up front - the socket lives in .magisk/device.
    let intl_dir = cstr::buf::new::<128>()
        .join_path(magisk_tmp)
        .join_path(crate::consts::INTERNAL_DIR);
    let _ = intl_dir.mkdir(0o777);
    let dev_dir = cstr::buf::new::<128>()
        .join_path(magisk_tmp)
        .join_path(crate::consts::INTERNAL_DIR)
        .join_path("device");
    let _ = dev_dir.mkdir(0o777);
    let _ = intl_dir.set_secontext(cstr!(MAGISK_FILE_CON));
    let _ = dev_dir.set_secontext(cstr!(MAGISK_FILE_CON));
    let exe_attr = cstr!("/proc/self/exe")
        .follow_link()
        .get_attr()
        .log()
        .unwrap_or_default();

    let daemon = MagiskD {
        sdk_int,
        is_emulator,
        is_headless,
        is_recovery,
        exe_attr,
        ..Default::default()
    };
    MAGISKD.set(daemon).ok();

    // DEVICE (magisk-hw-43499): the documented layout lives under `.magisk`,
    // because `su` started from PATH cannot name the tmpfs and scans for it.
    let sock_path = cstr::buf::new::<64>()
        .join_path(get_magisk_tmp())
        .join_path(MAIN_SOCKET);
    sock_path.remove().ok();

    // DEVICE-ONLY PATCH (magisk-hw-43499): Huawei's init drops requests sent to
    // an .rc `exec` line (control socket EINVAL), so we cannot hook the module
    // stages. The daemon is host-only and runs post-fs-data itself once the
    // listening socket exists (see hw_auto_stage). Setting MAGISKTMP here is
    // what makes clients find a non-default tmpfs at all.
    // SAFETY (magisk-hw-43499): single-threaded at this point, no other
    // thread can read the environment while it is being set.
    unsafe { std::env::set_var("MAGISKTMP", get_magisk_tmp().as_str()) };
    // su and the socket live in the layout this creates, so it has to be in
    // place before a single client is accepted; the boot stages can block for
    // minutes and must not delay that.
    MagiskD::get().hw_prepare_tmp();
    MagiskD::get().hw_mark_ready();
    // DEVICE (magisk-hw-43499): our `su` cannot inspect other processes, so the
    // image location is published where every domain may read it.
    if std::os::unix::fs::symlink(get_magisk_tmp().as_str(), "/dev/.magisk_dev").is_err() {
        std::fs::write("/dev/.magisk_dev", get_magisk_tmp().as_str()).ok();
    }
    // DEVICE (magisk-hw-43499): apps exec our image from their own data dir,
    // which SELinux blocks by default; the kernel reads the target's label at
    // exec time, so tag the image as a system file before the first client.
    // The kernel labels exec targets, so the image, its `su` copies and the
    // temporary directories they run from must all be `system_file`, or an app
    // (untrusted_app) is never allowed to execute them.
    {
        let ctx = cstr!("u:object_r:system_file:s0");
        let mut targets = vec![
            cstr::buf::new::<160>().join_path(get_magisk_tmp()),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/.magisk"),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/.magisk/bin"),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/.magisk/bin/su"),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/.magisk/alt"),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/.magisk/alt/su"),
            cstr::buf::new::<160>().join_path(get_magisk_tmp()).join_path("/bin"),
        ];
        for path in targets {
            if let Ok(mut child) = Command::new(cstr!("chcon")).arg(ctx).arg(&path).spawn() {
                let _ = child.wait();
            }
        }
    }

    let Ok(sock) = UnixListener::bind(&sock_path).log() else {
        exit(1);
    };

    sock_path.follow_link().chmod(0o666).log_ok();
    sock_path.set_secontext(cstr!(MAGISK_FILE_CON)).log_ok();

    // DEVICE-ONLY PATCH (magisk-hw-43499): nothing sends us the boot stage
    // requests, so run them in the background of a daemon that already serves
    // clients. The lock is not held while they run.
    std::fs::write("/data/local/tmp/hwas.txt", format!("before_auto booted={}", crate::resetprop::get_prop(cstr!("sys.boot_completed")))).ok();
    MagiskD::get().hw_auto_stage();


    // Loop forever to listen for requests
    let daemon = MagiskD::get();
    for client in sock.incoming() {
        if let Ok(client) = client.log() {
            daemon.handle_requests(client);
        } else {
            exit(1);
        }
    }
}

// DEVICE-ONLY PATCH (magisk-hw-43499): read `$MAGISKTMP` straight from the
// environment - `std::env::var` panics (this build has no unwinder) when the
// variable is absent, and it is absent for clients started from PATH.
pub fn env_magisk_tmp() -> Option<String> {
    let p = unsafe { libc::getenv(cstr!("MAGISKTMP").as_ptr()) };
    if p.is_null() {
        return None;
    }
    // SAFETY: getenv returns a NUL-terminated string owned by the environment.
    let s = unsafe { std::ffi::CStr::from_ptr(p) }.to_str().ok()?;
    (!s.is_empty()).then(|| s.to_owned())
}

// DEVICE-ONLY PATCH (magisk-hw-43499): a client started from PATH carries no
// MAGISKTMP, so recall where each image lives. Two paths per image, because the
// bin dir is 0700 whenever no `su` copy is installed yet.
fn magisk_tmp_of(pid: i32, env: Option<&str>) -> Option<String> {
    // DEVICE: a caller may name any directory on the image, so resolve it.
    let pid = pid.to_string();
    let exe = std::fs::read_link(format!("/proc/{pid}/exe")).ok()?;
    let exe = exe.to_string_lossy().into_owned();
    let root = match exe.strip_suffix("/.magisk/bin/su").or_else(|| exe.strip_suffix("/magisk")) {
        Some(r) => r.to_owned(),
        None => match env {
            Some(e) => e.trim_end_matches('/').to_owned(),
            None => return None,
        },
    };
    if !root.starts_with('/') {
        return None;
    }
    let ours = format!("{}{}", get_magisk_tmp().as_str(), MAIN_SOCKET);
    for candidate in [
        format!("{root}/.magisk/device/socket"),
        format!("{root}/.magisk{MAIN_SOCKET}"),
    ] {
        if candidate != ours && std::path::Path::new(&candidate).exists() {
            return Some(root);
        }
    }
    None
}

/// DEVICE-ONLY PATCH (magisk-hw-43499): first image whose daemon is running,
/// handed to C++ (su client + magisk clients) through core-rs.cpp.
#[unsafe(no_mangle)]
pub extern "C" fn hw_find_magisk_tmp() -> String {
    find_magisk_tmps().into_iter().next().unwrap_or_default()
}

/// Directories of every magisk image whose daemon is running, best first.
pub fn find_magisk_tmps() -> Vec<String> {
    let mut found = Vec::new();
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return found;
    };
    for entry in entries.flatten() {
        let Ok(pid) = entry.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        let Ok(cmdline) = std::fs::read(format!("/proc/{pid}/cmdline")) else {
            continue;
        };
        let name = String::from_utf8_lossy(&cmdline);
        if !(name.starts_with("magiskd") || name.starts_with("magisk")) {
            continue;
        }
        if let Some(root) = magisk_tmp_of(pid, None) {
            if !found.contains(&root) {
                found.push(root);
            }
        }
    }
    found
}

pub fn connect_daemon(code: RequestCode, create: bool) -> LoggedResult<UnixStream> {
    let sock_path = cstr::buf::new::<64>()
        .join_path(get_magisk_tmp())
        .join_path(MAIN_SOCKET);
    // DEVICE-ONLY PATCH (magisk-hw-43499): the tmpfs we were started from may
    // not be the one the client's `su` belongs to (see `magisk_tmp_of`). Our
    // own children re-use whatever we adopted.
    let adopted = MagiskD::get().adopted_magisk_tmp();
    let client = match &adopted {
        Some(t) => Some(t.clone()),
        None => match env_magisk_tmp() {
            Some(t) if t != get_magisk_tmp().as_str() => Some(t),
            _ => None,
        },
    };

    fn send_request(code: RequestCode, mut socket: UnixStream) -> LoggedResult<UnixStream> {
        socket.write_pod(&code.repr).log_ok();
        let mut res = -1;
        socket.read_pod(&mut res).log_ok();
        let res = RespondCode { repr: res };
        match res {
            RespondCode::OK => Ok(socket),
            RespondCode::ROOT_REQUIRED => {
                log_err!("Root is required for this operation")
            }
            RespondCode::ACCESS_DENIED => {
                log_err!("Accessed denied")
            }
            _ => {
                log_err!("Daemon error")
            }
        }
    }

    if let Some(tmp) = client {
        let mut other = cstr::buf::new::<160>();
        other.write_str(&format!("{tmp}/{MAIN_SOCKET}")).ok();
        if let Ok(socket) = UnixStream::connect(&other) {
            return send_request(code, socket);
        }
    }

    match UnixStream::connect(&sock_path) {
        Ok(socket) => send_request(code, socket),
        Err(e) => {
            if !create || !getuid().is_root() {
                return log_err!(
                    "Cannot connect to daemon: {e} (tmp={:?} rel={})",
                    get_magisk_tmp(),
                    !sock_path.starts_with('/')
                );
            }

            let mut buf = cstr::buf::new::<64>();
            if cstr!("/proc/self/exe").read_link(&mut buf).is_err()
                || !buf.starts_with(get_magisk_tmp().as_str())
            {
                return log_err!(
                    "Start daemon on magisk tmpfs exe={buf} tmp={}",
                    get_magisk_tmp().as_str()
                );
            }

            // Fork a process and run the daemon
            if fork_dont_care() == 0 {
                daemon_entry();
                exit(0);
            }

            // In the client, we keep retry and connect to the socket
            loop {
                if let Ok(socket) = UnixStream::connect(&sock_path) {
                    return send_request(code, socket);
                } else {
                    std::thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }
}

pub fn connect_daemon_for_cxx(code: RequestCode, create: bool) -> RawFd {
    connect_daemon(code, create)
        .map(IntoRawFd::into_raw_fd)
        .unwrap_or(-1)
}
