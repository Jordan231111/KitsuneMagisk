"""Bounded startup on ordinary processes, without a privileged Android guest."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

SUPPORT = r'''
#include <algorithm>
#include <cassert>
#include <cerrno>
#include <csignal>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <pthread.h>
#include <string>
#include <string_view>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <vector>

using namespace std;
extern char **environ;
struct owned_fd {
    int fd;
    owned_fd(int n) : fd(n) {}
    operator int() const { return fd; }
    ~owned_fd() { close(fd); }
};
struct MagiskD {
    static MagiskD Get() { return {}; }
    bool zygisk_enabled() const { return true; }
};
static const char *get_magisk_tmp() { return "/fixture"; }
static const char *shell_path = "/bin/sh";
static const char *bbpath() { return shell_path; }
static string diagnostic;
static void LOGW(const char *fmt, ...) {
    char msg[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(msg, sizeof(msg), fmt, args);
    va_end(args);
    diagnostic = msg;
}
#define PLOGE LOGW

static int xpipe2(int fds[2], int flags) {
    assert(flags == (O_CLOEXEC | O_NONBLOCK));
    if (pipe(fds) < 0) return -1;
    for (int i = 0; i < 2; ++i) {
        assert(fcntl(fds[i], F_SETFD, FD_CLOEXEC) == 0);
        assert(fcntl(fds[i], F_SETFL, O_NONBLOCK) == 0);
    }
    return 0;
}
static bool fail_fork, hold_child, interrupt_wait;
static pid_t launched;
static int gate[2];
static int waits, reapers;
static pthread_t reaper;
static int xfork() {
    if (fail_fork) { errno = EAGAIN; return -1; }
    int child = fork();
    assert(child >= 0);
    if (child == 0 && hold_child) {
        char c;
        if (read(gate[0], &c, 1) != 1) _exit(93);
    }
    launched = child;
    return child;
}
static int new_daemon_thread(void *(*job)(void *), void *arg) {
    ++reapers;
    return pthread_create(&reaper, nullptr, job, arg);
}
static int observed_wait(pid_t child, int *status, int flags) {
    assert(child > 0 && child == launched);
    ++waits;
    if (interrupt_wait) {
        interrupt_wait = false;
        errno = EINTR;
        return -1;
    }
    return waitpid(child, status, flags);
}
#define waitpid observed_wait
'''

CHECKS = r'''
#undef waitpid
static void deadline(long milliseconds) {
    assert(clock_gettime(CLOCK_MONOTONIC, &pfs_timeout) == 0);
    pfs_timeout.tv_sec += milliseconds / 1000;
    pfs_timeout.tv_nsec += milliseconds % 1000 * 1000000;
    pfs_timeout.tv_sec += pfs_timeout.tv_nsec / 1000000000;
    pfs_timeout.tv_nsec %= 1000000000;
}

int main() {
    // A creation failure has no child to wait for, even with budget left.
    deadline(35000);
    fail_fork = true;
    run_pfs_script("not-started");
    assert(waits == 0 && reapers == 0);
    fail_fork = false;

    // Never reap an unrelated child, and preserve the script environment
    // without changing the daemon or dropping a second script after EINTR.
    int other = fork();
    if (other == 0) _exit(42);
    assert(other > 0);
    setenv("ASH_STANDALONE", "parent", 1);
    setenv("ZYGISK_ENABLED", "parent", 1);
    setenv("PATH", "/bin", 1);
    interrupt_wait = true;
    run_pfs_script("first");
    assert(!interrupt_wait && reapers == 0 && diagnostic.empty());
    assert(strcmp(getenv("PATH"), "/bin") == 0);
    assert(strcmp(getenv("ASH_STANDALONE"), "parent") == 0);
    assert(strcmp(getenv("ZYGISK_ENABLED"), "parent") == 0);
    int status;
    assert(waitpid(other, &status, 0) == other && WEXITSTATUS(status) == 42);

    // Failure to execute the interpreter and a stall before exec are different.
    shell_path = "/fixture/absent";
    run_pfs_script("unavailable");
    assert(diagnostic.find("errno=" + to_string(ENOENT)) != string::npos);
    assert(!reapers);
    shell_path = "/bin/sh";
    assert(pipe(gate) == 0);
    hold_child = true;
    deadline(120);
    run_pfs_script("resumed");
    assert(reapers == 1 && diagnostic.find("exec not confirmed") != string::npos);
    assert(write(gate[1], "x", 1) == 1);
    assert(pthread_join(reaper, nullptr) == 0);
    assert(waitpid(launched, &status, WNOHANG) == -1 && errno == ECHILD);
    close(gate[0]);
    close(gate[1]);

    // A slow script that did reach exec may finish later. Its wait status
    // must be reaped without retrying the script or extending the deadline.
    hold_child = false;
    assert(mkfifo("finish", 0600) == 0);
    deadline(700);
    run_pfs_script("slow");
    assert(reapers == 2 && diagnostic.find("exec pipe closed") != string::npos);
    int writer = open("finish", O_WRONLY);
    assert(writer >= 0 && write(writer, "x\n", 2) == 2);
    close(writer);
    assert(pthread_join(reaper, nullptr) == 0);
    assert(waitpid(launched, &status, WNOHANG) == -1 && errno == ECHILD);
}
'''

# The first two lines set up the same situation as an open, inherited daemon
# connection. Keeping the duplicate alive must not delay the caller's EOF.
SOCKET = r'''
use std::io::{Read, ErrorKind};
use std::net::Shutdown;
use std::os::unix::net::UnixStream;
trait Checked { fn log_ok(self); }
impl Checked for std::io::Result<()> {
    fn log_ok(self) { self.unwrap() }
}
fn main() {
    let (client, mut peer) = UnixStream::pair().unwrap();
    let inherited = client.try_clone().unwrap();
    peer.set_nonblocking(true).unwrap();
    let mut buf = [0u8];
    assert_eq!(peer.read(&mut buf).unwrap_err().kind(), ErrorKind::WouldBlock);
    STAGE_COMPLETION
    drop(client);
    assert_eq!(peer.read(&mut buf).unwrap(), 0);
    drop(inherited);
}
'''


class BootScriptTest(unittest.TestCase):
    def test_script_launches_never_edit_the_environment_after_fork(self):
        source = (ROOT / "native/src/core/scripting.cpp").read_text()
        base = (ROOT / "native/src/base/base.cpp").read_text()
        header = (ROOT / "native/src/base/include/base.hpp").read_text()
        # Run the real command launcher. Only replace the orphan policy with
        # a waitable child, so a failed detached launch is visible to this test.
        support = SUPPORT + r'''
#undef waitpid
#include <array>
using Utf8CStr = string;
#define BBEXEC_CMD bbpath(), "sh"
#define fork_dont_care xfork
#define fork_no_orphan xfork
#define xdup2 dup2
static const pid_t daemon_pid = getpid();
static const char *checked_getenv(const char *key) {
    if (getpid() != daemon_pid) _exit(81);
    return getenv(key);
}
static int checked_setenv(const char *key, const char *value, int replace) {
    if (getpid() != daemon_pid) _exit(82);
    return setenv(key, value, replace);
}
#define getenv checked_getenv
#define setenv checked_setenv
'''
        command = header[header.index("struct exec_t {"):header.index("void exec_command_async(Args")].rsplit("template", 1)[0]
        command += base[base.index("int exec_command(exec_t &exec) {"):base.index("int new_daemon_thread(")]
        script = source[source.index("static timespec pfs_timeout;"):source.index("void exec_common_scripts(")]
        checks = r'''
int main() {
    setenv("PATH", "/bin", 1);
    setenv("ASH_STANDALONE", "parent", 1);
    setenv("ZYGISK_ENABLED", "parent", 1);
    exec_script("synchronous");
    for (bool expired : {false, true}) {
        // The zero deadline sends the last post-fs-data script down the late path.
        run_stage_script(expired ? "late" : "service", expired);
        int status = 0;
        assert(launched > 0 && waitpid(launched, &status, 0) == launched && status == 0);
    }
    exec_t ordinary;
    assert(exec_command_sync(ordinary, BBEXEC_CMD, "ordinary") == 0);
}
'''
        with tempfile.TemporaryDirectory(prefix="boot-environment-") as temp:
            directory = Path(temp)
            (directory / "test.cpp").write_text(support + command + script + checks)
            (directory / "sh").write_text(
                'expected=1:1:/bin:/fixture\n'
                'if test "$1" = ordinary; then expected=parent:parent:/bin; fi\n'
                'test "$ASH_STANDALONE:$ZYGISK_ENABLED:$PATH" = "$expected" || exit 12\n'
                'printf "%s\\n" "$1" >> observed\n')
            subprocess.run(["c++", "-std=gnu++20", "-pthread", "test.cpp", "-o", "runner"],
                           cwd=temp, check=True, timeout=60)
            subprocess.run(["./runner"], cwd=temp, check=True, timeout=12)
            self.assertEqual((directory / "observed").read_text().splitlines(),
                             ["synchronous", "service", "late", "ordinary"])

    def test_spawn_failure_wait_and_deadline(self):
        source = (ROOT / "native/src/core/scripting.cpp").read_text()
        runner = source[source.index("static timespec pfs_timeout;"):
                        source.index("static bool operator>")]
        with tempfile.TemporaryDirectory(prefix="boot-script-") as temp:
            directory = Path(temp)
            (directory / "test.cpp").write_text(SUPPORT + runner + CHECKS)
            # /bin/sh receives the same argv as the Android applet. The local
            # file called sh is the interpreter fixture, and $1 is the script.
            (directory / "sh").write_text(
                'test "$ASH_STANDALONE:$ZYGISK_ENABLED:$PATH" = 1:1:/bin:/fixture || exit 12\n'
                'if test "$1" = slow; then read -r _ < finish || exit 13; fi\n'
                'printf "%s\\n" "$1" >> observed\n')
            subprocess.run(["c++", "-std=gnu++20", "-pthread", "test.cpp", "-o", "runner"],
                           cwd=temp, check=True, timeout=60)
            subprocess.run(["./runner"], cwd=temp, check=True, timeout=12)
            self.assertEqual((directory / "observed").read_text().splitlines(), ["first", "resumed", "slow"])

    @unittest.skipUnless(sys.platform.startswith(("linux", "darwin")), "Needs a Unix Rust target")
    def test_boot_completion_is_independent_of_worker_descriptors(self):
        source = (ROOT / "native/src/core/bootstages.rs").read_text()
        branch = source.split("RequestCode::POST_FS_DATA", 1)[1].split("RequestCode::LATE_START", 1)[0]
        completion = branch.split("state.insert(BootState::PostFsDataDone);", 1)[1].rsplit("}", 1)[0]
        with tempfile.TemporaryDirectory(prefix="boot-socket-") as temp:
            file = Path(temp) / "socket.rs"
            file.write_text(SOCKET.replace("STAGE_COMPLETION", completion))
            subprocess.run(["rustc", "--edition=2024", "socket.rs", "-o", "check"],
                           cwd=temp, check=True, timeout=60)
            subprocess.run(["./check"], cwd=temp, check=True, timeout=5)
