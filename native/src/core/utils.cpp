#include <csignal>
#include <dirent.h>
#include <cstdio>
#include <libgen.h>
#include <sys/mount.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <sys/prctl.h>
#include <syscall.h>
#include <sched.h>
#include <linux/input.h>
#include <map>

#include <consts.hpp>
#include <base.hpp>
#include <core.hpp>

using namespace std;

bool read_string(int fd, std::string &str) {
    str.clear();
    int len = read_int(fd);
    str.resize(len);
    return xxread(fd, str.data(), len) == len;
}

string read_string(int fd) {
    string str;
    read_string(fd, str);
    return str;
}

void write_string(int fd, string_view str) {
    if (fd < 0) return;
    write_int(fd, str.size());
    xwrite(fd, str.data(), str.size());
}

// DEVICE-ONLY PATCH (magisk-hw-43499): the WLZ-AN00 boot chain never brings
// back /sbin, so upstream resolves the tmpfs to "" and every state path
// collapses into a relative name. Honor MAGISKTMP instead, and return it
// verbatim: the caller stages INTLROOT inside it, so the directory must not
// already end with ".magisk".
// DEVICE-ONLY PATCH (magisk-hw-43499): clients started from PATH inherit no
// MAGISKTMP, so look for a running daemon whose binary lives in an image dir.
std::string hw_magisk_tmp_of(int pid) {
    std::string link = "/proc/" + std::to_string(pid) + "/exe";
    char exe[256];
    ssize_t n = readlink(link.c_str(), exe, sizeof(exe) - 1);
    if (n <= 0) return {};
    exe[n] = '\0';
    std::string path(exe);
    auto suffix = path.rfind("/magisk");
    if (suffix == std::string::npos) return {};
    std::string root = path.substr(0, suffix);
    if (root.empty() || root[0] != '/') return {};
    std::string socket = root + std::string(MAIN_SOCKET);
    if (access(socket.c_str(), F_OK) != 0) return {};
    return root;
}

// DEVICE-ONLY PATCH (magisk-hw-43499): the image location is published by the
// daemon (see hw_discover_magisk_tmp below), never probed per client.
const char *hw_discover_magisk_tmp_cached();

const char *get_magisk_tmp() {
    static const char *path = nullptr;
    if (path == nullptr) {
        if (access("/debug_ramdisk/.magisk", F_OK) == 0) {
            path = "/debug_ramdisk";
        } else if (access("/sbin/.magisk", F_OK) == 0) {
            path = "/sbin";
        } else if (const char *custom = getenv("MAGISKTMP"); custom != nullptr && custom[0] != '\0') {
            path = custom;
        } else {
            // DEVICE (magisk-hw-43499): nothing on PATH hands a client the
            // image, so read the location the daemon publishes.
            path = hw_discover_magisk_tmp_cached();
        }
    }
    return path;
}

// DEVICE (magisk-hw-43499): resolve as much of `path` as exists.
static std::string realpath_allow_missing(const std::string &path) {
    char rp[PATH_MAX];
    if (realpath(path.c_str(), rp) != nullptr) return rp;
    auto slash = path.rfind('/');
    if (slash == std::string::npos || slash == 0) return path;
    std::string parent = realpath_allow_missing(path.substr(0, slash));
    return parent + path.substr(slash);
}

static bool hw_discover_magisk_tmp_impl(char *buf, size_t len) {
    // DEVICE (magisk-hw-43499): a plain `su` cannot inspect other processes
    // (procfs refuses /proc/<pid>/exe and /proc/<pid>/cwd), so the daemon
    // publishes its image in a /dev node every domain may read.
    std::string found;
    if (const char *env = getenv("MAGISKTMP"); env != nullptr && env[0] == '/') {
        found = env;
    } else {
        static const char *devs[] = { "/dev/dtag", "/dev/wakeup_gpio", "/dev/.hwroot_dev/dir" };
        for (const char *dev : devs) {
            int fd = open(dev, O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            char rbuf[512];
            ssize_t n = read(fd, rbuf, sizeof(rbuf) - 1);
            close(fd);
            if (n <= 0) continue;
            rbuf[n] = '\0';
            size_t l = (size_t) n;
            while (l > 0 && (rbuf[l - 1] == '\n' || rbuf[l - 1] == '\r' || rbuf[l - 1] == '\0'))
                rbuf[--l] = '\0';
            if (l > 0 && rbuf[0] == '/') {
                found.assign(rbuf, l);
                break;
            }
        }
    }
    // The hint may name the image (`<image>`) or its state dir (`<image>/.magisk`);
    // MAGISKTMP is the image, and MAIN_SOCKET already carries `.magisk`.
    const std::string suffix = "/.magisk";
    std::string socket = std::string(MAIN_SOCKET);
    if (found.size() > suffix.size()
        && found.find(suffix, found.size() - suffix.size()) != std::string::npos) {
        found.erase(found.size() - suffix.size());
    } else if (access((found + socket).c_str(), F_OK) != 0) {
        auto slash = found.rfind('/');
        std::string parent = slash != std::string::npos && slash > 0 ? found.substr(0, slash) : found;
        if (access((parent + socket).c_str(), F_OK) == 0) found = parent;
    }
    if (!found.empty()) found = realpath_allow_missing(found);
    if (found.empty() || found.size() + 1 > len) return false;
    memcpy(buf, found.c_str(), found.size() + 1);
    return true;
}

bool hw_discover_magisk_tmp(char *buf, size_t len) {
    return hw_discover_magisk_tmp_impl(buf, len);
}

// DEVICE (magisk-hw-43499): MAGISKTMP is a const char* handed straight to
// Utf8CStr, so the resolved image has to outlive every later call.
const char *hw_discover_magisk_tmp_cached() {
    static char cached[160];
    static bool done = false;
    if (!done) {
        done = true;
        if (!hw_discover_magisk_tmp_impl(cached, sizeof(cached))) cached[0] = '\0';
    }
    return cached;
}

// DEVICE-ONLY PATCH (magisk-hw-43499): the tmpfs image keeps a private `su`
// copy in a 0700 directory, which the kernel refuses to execute. Publish the
// same file at a world-readable path so `su` on PATH can be started.
void hw_publish_su(::rust::Str tmp) {
    if (tmp.empty()) return;
    // `tmp` is already the image directory (it ends in `.magisk`).
    std::string image(tmp.data(), tmp.size());
    // Called from the boot stages, where the image directory is handed in
    // without the `.magisk` suffix.
    if (image.size() < 7 || image.compare(image.size() - 7, 7, "/.magisk") != 0)
        image += "/.magisk";
    std::string src = image + "/bin/su";
    if (access(src.c_str(), F_OK) != 0) return;
    // `magisk --daemon` is commonly started with its working directory inside
    // the image; a deleted cwd turns every relative probe below into ENOTDIR,
    // so anchor it somewhere that always exists.
    if (chdir("/dev") != 0) {
    }
    // A hard link shares the inode, and with it the label; SELinux decides on
    // the inode, so a copy is the only way to give the client entry its own.
    {
        struct stat sl{}, dl{};
        std::string alt = image + "/alt/su";
        if (stat(src.c_str(), &sl) == 0 && stat(alt.c_str(), &dl) == 0
            && sl.st_dev == dl.st_dev && sl.st_ino == dl.st_ino) {
            unlink(alt.c_str());
        }
    }
    std::string dir = image + "/alt";
    // The image sits in a temporary directory; make the runtime tree it owns
    // carry the same label, otherwise SELinux judges the `su` copy by the
    // unlabeled default context and apps cannot execute it (enforcing mode).
    {
        std::string parent = image.substr(0, image.size() - 7);
        std::string label;
        FILE *pout = popen((std::string("ls -Zd ") + parent + " 2>/dev/null").c_str(), "r");
        if (pout != nullptr) {
            char line[256];
            if (fgets(line, sizeof(line), pout) != nullptr) {
                std::string s(line);
                auto sp = s.find(' ');
                if (sp != std::string::npos) label = s.substr(0, sp);
            }
            pclose(pout);
        }
        if (!label.empty()) {
            const char *children[] = {"/.magisk", "/.magisk/bin", "/.magisk/alt", "/bin"};
            for (const char *c : children) {
                std::string cmd = "chcon " + label + " " + parent + c + " 2>/dev/null";
                if (system(cmd.c_str()) != 0) {
                }
            }
        }
    }
    mkdir(dir.c_str(), 0755);
    chown(dir.c_str(), 0, 0);
    chmod(dir.c_str(), 0755);
    std::string dst = dir + "/su";
    if (access(dst.c_str(), X_OK) != 0 || access(dst.c_str(), R_OK) != 0) {
        std::string cmd = "cp -f " + src + " " + dst;
        if (system(cmd.c_str()) != 0) {
        }
        chmod(dst.c_str(), 0755);
    }
    chmod(image.c_str(), 0755);
    chmod(dir.c_str(), 0755);
}


void unlock_blocks() {
    int fd, dev, OFF = 0;

    auto dir = xopen_dir("/dev/block");
    if (!dir)
        return;
    dev = dirfd(dir.get());

    for (dirent *entry; (entry = readdir(dir.get()));) {
        if (entry->d_type == DT_BLK) {
            if ((fd = openat(dev, entry->d_name, O_RDONLY | O_CLOEXEC)) < 0)
                continue;
            if (ioctl(fd, BLKROSET, &OFF) < 0)
                PLOGE("unlock %s", entry->d_name);
            close(fd);
        }
    }
}

#define test_bit(bit, array) (array[bit / 8] & (1 << (bit % 8)))

bool check_key_combo() {
    uint8_t bitmask[(KEY_MAX + 1) / 8];
    vector<owned_fd> events;
    constexpr char name[] = "/dev/.ev";

    // First collect candidate events that accepts volume down
    for (int minor = 64; minor < 96; ++minor) {
        if (xmknod(name, S_IFCHR | 0444, makedev(13, minor)))
            continue;
        int fd = open(name, O_RDONLY | O_CLOEXEC);
        unlink(name);
        if (fd < 0)
            continue;
        memset(bitmask, 0, sizeof(bitmask));
        ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(bitmask)), bitmask);
        if (test_bit(KEY_VOLUMEDOWN, bitmask))
            events.emplace_back(fd);
        else
            close(fd);
    }
    if (events.empty())
        return false;

    // Check if volume down key is held continuously for more than 3 seconds
    for (int i = 0; i < 300; ++i) {
        bool pressed = false;
        for (int fd : events) {
            memset(bitmask, 0, sizeof(bitmask));
            ioctl(fd, EVIOCGKEY(sizeof(bitmask)), bitmask);
            if (test_bit(KEY_VOLUMEDOWN, bitmask)) {
                pressed = true;
                break;
            }
        }
        if (!pressed)
            return false;
        // Check every 10ms
        usleep(10000);
    }
    LOGD("KEY_VOLUMEDOWN detected: enter safe mode\n");
    return true;
}

int fork_dont_care() {
    if (int pid = xfork()) {
        waitpid(pid, nullptr, 0);
        return pid;
    } else if (xfork()) {
        exit(0);
    }
    return 0;
}

int fork_no_orphan() {
    int pid = xfork();
    if (pid)
        return pid;
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    if (getppid() == 1)
        exit(1);
    return 0;
}

int new_daemon_thread(thread_entry entry, void *arg) {
    pthread_t thread;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    errno = pthread_create(&thread, &attr, entry, arg);
    if (errno) {
        PLOGE("pthread_create");
    }
    return errno;
}

static char *argv0;
static size_t name_len;
void init_argv0(int argc, char **argv) {
    argv0 = argv[0];
    name_len = (argv[argc - 1] - argv[0]) + strlen(argv[argc - 1]) + 1;
}

void set_nice_name(Utf8CStr name) {
    memset(argv0, 0, name_len);
    strscpy(argv0, name.c_str(), name_len);
    prctl(PR_SET_NAME, name.c_str());
}

// DEVICE-ONLY PATCH (magisk-hw-43499): MagiskSU probes whether the client is
// able to reach the magisk tmpfs before it decides to touch its namespace.
int hw_mnt_ns_can_see(int pid, Utf8CStr path) {
    int fd = syscall(__NR_pidfd_open, pid, 0);
    if (fd < 0) return -1;
    int saved = open("/proc/self/ns/mnt", O_RDONLY | O_CLOEXEC);
    int ok = setns(fd, CLONE_NEWNS);
    close(fd);
    int ret = -1;
    if (ok == 0) ret = access(path.c_str(), F_OK) == 0 ? 1 : 0;
    if (saved >= 0) {
        if (setns(saved, CLONE_NEWNS) < 0) ret = -1;
        close(saved);
    }
    return ret;
}

int switch_mnt_ns(int pid) {
    int ret = -1;
    int fd = syscall(__NR_pidfd_open, pid, 0);
    if (fd > 0) {
        ret = setns(fd, CLONE_NEWNS);
        close(fd);
    }
    if (ret < 0) {
        char mnt[32];
        ssprintf(mnt, sizeof(mnt), "/proc/%d/ns/mnt", pid);
        fd = open(mnt, O_RDONLY);
        if (fd < 0) return 1; // Maybe process died..

        // Switch to its namespace
        ret = xsetns(fd, 0);
        close(fd);
    }
    return ret;
}
