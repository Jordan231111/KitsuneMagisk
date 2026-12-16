#include <sys/random.h>
#include <sys/syscall.h>
#include <unistd.h>

// crt0 provides syscall and errno handling, but no bionic getrandom symbol.
ssize_t getrandom(void *buffer, size_t length, unsigned int flags) {
    return syscall(SYS_getrandom, buffer, length, flags);
}
