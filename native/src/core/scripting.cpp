#include <algorithm>
#include <csignal>
#include <string>
#include <vector>
#include <sys/wait.h>

#include <consts.hpp>
#include <base.hpp>
#include <core.hpp>

using namespace std;

#define BBEXEC_CMD bbpath(), "sh"

static const char *bbpath() {
    static const string path = string(get_magisk_tmp()) + "/" BBPATH "/busybox";
    return access(path.c_str(), X_OK) == 0 ? path.c_str() : DATABIN "/busybox";
}

// The daemon serializes the two post-fs-data passes. They share a single
// monotonic deadline, including time spent preparing the modules in between.
static timespec pfs_timeout;

static void *reap_script(void *arg) {
    int pid = static_cast<int>(reinterpret_cast<intptr_t>(arg));
    while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR) {}
    return nullptr;
}

// A fork can snapshot Bionic's environment lock while the log thread is
// formatting a timestamp. No other thread survives to release it in the child.
// Build the vector before the first fork, including for detached scripts.
class ScriptEnvironment {
    string search = "PATH=";
    vector<char *> env;

public:
    ScriptEnvironment() {
        const char *path = getenv("PATH");
        if (path && *path) {
            search += path;
            search += ':';
        }
        search += get_magisk_tmp();
        const bool zygisk = MagiskD::Get().zygisk_enabled();
        for (auto **p = environ; *p; ++p) {
            string_view var(*p);
            if (var.starts_with("PATH=") || var.starts_with("ASH_STANDALONE=") ||
                (zygisk && var.starts_with("ZYGISK_ENABLED=")))
                continue;
            env.push_back(*p);
        }
        env.push_back(search.data());
        env.push_back(const_cast<char *>("ASH_STANDALONE=1"));
        if (zygisk)
            env.push_back(const_cast<char *>("ZYGISK_ENABLED=1"));
        env.push_back(nullptr);
    }

    ScriptEnvironment(const ScriptEnvironment &) = delete;
    ScriptEnvironment &operator=(const ScriptEnvironment &) = delete;
    char *const *data() const { return env.data(); }
};

static void run_pfs_script(const char *script) {
    const ScriptEnvironment env;
    char *const *envp = env.data();
    char *args[] = {const_cast<char *>(bbpath()), const_cast<char *>("sh"),
                    const_cast<char *>(script), nullptr};
    sigset_t empty;
    sigemptyset(&empty);

    // The child's write end closes at exec. If startup fails, report errno
    // to the parent instead of logging or running exit handlers in the child.
    int fds[2];
    if (xpipe2(fds, O_CLOEXEC | O_NONBLOCK) < 0)
        return;
    int pid = xfork();
    if (pid == 0) {
        close(fds[0]);
        if (sigprocmask(SIG_SETMASK, &empty, nullptr) == 0)
            execve(args[0], args, envp);
        int error = errno;
        while (write(fds[1], &error, sizeof(error)) < 0 && errno == EINTR) {}
        _exit(127);
    }
    close(fds[1]);
    owned_fd report(fds[0]);
    if (pid < 0)
        return;

    // Wait only for this script. Do not consume the status of a concurrent
    // daemon child. A failed fork must never leave us waiting for a timer.
    int status = 0;
    int delay_us = 500;
    for (;;) {
        int result = waitpid(pid, &status, WNOHANG);
        if (result == pid)
            break;
        if (result < 0 && errno != EINTR) {
            PLOGE("waitpid %d", pid);
            return;
        }
        timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        int64_t left_us = (static_cast<int64_t>(pfs_timeout.tv_sec) - now.tv_sec) * 1000000 +
                          (pfs_timeout.tv_nsec - now.tv_nsec) / 1000;
        if (left_us <= 0) {
            int error = 0;
            auto n = read(report, &error, sizeof(error));
            LOGW("* post-fs-data scripts blocking phase timeout: %s pid=%d (%s)\n",
                 script, pid, n == 0 ? "exec pipe closed" : "exec not confirmed");
            // The timeout releases the boot barrier, not the running script.
            if (new_daemon_thread(reap_script, reinterpret_cast<void *>(static_cast<intptr_t>(pid))))
                LOGW("Cannot schedule reaping of script pid=%d\n", pid);
            return;
        }
        usleep(static_cast<useconds_t>(min<int64_t>(left_us, delay_us)));
        delay_us = min(delay_us * 2, 20000);
    }
    int error = 0;
    if (read(report, &error, sizeof(error)) == static_cast<ssize_t>(sizeof(error))) {
        LOGW("Cannot start post-fs-data script %s: errno=%d\n", script, error);
    } else if (status != 0) {
        LOGW("post-fs-data script %s status=%d\n", script, status);
    }
}

static bool operator>(const timespec &a, const timespec &b) {
    if (a.tv_sec != b.tv_sec)
        return a.tv_sec > b.tv_sec;
    return a.tv_nsec > b.tv_nsec;
}

void exec_script(Utf8CStr script) {
    const ScriptEnvironment env;
    exec_t exec {
        .fork = fork_no_orphan,
        .envp = env.data()
    };
    exec_command_sync(exec, BBEXEC_CMD, script.c_str());
}

static void run_stage_script(const char *script, bool pfs) {
    if (pfs) {
        timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        if (pfs_timeout > now) {
            run_pfs_script(script);
            return;
        }
    }
    // As before, service scripts and any scripts left after the budget run asynchronously.
    const ScriptEnvironment env;
    exec_t exec {
        .fork = fork_dont_care,
        .envp = env.data()
    };
    exec_command(exec, BBEXEC_CMD, script);
}

void exec_common_scripts(Utf8CStr stage) {
    LOGI("* Running %s.d scripts\n", stage.c_str());
    char path[4096];
    char *name = path + sprintf(path, SECURE_DIR "/%s.d", stage.c_str());
    bool pfs = stage == "post-fs-data"sv;
    if (pfs) {
        // Module scripts still have a budget when the common directory is absent.
        clock_gettime(CLOCK_MONOTONIC, &pfs_timeout);
        pfs_timeout.tv_sec += POST_FS_DATA_SCRIPT_MAX_TIME;
    }
    auto dir = xopen_dir(path);
    if (!dir) return;

    *(name++) = '/';
    int dfd = dirfd(dir.get());
    for (dirent *entry; (entry = xreaddir(dir.get()));) {
        if (entry->d_type == DT_REG) {
            if (faccessat(dfd, entry->d_name, X_OK, 0) != 0)
                continue;
            LOGI("%s.d: exec [%s]\n", stage.c_str(), entry->d_name);
            strcpy(name, entry->d_name);
            run_stage_script(path, pfs);
        }
    }
}

static void exec_boot_completed(const rust::Vec<ModuleInfo> &modules) {
    // Do not hold the daemon's boot-stage lock while running module code.
    const ScriptEnvironment env;
    if (fork_dont_care() != 0)
        return;
    timespec deadline{};
    clock_gettime(CLOCK_MONOTONIC, &deadline);
    deadline.tv_sec += 120;
    for (auto &m : modules) {
        string name(m.name);
        string dir = MODULEROOT "/" + name;
        if (access((dir + "/disable").c_str(), F_OK) == 0 ||
            access((dir + "/remove").c_str(), F_OK) == 0 ||
            access((dir + "/boot-completed.sh").c_str(), F_OK) != 0)
            continue;
        timespec limit{};
        clock_gettime(CLOCK_MONOTONIC, &limit);
        if (limit > deadline)
            break;
        limit.tv_sec += 10;
        if (limit > deadline)
            limit = deadline;
        LOGI("%s: exec [boot-completed.sh]\n", name.c_str());
        exec_t exec {
            .pre_exec = [] { setpgid(0, 0); },
            .envp = env.data()
        };
        int pid = exec_command(exec, BBEXEC_CMD, (dir + "/boot-completed.sh").c_str());
        if (pid < 0)
            continue;
        setpgid(pid, pid);
        int status = 0;
        for (;;) {
            int result = waitpid(pid, &status, WNOHANG);
            if (result == pid || (result < 0 && errno != EINTR))
                break;
            timespec now{};
            clock_gettime(CLOCK_MONOTONIC, &now);
            if (now > limit) {
                LOGW("%s: boot-completed.sh timed out\n", name.c_str());
                kill(-pid, SIGKILL);
                kill(pid, SIGKILL);
                while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
                break;
            }
            usleep(10000);
        }
        LOGI("%s: boot-completed.sh status=%d\n", name.c_str(), status);
    }
    _exit(0);
}

void exec_module_scripts(Utf8CStr stage, const rust::Vec<ModuleInfo> &module_list) {
    LOGI("* Running module %s scripts\n", stage.c_str());
    if (module_list.empty())
        return;
    if (stage == "boot-completed") {
        exec_boot_completed(module_list);
        return;
    }

    bool pfs = stage == "post-fs-data";

    char path[4096];
    for (auto &m : module_list) {
        sprintf(path, MODULEROOT "/%.*s/%s.sh", (int) m.name.size(), m.name.data(), stage.c_str());
        if (access(path, F_OK) == -1)
            continue;
        LOGI("%.*s: exec [%s.sh]\n", (int) m.name.size(), m.name.data(), stage.c_str());
        run_stage_script(path, pfs);
    }
}

constexpr char install_script[] = R"EOF(
APK=%s
log -t Magisk "pm_install: $APK"
log -t Magisk "pm_install: $(pm install -g -r $APK 2>&1)"
appops set %s REQUEST_INSTALL_PACKAGES allow
rm -f $APK
)EOF";

void install_apk(Utf8CStr apk) {
    setfilecon(apk.c_str(), MAGISK_FILE_CON);
    char cmds[sizeof(install_script) + 4096];
    ssprintf(cmds, sizeof(cmds), install_script, apk.c_str(), JAVA_PACKAGE_NAME);
    exec_command_async("/system/bin/sh", "-c", cmds);
}

constexpr char uninstall_script[] = R"EOF(
PKG=%s
log -t Magisk "pm_uninstall: $PKG"
log -t Magisk "pm_uninstall: $(pm uninstall $PKG 2>&1)"
)EOF";

void uninstall_pkg(Utf8CStr pkg) {
    char cmds[sizeof(uninstall_script) + 256];
    ssprintf(cmds, sizeof(cmds), uninstall_script, pkg.c_str());
    exec_command_async("/system/bin/sh", "-c", cmds);
}

constexpr char clear_script[] = R"EOF(
PKG=%s
USER=%d
log -t Magisk "pm_clear: $PKG (user=$USER)"
log -t Magisk "pm_clear: $(pm clear --user $USER $PKG 2>&1)"
)EOF";

void clear_pkg(const char *pkg, int user_id) {
    char cmds[sizeof(clear_script) + 288];
    ssprintf(cmds, sizeof(cmds), clear_script, pkg, user_id);
    exec_command_async("/system/bin/sh", "-c", cmds);
}

[[noreturn]] __printflike(2, 3)
static void abort(FILE *fp, const char *fmt, ...) {
    va_list valist;
    va_start(valist, fmt);
    vfprintf(fp, fmt, valist);
    fprintf(fp, "\n\n");
    va_end(valist);
    exit(1);
}

constexpr char install_module_script[] = R"EOF(
. /data/adb/magisk/util_functions.sh
install_module
)EOF";

void install_module(Utf8CStr file) {
    if (getuid() != 0)
        abort(stderr, "Run this command with root");
    if (access(DATABIN, F_OK) ||
        access(bbpath(), X_OK) ||
        access(DATABIN "/util_functions.sh", F_OK))
        abort(stderr, "Incomplete Magisk install");
    if (access(file.c_str(), F_OK))
        abort(stderr, "'%s' does not exist", file.c_str());

    char *zip = realpath(file.c_str(), nullptr);
    setenv("OUTFD", "1", 1);
    setenv("ZIPFILE", zip, 1);
    setenv("ASH_STANDALONE", "1", 1);
    setenv("MAGISKTMP", get_magisk_tmp(), 0);
    free(zip);

    int fd = xopen("/dev/null", O_RDONLY);
    xdup2(fd, STDERR_FILENO);
    close(fd);

    const char *argv[] = { BBEXEC_CMD, "-c", install_module_script, nullptr };
    execve(argv[0], (char **) argv, environ);
    abort(stdout, "Failed to execute BusyBox shell");
}
