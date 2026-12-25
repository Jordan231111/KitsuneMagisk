# SDK native boot controls

These are test-image exceptions, not device support claims. The native crash gate still rejects
Magisk, root-service, app and zygote crashes, unknown images or signatures, and failures first
recorded after the functional tests started.

On 2026-09-10, unmodified SDK images were booted on disposable hosted runners with emulator
37.2.8.0. No Magisk APK, native library or patched image was installed in the controls.
[Initial controls](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/34428832519),
[three-reboot controls](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/34429304579), and
[additional controls](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/34430157868)
recorded the complete stock boot/crash logs and boot identities. The API 25 follow-up also used
[the rooted lane's kernel launch options with an unmodified ramdisk](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/34430966199).
An [API 24 x86 control](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/34445831805)
completed a stock cold boot and eight reboots without reproducing its rooted-lane failure.

| SDK image | Observed stock failure |
|---|---|
| API 24, x86_64, Android 7.0 `NYC/4174735` | The 32-bit media extractor aborts in `libminijail::log_sigsys_handler` because its startup path calls `nanosleep`, which its seccomp policy denies. Reproduced on two stock reboots. |
| API 24, x86, the same Android 7.0 build | The rooted lane recorded that same 32-bit `mediaextractor`/`libminijail` failure and explicit denied `nanosleep`. Classification with the reproduced x86_64 image failure is an inference from the same mechanism; the separate x86 stock samples above did not reproduce it. |
| API 25, x86_64, Android 7.1.1 `NYC/4931657` | The rooted lane recorded the same explicit denied `nanosleep` and `libminijail` handler signature. It was not reproduced in the stock samples; classification as the same platform defect is an inference from that identical failure mechanism, not a claimed stock reproduction on this version. |
| API 28, x86_64, Android 9 `PSR1.180720.012/4923214` | SurfaceFlinger aborts on an unchecked HIDL `DEAD_OBJECT` result from `Hwc2::impl::Composer::getActiveConfig`. Reproduced during a stock cold boot. |
| API 28, x86, the same Android 9 build | The same SurfaceFlinger/HWC failure was reproduced on a stock reboot. |

For these signatures, acceptance requires the exact SDK fingerprint, process and crash signature;
the same timestamped crash must already be present in the log captured before the app tests. The
media-extractor case additionally requires its matching PID's explicit `blocked syscall: nanosleep`
message. The corresponding Binder service must be available after the tests. A new or unrecovered
failure still fails the lane. No device policy, seccomp rule, framework binary or crash log is
modified to obtain a pass.

PR15 repeated four unmodified cold boots per Android 9 ABI in the
[2026-10-17 control run](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/39003612501).
The x86_64 fourth boot reproduced the existing `Composer::getActiveConfig` signature; the four
x86 samples did not crash. Both rooted debug/release lanes then passed the unchanged crash gate.
The run retains stock ramdisk hashes, boot IDs, properties and complete boot/crash logs in its
`device-28--x86_64` and `device-28-x86` artifacts. Other earlier rooted-lane HWC failures in
`Composer::Composer` and `Composer::getColorModes` were not reproduced by these controls and
remain failures rather than new exceptions.

The separate emulator modem failure was fixed in the harness. The emulator derives its modem
profile directory from the selected ramdisk directory; placing a patched ramdisk elsewhere lost
its SDK companion data. Patched images now live in an owned temporary directory with a link to
that SDK data. The SDK inputs remain unchanged. The lookup is visible in the
[AOSP emulator source](https://android.googlesource.com/platform/external/qemu/+/emu-master-dev/android-qemu2-glue/main.cpp).

## Android 10 x86 graphics startup on build 7663313

[First](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51794371316/job/160128176162),
[second](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51797943317/job/160140679011)
and [third](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51801147361/job/160150520139)
failures had the same sequence. Zygote started loading graphics before
the Ranchu boot action. The table uses the earliest host GPU probe in that
PID and the start of the vendor boot action in the guest log clock.

| Preload PID | EGL probe | Ranchu boot | Lead |
|---|---|---|---:|
| 1778 | 14:05:33.711 | 14:05:33.848 | 137 ms |
| 1774 | 14:37:12.494 | 14:37:12.687 | 193 ms |
| 1777 | 14:59:53.924 | 14:59:54.014 | 90 ms |

On this image, `/vendor/etc/init/hw/init.ranchu.rc` lines 50–55 set
`ro.hardware.egl=emulation` and `ro.zygote.disable_gl_preload=1` during
boot. [Zygote](https://android.googlesource.com/platform/frameworks/base/+/android-10.0.0_r47/core/java/com/android/internal/os/ZygoteInit.java)
checks the latter before preloading. Without a matching driver suffix, the
[Android 10 loader](https://android.googlesource.com/platform/frameworks/native/+/android-10.0.0_r47/opengl/libs/EGL/Loader.cpp)
can select the first file for each library prefix independently. All three
failed preloads selected SwiftShader EGL and GLESv1 with emulated GLESv2.

[Matching the three ELF build IDs](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51822078001)
confirmed the fault. After binding a context, Android's
[egl_context_t](https://android.googlesource.com/platform/frameworks/native/+/android-10.0.0_r47/opengl/libs/EGL/egl_object.cpp)
calls `glGetString(GL_EXTENSIONS)`. The [emulated GLESv2 implementation](https://android.googlesource.com/device/generic/goldfish-opengl/+/android-10.0.0_r47/system/GLESv2/gl2.cpp)
expects a thread-local host connection. SwiftShader EGL leaves it null.
At `HostConnection::gl2Encoder()+42` the instruction reads offset 16
through that null pointer. The tombstones report address `0x10`.

A [non-root comparison on the stock image](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51822466043)
enumerated the actual directory and bound a small off-screen context.
The fallback reproduced the mixed set and null connection. The probe
stopped before the invalid lookup. Both matched sets returned extensions.
[Six normal stock boots](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51801738879)
had empty crash buffers. These tests identify the driver incompatibility
and timing window. They do not isolate which host scheduling event first
put Zygote ahead of Ranchu.

Inspect `preload_drivers` in each API 29 graphics report.
`egl_gles2_mismatch` is null for incomplete pairs. Compare only entries
from the same boot and preload PID. No crash exception is granted.
