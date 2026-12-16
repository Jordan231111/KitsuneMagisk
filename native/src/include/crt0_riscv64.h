#pragma once

// The pinned crt0 headers provide rt_sigaction but no RISC-V sigaction
// wrapper. The kernel expects the size of its own signal mask. Keep this
// local to static RISC-V C builds, including when APP_ABI lists other ABIs.
#if defined(__riscv) && __riscv_xlen == 64
#define sys_sigaction(sig, action, previous) \
    sys_rt_sigaction((sig), (action), (previous), sizeof(struct kernel_sigset_t))
#endif
