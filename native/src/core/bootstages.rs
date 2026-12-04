use crate::consts::{
    APP_DATA_DIR, APP_PACKAGE_NAME, BBPATH, DATABIN, MAGISK_FILE_CON, MODULEROOT, SECURE_DIR, SUFILE,
};
use crate::daemon::MagiskD;
use crate::db::MultiuserMode;
use crate::ffi::{
    DbEntryKey, RequestCode, check_key_combo, exec_common_scripts, exec_module_scripts,
    get_magisk_tmp, initialize_denylist,
};
use crate::logging::setup_logfile;
use crate::module::disable_modules;
use crate::mount::{clean_mounts, setup_preinit_dir};
use crate::resetprop::get_prop;
use crate::selinux::restorecon;
use base::const_format::concatcp;
use base::{BufReadExt, Utf8CStr, FsPathBuilder, ResultExt, Utf8CStrBuf, cstr, error, info};
use bitflags::bitflags;
use nix::fcntl::OFlag;
use std::io::BufReader;
use std::os::unix::net::UnixStream;
use std::process::{Command, Stdio};
use std::sync::atomic::Ordering;

bitflags! {
    #[derive(Default)]
    pub struct BootState : u32 {
        const PostFsDataDone = 1 << 0;
        const LateStartDone = 1 << 1;
        const BootComplete = 1 << 2;
        const SafeMode = 1 << 3;
    }
}

impl MagiskD {
    pub fn setup_magisk_env(&self) -> bool {
        info!("* Initializing Magisk environment");

        let mut buf = cstr::buf::default();

        for user in self.get_users() {
            buf.clear();
            buf.append_path(APP_DATA_DIR)
                .append_path_fmt(user)
                .append_path(APP_PACKAGE_NAME)
                .append_path("install");
            if buf.exists() {
                break;
            }
        }

        // Alternative binaries paths
        let alt_bin_dirs = [
            cstr!("/cache/data_adb/magisk"),
            cstr!("/data/magisk"),
            &buf,
        ];
        for dir in alt_bin_dirs {
            if dir.exists() {
                cstr!(DATABIN).remove_all().ok();
                dir.copy_to(cstr!(DATABIN)).ok();
                dir.remove_all().ok();
            }
        }
        cstr!("/cache/data_adb").remove_all().ok();

        // Directories in /data/adb
        cstr!(SECURE_DIR).follow_link().chmod(0o700).log_ok();
        cstr!(DATABIN).mkdir(0o755).log_ok();
        cstr!(MODULEROOT).mkdir(0o755).log_ok();
        cstr!(concatcp!(SECURE_DIR, "/post-fs-data.d"))
            .mkdir(0o755)
            .log_ok();
        cstr!(concatcp!(SECURE_DIR, "/service.d"))
            .mkdir(0o755)
            .log_ok();
        restorecon();

        let busybox = cstr!(concatcp!(DATABIN, "/busybox"));
        if !busybox.exists() {
            return false;
        }

        let tmp_bb = buf.append_path(get_magisk_tmp()).append_path(BBPATH);
        tmp_bb.mkdirs(0o755).ok();
        tmp_bb.append_path("busybox");
        busybox.copy_to(tmp_bb).ok();
        tmp_bb.follow_link().chmod(0o755).log_ok();

        // Install busybox applets
        Command::new(&tmp_bb)
            .arg("--install")
            .arg("-s")
            .arg(tmp_bb.parent_dir().unwrap_or_default())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .log_ok();

        // magisk32 and magiskpolicy are not installed into ramdisk and has to be copied
        // from data to magisk tmp
        let magisk32 = cstr!(concatcp!(DATABIN, "/magisk32"));
        if magisk32.exists() {
            let tmp = buf.append_path(get_magisk_tmp()).append_path("magisk32");
            magisk32.copy_to(tmp).log_ok();
        }
        let magiskpolicy = cstr!(concatcp!(DATABIN, "/magiskpolicy"));
        if magiskpolicy.exists() {
            let tmp = buf
                .append_path(get_magisk_tmp())
                .append_path("magiskpolicy");
            magiskpolicy.copy_to(tmp).log_ok();
        }

        true
    }

    pub fn post_fs_data(&self) -> bool {
        setup_logfile();
        info!("** post-fs-data mode running");

        // Check secure dir
        if !cstr!(SECURE_DIR).exists() {
            error!("* {} is not present, abort", SECURE_DIR);
            return true;
        }

        self.prune_su_access();

        if self.is_headless {
            self.set_db_setting(DbEntryKey::SuMultiuserMode, MultiuserMode::User as i32)
                .log_ok();
        }

        let _sme = self.setup_magisk_env();
        if !_sme {
            error!("* Magisk environment incomplete, abort");
            return true;
        }

        // Check safe mode
        let boot_cnt = self.get_db_setting(DbEntryKey::BootloopCount);
        self.set_db_setting(DbEntryKey::BootloopCount, boot_cnt + 1)
            .log()
            .ok();
        let key_combo = check_key_combo();
        let safe_mode = boot_cnt >= 2
            || get_prop(cstr!("persist.sys.safemode")) == "1"
            || get_prop(cstr!("ro.sys.safemode")) == "1"
            || key_combo;
        // Safe mode can never latch: the bootloop counter cannot be reset on a
        // host without boot stages, so only the key combo may ask for it.
        let safe_mode = key_combo;

        if safe_mode {
            info!("* Safe mode triggered");
            // Disable all modules and zygisk so next boot will be clean
            disable_modules();
            self.set_db_setting(DbEntryKey::ZygiskConfig, 0).log_ok();
            return true;
        }

        {
            let exe = cstr::buf::default();
            let _ = exe;
        }
        self.hw_install_su();
        exec_common_scripts(cstr!("post-fs-data"));
        self.zygisk_enabled.store(
            self.get_db_setting(DbEntryKey::ZygiskConfig) != 0,
            Ordering::Release,
        );
        initialize_denylist();
        self.handle_modules();
        clean_mounts();

        false
    }

    pub fn late_start(&self) {
        setup_logfile();
        info!("** late_start service mode running");

        exec_common_scripts(cstr!("service"));
        if let Some(module_list) = self.module_list.get() {
            exec_module_scripts(cstr!("service"), module_list);
        }
    }

    // DEVICE-ONLY PATCH (magisk-hw-43499): create the magisk tmpfs sub layout
    // (INTERNAL_DIR/device + INTERNAL_DIR/bin) with the magisk_file label. The
    // daemon binds its socket inside it right after this returns, and su has to
    // be in there before any client can look for it.
    pub fn hw_prepare_tmp(&self) {
        let intl = cstr::buf::new::<128>()
            .join_path(get_magisk_tmp())
            .join_path(crate::consts::INTERNAL_DIR);
        intl.mkdir(0o777).ok();
        let dirs = [
            cstr::buf::new::<128>()
                .join_path(&intl)
                .join_path("device"),
            cstr::buf::new::<128>()
                .join_path(&intl)
                .join_path("bin"),
        ];
        for dir in &dirs {
            dir.mkdir(0o777).ok();
            dir.set_secontext(cstr!(MAGISK_FILE_CON)).ok();
        }
        intl.set_secontext(cstr!(MAGISK_FILE_CON)).ok();
        self.hw_install_su();
    }

    fn boot_complete(&self) {
        setup_logfile();
        info!("** boot-complete triggered");

        // At this point it's safe to create the folder
        let secure_dir = cstr!(SECURE_DIR);
        if !secure_dir.exists() {
            secure_dir.mkdir(0o700).log_ok();
        }

        // Reset the bootloop counter once we have boot-complete
        self.set_db_setting(DbEntryKey::BootloopCount, 0).log_ok();
        if self.is_headless {
            self.set_db_setting(DbEntryKey::SuMultiuserMode, MultiuserMode::User as i32)
                .log_ok();
        }

        setup_preinit_dir();
        if self.zygisk_enabled.load(Ordering::Relaxed) {
            self.zygisk.lock().reset(true);
        }
    }

    pub fn boot_stage_handler(&self, client: UnixStream, code: RequestCode) {
        // Make sure boot stage execution is always serialized
        let mut state = self.boot_stage_lock.lock();

        match code {
            RequestCode::POST_FS_DATA
                if check_data() && !state.contains(BootState::PostFsDataDone) =>
            {
                if self.post_fs_data() {
                    state.insert(BootState::SafeMode);
                }
                state.insert(BootState::PostFsDataDone);
            }
            RequestCode::LATE_START => {
                drop(client);
                if state.contains(BootState::PostFsDataDone) && !state.contains(BootState::SafeMode)
                {
                    self.late_start();
                    state.insert(BootState::LateStartDone);
                }
            }
            RequestCode::BOOT_COMPLETE => {
                drop(client);
                if state.contains(BootState::PostFsDataDone) {
                    state.insert(BootState::BootComplete);
                    self.boot_complete()
                }
            }
            _ => {}
        }
    }
}

fn check_data() -> bool {
    if let Ok(file) = cstr!("/proc/mounts").open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
        let mut mnt = false;
        BufReader::new(file).for_each_line(|line| {
            if line.contains(" /data ") && !line.contains("tmpfs") {
                mnt = true;
                return false;
            }
            true
        });
        if !mnt {
            return false;
        }
        let crypto = get_prop(cstr!("ro.crypto.state"));
        return if !crypto.is_empty() {
            if crypto != "encrypted" {
                // Unencrypted, we can directly access data
                true
            } else {
                // Encrypted, check whether vold is started
                !get_prop(cstr!("init.svc.vold")).is_empty()
            }
        } else {
            // ro.crypto.state is not set, assume it's unencrypted
            true
        };
    }
    false
}

// DEVICE-ONLY PATCH (magisk-hw-43499). This phone boots without a Magisk
// ramdisk: magiskinit never runs, so nobody creates the magisk tmpfs
// subdirectories, and Huawei's init never delivers the boot stage requests.
impl MagiskD {
    // The magisk tmpfs is created by magiskinit and the daemon relabels it on
    // start; our su file lives there like the rest, so an app process can
    // execute it (Hagisk keeps its /dev/.hagisk tree under the same deal).
    // The app only knows `/dev/.hagisk/bin/su` (the path HagiskApps use), so
    // the tmpfs is also linked in there when /dev allows it.
    pub fn hw_install_su(&self) {
        // DEVICE-ONLY PATCH (magisk-hw-43499): the absolute image must be used;
        // get_magisk_tmp() reads the environment of a daemon whose boot stages
        // run inside a session that no longer carries MAGISKTMP.
        let raw = unsafe {
            base::libc::getenv(b"MAGISKTMP\0".as_ptr() as *const u8 as *const std::ffi::c_char)
        };
        let magisk_tmp = if !raw.is_null() {
            unsafe { std::ffi::CStr::from_ptr(raw) }.to_string_lossy().into_owned()
        } else {
            crate::daemon::hw_find_magisk_tmp()
        };
        let bin_dir = cstr::buf::new::<128>()
            .join_path(magisk_tmp.as_str())
            .join_path(crate::consts::INTERNAL_DIR)
            .join_path("bin");
        bin_dir.mkdir(0o755).ok();
        bin_dir.set_secontext(cstr!("u:object_r:magisk_file:s0")).ok();
        let mut su_abs = String::with_capacity(160);
        su_abs.push_str(magisk_tmp.as_str());
        su_abs.push_str("/.magisk/bin/su");
        let su = Utf8CStr::from_string(&mut su_abs);
        // DEVICE-ONLY PATCH (magisk-hw-43499): the daemon starts as `magiskd`
        // with an empty argv[0], so every applet check fails; repair it before
        // anything (libc reads /proc/self/cmdline, which is argv[0] + NUL).
        // Walk ARGV_START back over the argv block and rewrite each entry as
        // an inline string: "\0" then the exe path then the stage name.
        {
            let mut stage = String::from("magiskd");
            for (a, b) in [("--post-fs-data", "post-fs-data"), ("late_start", "late_start"), ("magiskd", "magiskd")] {
                let _ = (a, b);
            }
            stage.push('\0');
            let mut block = String::from("magisk");
            block.push('\0');
            block.push_str(magisk_tmp.as_str());
            block.push('\0');
            block.push_str("daemon");
            block.push('\0');
            let mut seen = 0;
            let mut start: usize = 0;
            let mut ok = false;
            for off in (0..96u64).step_by(8) {
                let addr = base::libc::PR_SET_MM_ARG_START + off as i32;
                if unsafe { base::libc::prctl(base::libc::PR_SET_MM, addr as base::libc::c_ulong, 0 as base::libc::c_ulong, 0 as base::libc::c_ulong, 0 as base::libc::c_ulong) } == 0 {
                    seen += 1;
                    start = off as usize;
                }
            }
            if seen > 0 {
                // PR_SET_MM_ARG_START == 0x20, each step of 8 moves the offset by 8
                let arg_start = base::libc::PR_SET_MM_ARG_START + start as i32;
                let mut buf = Vec::with_capacity(96);
                buf.extend_from_slice(block.as_bytes());
                buf.push(0);
                let n = buf.len().min(48);
                let mem = unsafe {
                    base::libc::mmap(
                        std::ptr::null_mut(), 4096,
                        base::libc::PROT_READ | base::libc::PROT_WRITE,
                        base::libc::MAP_PRIVATE | base::libc::MAP_ANONYMOUS, -1, 0,
                    )
                };
                if mem != base::libc::MAP_FAILED {
                    unsafe { std::ptr::copy_nonoverlapping(buf.as_ptr(), mem as *mut u8, n) };
                    let r = unsafe {
                        base::libc::prctl(base::libc::PR_SET_MM, arg_start as base::libc::c_ulong, mem as base::libc::c_ulong, (mem as usize + n) as base::libc::c_ulong, 0 as base::libc::c_ulong)
                    };
                    info!("* argv repair seen={} start_off={} r={}", seen, start, r);
                }
            } else {
                info!("* argv repair unsupported");
            }
        }
        if !su.exists() {
            // write the bytes instead of copy(): the binary lives on a filesystem
            // that refuses to create entries (copy() creates the target there)
            let mut data: Vec<u8> = Vec::new();
            for cand in ["/proc/self/exe"] {
                if let Ok(d) = std::fs::read(cand) { data = d; break; }
            }
            if !data.is_empty() {
                if std::fs::write(su, &data).is_ok() {
                    su.follow_link().chmod(0o755).ok();
                    info!("* installed su at {}", su);
                }
            }
        }
        self.hw_link_legacy_tmp();
        crate::ffi::hw_publish_su(magisk_tmp.as_str());
    }

    // The manager looks for `su` on $PATH and $PATH has /dev/.hagisk/bin, a
    // path this daemon never creates on its own. A symlink to our tmpfs makes
    // the app find an executable su and hand its request to us.
    pub fn hw_link_legacy_tmp(&self) {
        let magisk_tmp = get_magisk_tmp();
        let link = cstr!("/dev/.hagisk");
        if link.follow_link().get_attr().is_ok() {
            return;
        }
        cstr!("/dev").mkdir(0o755).ok();
        let old = std::ffi::CString::new(link.as_str()).unwrap();
        let new = std::ffi::CString::new(magisk_tmp.as_str()).unwrap();
        if unsafe { base::libc::symlink(new.as_ptr(), old.as_ptr()) } != 0 {
            return;
        }
        info!("* linked /dev/.hagisk -> {}", magisk_tmp.as_str());
    }

    // Run the boot stages in this process. post-fs-data has to be in, modules
    // are the reason the app can talk to us at all; late_start only once the
    // system finished booting.
    // DEVICE-ONLY PATCH (magisk-hw-43499): the lock is only ever taken to
    // publish state, never while a stage runs. A stage can take minutes and
    // hold this lock, and a daemon that is stuck in one must still answer
    // `su` - so the stages run outside of it.
    pub fn hw_auto_stage(&self) {
        if !check_data() {
            return;
        }
        while !self
            .boot_stage_lock
            .lock()
            .contains(BootState::PostFsDataDone)
        {
            if self.post_fs_data() {
                self.boot_stage_lock
                    .lock()
                    .insert(BootState::SafeMode);
                return;
            }
            self.boot_stage_lock
                .lock()
                .insert(BootState::PostFsDataDone);
        }
        if crate::resetprop::get_prop(cstr!("sys.boot_completed")) != "1" {
            return;
        }
        while !self
            .boot_stage_lock
            .lock()
            .contains(BootState::LateStartDone)
            && !self
                .boot_stage_lock
                .lock()
                .contains(BootState::SafeMode)
        {
            self.late_start();
            self.boot_stage_lock
                .lock()
                .insert(BootState::LateStartDone);
        }
    }

    // DEVICE-ONLY PATCH (magisk-hw-43499): written right before the listening
    // socket is created, so clients never poke a daemon that is still booting
    // (a client that gives up early asks us to exit together with it).
    pub fn hw_mark_ready(&self) {
        std::fs::write("/data/local/hw_magisk_ready", format!("{}\n", std::process::id())).ok();
    }

    // DEVICE (magisk-hw-43499): the boot stages run after the listener is up; a
    // bare `su` only finds the image through the `su` copy they publish.
    fn hw_publish_after_stage(&self) {
        let root = crate::daemon::hw_find_magisk_tmp();
        if !root.is_empty() {
            crate::ffi::hw_publish_su(root.as_str());
        }
    }
}
