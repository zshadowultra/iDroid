#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds and runs the host-side tests (tests/host) on the device, or on this machine with
# IDROID_TARGET=local (scripts/device.sh). Only there may build/host binaries brought from
# another machine's build be run, where there is no NDK (it has none for arm64 Linux).
#   scripts/test-host.sh [build]    build: only builds (for another machine to run)
set -e
cd "$(dirname "$0")/.."
export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
NDK="${ANDROID_NDK:-$HOME/dev/env/android-sdk/ndk/29.0.14206865}"
CXX="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -1)/clang++"
TARGET="${IDROID_TARGET:-shell}"
case "$TARGET" in
  shell|app|local) ;;
  *) echo "IDROID_TARGET=$TARGET: shell, app or local" >&2; exit 1 ;;
esac
mkdir -p build/host
if [ ! -x "$CXX" ] && { [ "$1" = build ] || [ "$TARGET" != local ]; }; then
  echo "test-host.sh: no NDK ($NDK)" >&2
  exit 1
fi

# Keep the build, push and run lists together. Only link the parts of ikernel the
# test uses. Without an NDK, reuse copied binaries or build the portable tests.
tests=
build_test() {
  name=$1
  shift
  tests="$tests $name"
  out=build/host/$name
  if [ -x "$CXX" ]; then
    compiler=$CXX
    set -- --target=aarch64-linux-android33 -static "$@"
  elif [ -f "$out" ]; then
    return 0
  else
    case "$name" in
      locktest|pathtest|waittest|stattest|proctest|torchtest|iokittest|scalertest|threadinfotest)
        echo "test-host.sh: no NDK ($NDK) and missing $out" >&2
        exit 1 ;;
    esac
    compiler=${CXX_HOST:-c++}
  fi
  if [ "$name" = vulkanadapttest ]; then
    if [ -x "$CXX" ]; then compiler="$(dirname "$CXX")/clang"; else compiler=${CC_HOST:-cc}; fi
    "$compiler" -std=gnu11 -O2 -pthread "tests/host/$name.c" "$@" -o "$out"
    return
  fi
  "$compiler" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    "tests/host/$name.cpp" "$@" -o "$out"
}

path_sources="kernel/path.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/shm.cpp kernel/counter.cpp"
build_test machotest
build_test aiotest kernel/aio.cpp kernel/bsd_aio.cpp kernel/darwin.cpp $path_sources
build_test pathtest kernel/darwin.cpp $path_sources
build_test fdtest kernel/bsd_fd.cpp kernel/darwin.cpp $path_sources
build_test iotest kernel/bsd_io.cpp kernel/darwin.cpp $path_sources
build_test waittest kernel/shm.cpp kernel/counter.cpp

# Extend each isolated test's existing doubles for the merged kernel interfaces.
# Compile them as separate translation units only in the corresponding test.
build_test socktest kernel/bsd_net.cpp kernel/shm.cpp kernel/counter.cpp kernel/darwin.cpp -x c++ - <<'CPP'
#include "kernel/kevent.h"
namespace idroid::kevent {
void socket_listening(int fd) { socket_ready(fd); }
}
CPP
build_test stattest kernel/darwin.cpp $path_sources
build_test xattrtest kernel/darwin.cpp $path_sources
build_test keventtest kernel/kevent.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp \
  kernel/bsd_net.cpp kernel/bsd_if.cpp -x c++ - <<'CPP'
#include "kernel/ipc.h"
namespace idroid::ipc {
void set_ready_batch_hook(ReadyBatchHook) {}
uint64_t receive_into(uint32_t, uint64_t, uint64_t, uint32_t, uint32_t*, uint32_t*, bool*) {
  return MACH_RCV_TIMED_OUT;  // keventtest has no Mach messages (peek returns false).
}
}
CPP
build_test torchtest kernel/diagnostics/b1p_shared.cpp -Wl,-z,separate-code kernel/torch.cpp kernel/hostlink.cpp kernel/shm.cpp kernel/counter.cpp
build_test signtest
build_test proctest kernel/diagnostics/b1p_shared.cpp kernel/proc.cpp kernel/commpage.cpp kernel/fileport.cpp kernel/aio.cpp \
  kernel/torch.cpp kernel/bsd_net.cpp kernel/bsd_if.cpp $path_sources -x c++ - <<'CPP'
#include "kernel/hostlink.h"
#include "kernel/ipc.h"
#include "kernel/kevent.h"
#include "kernel/signals.h"
namespace idroid {
// No guest thread, panel, or network watch in the process-table test.
bool guest_sigchld_autoreap() { return false; }
bool guest_signal_has_pending(ThreadHost*) { return false; }
void guest_signals_on_fork(ThreadHost*) {}
void hostlink::torch_before_fork() {}
void hostlink::torch_after_fork(bool) {}
bool kevent::watch_network(int) { return false; }
void ipc::task_destroy(int, int32_t) {}
}
CPP
build_test fileporttest -Wl,-z,separate-code kernel/fileport.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp kernel/log.cpp
build_test msgtest kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp -x c++ - <<'CPP'
#include <unistd.h>
#include "kernel/proc.h"
int32_t idroid::proc::self_pid() { return getpid(); }
CPP
build_test memobjtest kernel/memobj.cpp kernel/shm.cpp kernel/counter.cpp
build_test iokittest kernel/diagnostics/b1p_shared.cpp kernel/iokit.cpp kernel/darwin.cpp kernel/log.cpp $path_sources
build_test exctest kernel/exc.cpp
build_test scalertest kernel/scaler.cpp kernel/log.cpp
build_test iosurfacetest kernel/iosurface.cpp
build_test framehinttest -ldl
build_test vulkanadapttest
build_test plainformtest
build_test regiontest
build_test wifitest -Wl,-z,separate-code kernel/wifi.cpp kernel/hostlink.cpp kernel/shm.cpp kernel/counter.cpp
build_test sensorstest kernel/sensors.cpp kernel/shm.cpp kernel/counter.cpp
build_test commpagetest kernel/commpage.cpp kernel/counter.cpp
build_test shareabletest kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp
build_test threadinfotest kernel/mig.cpp kernel/signals.cpp
# Exercise the native Linux workqueue and its guest upcall, with no firmware.
if [ "$TARGET" = local ] && [ ! -x build/host/workqtest ]; then
  sources=
  for src in kernel/*.cpp; do
    [ "$src" = kernel/main.cpp ] || sources="$sources $src"
  done
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -fno-stack-protector -static \
    tests/host/workqtest.cpp kernel/entry.S $sources -o build/host/workqtest
fi
if [ "$TARGET" = local ]; then tests="$tests workqtest"; fi
build_test locktest kernel/diagnostics/b1p_shared.cpp kernel/commpage.cpp kernel/shm.cpp kernel/counter.cpp kernel/bsd_lock.cpp kernel/proc.cpp kernel/darwin.cpp
[ "$1" = build ] && exit 0
set --
for name in $tests; do set -- "$@" "build/host/$name"; done
if [ "$TARGET" = local ]; then
  . scripts/device.sh
  chmod 755 "$@"
  for name in $tests; do "build/host/$name"; done
else
  adb push -q "$@" /data/local/tmp/idroid/ >/dev/null
  for name in $tests; do
    adb shell "chmod 755 /data/local/tmp/idroid/$name && /data/local/tmp/idroid/$name"
  done
fi
