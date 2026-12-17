#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds and runs the host-side tests (tests/host) on the device, or on this machine with
# IDROID_TARGET=local (scripts/device.sh). Only there may build/host binaries brought from
# another machine's build be run, where there is no NDK (it has none for arm64 Linux).
#   scripts/test-host.sh [build]    build: only builds (for another machine to run)
set -e
cd "$(dirname "$0")/.."
# The shell tools test needs no cross build: it runs here, on the host.
sh tests/host/triagelogtest.sh
# So do the fwprep Go tests, where this machine has Go (not the device).
if command -v go >/dev/null 2>&1; then
  (cd tools/fwprep && ./with-apfs.sh test ./...)
fi

# Keep these lists one test per line so concurrent PRs adding host tests do not
# collide on a single line. PREBUILT_TESTS is sorted; HOST_TESTS preserves the
# original execution order, and locktest stays last at run time because callers
# check its final "done" line (and local mode execs it).
PREBUILT_TESTS="
  credtest
  gpuperftest
  iokittest
  keventdeletetest
  keventservicetest
  locktest
  pathtest
  proctest
  procsignaltest
  scalertest
  semtest
  stattest
  threadinfotest
  torchtest
  vulkanadapttest
  waittest
"

HOST_TESTS="
  machotest
  pathtest
  credtest
  proccredtest
  fdtest
  iotest
  procsignaltest
  waittest
  socktest
  stattest
  xattrtest
  pkgspawntest
  bundletest
  torchtest
  wifitest
  wifipowertest
  fileporttest
  sensorstest
  msgtest
  memobjtest
  identitytest
  iokittest
  exctest
  scalertest
  signtest
  semtest
  codesigntest
  sysctltest
  framehinttest
  gpulocktest
  frametracetest
  peerwatchtest
  keventidletest
  keventtest
  signalkevtest
  keventdeletetest
  keventservicetest
  vulkanadapttest
  gpuperftest
  cputopotest
  iosurfacetest
  plainformtest
  panelreadtest
  regiontest
  akstest
  acmtest
  commpagetest
  aiotest
  shareabletest
  threadinfotest
  proctest
  pacgatest
  shmtest
  inocachetest
  procpathtest
  fchmodexttest
  displayrefreshtest
  displaygatetest
  clipboardrestoretest
  coalitionpolicytest
  systemeventtest
"

have_prebuilt_tests() {
  for t in $PREBUILT_TESTS; do
    [ -f "build/host/$t" ] || return 1
  done
}

chmod_host_tests() {
  set --
  for t in $HOST_TESTS locktest; do
    set -- "$@" "build/host/$t"
  done
  chmod 755 "$@"
}

push_host_tests() {
  set --
  for t in $HOST_TESTS locktest; do
    set -- "$@" "build/host/$t"
  done
  adb push -q "$@" /data/local/tmp/idroid/ >/dev/null
}

export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
NDK="${ANDROID_NDK:-$HOME/dev/env/android-sdk/ndk/29.0.14206865}"
CXX="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -1)/clang++"
TARGET="${IDROID_TARGET:-shell}"
case "$TARGET" in
  shell|app|local) ;;
  *) echo "IDROID_TARGET=$TARGET: shell, app or local" >&2; exit 1 ;;
esac
mkdir -p build/host
JOBS="${JOBS:-$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)}"
PIDS=""
NJOBS=0
wait_pool() {
  pool_fail=0
  for p in $PIDS; do
    wait "$p" || pool_fail=1
  done
  PIDS=""
  NJOBS=0
  [ "$pool_fail" = 0 ] || exit 1
}
spawn() {
  "$@" &
  PIDS="$PIDS $!"
  NJOBS=$((NJOBS + 1))
  if [ "$NJOBS" -ge "$JOBS" ]; then
    wait_pool
  fi
}
OBJ="$(mktemp -d)"
trap 'rm -rf "$OBJ"' EXIT
if [ -x "$CXX" ]; then
  # Compile each shared kernel source once in parallel, then build all host tests in parallel.
  # --gc-sections: each test calls into the kernel's own files and drops what it does not use.
  KFLAGS="--target=aarch64-linux-android33 -std=gnu++20 -O2 -fno-exceptions -fno-rtti -ffunction-sections -fdata-sections -pthread"
  for k in aio bsd_aio bsd_fd bsd_fs bsd_if bsd_io bsd_lock bsd_net commpage counter cred darwin \
           exc fileport hostlink identity iokit iosurface ipc kevent log memobj mig path proc profile \
           scaler sem sensors shm signals stat_cache torch vm wifi; do
    # shellcheck disable=SC2086
    spawn "$CXX" $KFLAGS -c "kernel/$k.cpp" -o "$OBJ/$k.o"
  done
  spawn "$CXX" $KFLAGS -c kernel/diagnostics/b1p_shared.cpp -o "$OBJ/b1p_shared.o"
  # Stubs for the merged kernel interfaces the isolated tests do not link: the
  # socket-ready forwarder (socktest), keventtest's Mach doubles, proctest's
  # panel/network doubles, and msgtest's proc::self_pid.
  cat > "$OBJ/sockstub.cpp" <<'CPP'
#include "kernel/kevent.h"
namespace idroid::kevent {
void socket_listening(int fd) { socket_ready(fd); }
}
CPP
  cat > "$OBJ/keventstub.cpp" <<'CPP'
#include "kernel/ipc.h"
namespace idroid::ipc {
void set_ready_batch_hook(ReadyBatchHook) {}
uint64_t receive_into(uint32_t, uint64_t, uint64_t, uint32_t, uint32_t*, uint32_t*, bool*) {
  return MACH_RCV_TIMED_OUT;  // keventtest has no Mach messages (peek returns false).
}
}
CPP
  cat > "$OBJ/procstub.cpp" <<'CPP'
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
namespace trap {
void open_before_fork() {}
void open_after_fork(bool) {}
void reset_fd_slots_after_fork() {}
}
}
CPP
  cat > "$OBJ/keventprocstub.cpp" <<'CPP'
#include "kernel/proc.h"
namespace idroid::proc {
uint32_t signal_posts(int32_t, int) { return 0; }
void set_signal_watched(bool) {}
uint32_t watch_signal(int32_t) { return 0; }
}
CPP
  cat > "$OBJ/iokitstub.cpp" <<'CPP'
#include "kernel/iokit.h"
namespace idroid::iokit { bool fd_is_disk(int, struct stat*, uint32_t*) { return false; } }
CPP
  cat > "$OBJ/msgstub.cpp" <<'CPP'
#include <unistd.h>
#include "kernel/proc.h"
int32_t idroid::proc::self_pid() { return getpid(); }
CPP
  for s in sockstub keventstub keventprocstub iokitstub procstub msgstub; do
    spawn "$CXX" $KFLAGS -I. -c "$OBJ/$s.cpp" -o "$OBJ/$s.o"
  done
  wait_pool
  link_test() {
    out="$1"; shift
    # shellcheck disable=SC2086
    spawn "$CXX" $KFLAGS -static -Wl,--gc-sections "$@" -o "build/host/$out"
  }
  link_test locktest       tests/host/locktest.cpp "$OBJ/b1p_shared.o" "$OBJ/commpage.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/bsd_lock.o" "$OBJ/proc.o" "$OBJ/darwin.o"
  link_test procsignaltest -Wl,--wrap=kill tests/host/procsignaltest.cpp "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o"
  link_test waittest       tests/host/waittest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test semtest        tests/host/semtest.cpp "$OBJ/sem.o" "$OBJ/shm.o"
  link_test pathtest       tests/host/pathtest.cpp "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test credtest       tests/host/credtest.cpp "$OBJ/cred.o"
  link_test proccredtest   -Wl,--wrap=_ZN6idroid4cred7set_idsERNS0_3IdsENS0_5WhichEjjb \
                          -Wl,--wrap=_ZN6idroid3shm4Lock4lockEv \
                          tests/host/proccredtest.cpp "$OBJ/b1p_shared.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test fdtest         tests/host/fdtest.cpp "$OBJ/bsd_fd.o" "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test iotest         tests/host/iotest.cpp "$OBJ/bsd_io.o" "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test socktest       -Wl,--wrap=unlink tests/host/socktest.cpp "$OBJ/bsd_net.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/sockstub.o"
  link_test stattest       tests/host/stattest.cpp "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test xattrtest      tests/host/xattrtest.cpp "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test pkgspawntest  tests/host/pkgspawntest.cpp
  link_test bundletest     tests/host/bundletest.cpp "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/log.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test fileporttest   -Wl,-z,separate-code tests/host/fileporttest.cpp "$OBJ/fileport.o" "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o"
  link_test torchtest      -Wl,-z,separate-code tests/host/torchtest.cpp "$OBJ/b1p_shared.o" "$OBJ/torch.o" "$OBJ/hostlink.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test wifitest       -Wl,-z,separate-code tests/host/wifitest.cpp "$OBJ/wifi.o" "$OBJ/hostlink.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test wifipowertest  tests/host/wifipowertest.cpp "$OBJ/wifi.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test sensorstest    tests/host/sensorstest.cpp "$OBJ/sensors.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test machotest      tests/host/machotest.cpp
  link_test msgtest        tests/host/msgtest.cpp "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/msgstub.o"
  link_test memobjtest     tests/host/memobjtest.cpp "$OBJ/memobj.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test identitytest   tests/host/identitytest.cpp "$OBJ/identity.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test iokittest      tests/host/iokittest.cpp "$OBJ/b1p_shared.o" "$OBJ/iokit.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o" "$OBJ/stat_cache.o" "$OBJ/profile.o"
  link_test exctest        tests/host/exctest.cpp "$OBJ/exc.o"
  link_test scalertest     tests/host/scalertest.cpp "$OBJ/scaler.o" "$OBJ/log.o"
  link_test signtest       tests/host/signtest.cpp
  link_test codesigntest   tests/host/codesigntest.cpp
  link_test sysctltest     tests/host/sysctltest.cpp
  link_test framehinttest  tests/host/framehinttest.cpp -ldl
  link_test gpulocktest    tests/host/gpulocktest.cpp kernel/gpu.cpp "$OBJ/b1p_shared.o"
  link_test frametracetest tests/host/frametracetest.cpp
  link_test peerwatchtest  tests/host/peerwatchtest.cpp
  link_test pacgatest      tests/host/pacgatest.cpp kernel/pacga.cpp
  link_test keventidletest tests/host/keventidletest.cpp "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/log.o"
  link_test keventtest     tests/host/keventtest.cpp "$OBJ/keventprocstub.o" "$OBJ/kevent.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/bsd_net.o" "$OBJ/bsd_if.o" "$OBJ/commpage.o" "$OBJ/log.o" "$OBJ/keventstub.o"
  link_test signalkevtest tests/host/signalkevtest.cpp "$OBJ/iokitstub.o" "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/log.o"
  link_test keventdeletetest tests/host/keventdeletetest.cpp
  link_test keventservicetest tests/host/keventservicetest.cpp "$OBJ/kevent.o"
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    tests/host/vulkanadapttest.c -o build/host/vulkanadapttest
  link_test gpuperftest    tests/host/gpuperftest.cpp
  link_test cputopotest    tests/host/cputopotest.cpp
  link_test iosurfacetest  tests/host/iosurfacetest.cpp "$OBJ/iosurface.o"
  link_test plainformtest  tests/host/plainformtest.cpp
  link_test panelreadtest  tests/host/panelreadtest.cpp
  link_test regiontest     tests/host/regiontest.cpp
  link_test akstest        tests/host/akstest.cpp
  link_test acmtest        tests/host/acmtest.cpp
  link_test commpagetest   tests/host/commpagetest.cpp "$OBJ/commpage.o" "$OBJ/counter.o"
  link_test aiotest        tests/host/aiotest.cpp "$OBJ/aio.o" "$OBJ/bsd_aio.o" "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/b1p_shared.o"
  link_test shareabletest  tests/host/shareabletest.cpp "$OBJ/vm.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test threadinfotest tests/host/threadinfotest.cpp "$OBJ/mig.o" "$OBJ/signals.o"
  link_test proctest       tests/host/proctest.cpp "$OBJ/b1p_shared.o" "$OBJ/proc.o" "$OBJ/commpage.o" "$OBJ/fileport.o" "$OBJ/aio.o" "$OBJ/torch.o" "$OBJ/bsd_net.o" "$OBJ/bsd_if.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/procstub.o"
  link_test shmtest        tests/host/shmtest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test inocachetest   tests/host/inocachetest.cpp "$OBJ/bsd_fs.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/b1p_shared.o"
  link_test procpathtest   tests/host/procpathtest.cpp "$OBJ/proc.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/commpage.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/b1p_shared.o"
  link_test fchmodexttest  tests/host/fchmodexttest.cpp "$OBJ/bsd_fs.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o" "$OBJ/stat_cache.o" "$OBJ/profile.o" "$OBJ/b1p_shared.o"
  link_test displayrefreshtest tests/host/displayrefreshtest.cpp
  link_test displaygatetest tests/host/displaygatetest.cpp
  link_test clipboardrestoretest tests/host/clipboardrestoretest.cpp
  link_test coalitionpolicytest tests/host/coalitionpolicytest.cpp "$OBJ/b1p_shared.o" "$OBJ/proc.o" "$OBJ/procstub.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/commpage.o"
  link_test systemeventtest tests/host/systemeventtest.cpp
  wait_pool
  rm -rf "$OBJ"
elif [ "$1" = build ] || [ "$TARGET" != local ]; then
  echo "test-host.sh: no NDK ($NDK)" >&2
  exit 1
elif ! have_prebuilt_tests; then
  echo "test-host.sh: no NDK ($NDK) and no build/host binaries from another machine" >&2
  exit 1
fi
# Artifacts downloaded from another machine lose their execute bits; restore them before
# checking which binaries still need to be built locally.
if [ "$TARGET" = local ]; then
  for b in build/host/*; do
    [ -f "$b" ] && chmod 755 "$b"
  done
fi
# fdtest, xattrtest and machotest need nothing of Android: without the NDK, this machine builds them.
if [ "$TARGET" = local ] && [ ! -x build/host/fdtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/fdtest.cpp kernel/bsd_fd.cpp kernel/darwin.cpp kernel/path.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/fdtest
fi
# socktest needs nothing of Android either.
if [ "$TARGET" = local ] && [ ! -x build/host/socktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -Wl,--wrap=unlink tests/host/socktest.cpp kernel/bsd_net.cpp kernel/shm.cpp kernel/counter.cpp kernel/darwin.cpp -x c++ - -o build/host/socktest <<'CPP'
#include "kernel/kevent.h"
namespace idroid::kevent {
void socket_listening(int fd) { socket_ready(fd); }
}
CPP
fi
if [ "$TARGET" = local ] && [ ! -x build/host/fileporttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/fileporttest.cpp kernel/fileport.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp kernel/log.cpp -o build/host/fileporttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/machotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/machotest.cpp -o build/host/machotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/xattrtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/xattrtest.cpp kernel/darwin.cpp kernel/path.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/xattrtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/pkgspawntest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/pkgspawntest.cpp -o build/host/pkgspawntest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/bundletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/bundletest.cpp kernel/darwin.cpp kernel/path.cpp kernel/log.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/bundletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/msgtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/msgtest.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp -x c++ - -o build/host/msgtest <<'CPP'
#include <unistd.h>
#include "kernel/proc.h"
int32_t idroid::proc::self_pid() { return getpid(); }
CPP
fi
if [ "$TARGET" = local ] && [ ! -x build/host/proccredtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -Wl,--wrap=_ZN6idroid4cred7set_idsERNS0_3IdsENS0_5WhichEjjb \
    -Wl,--wrap=_ZN6idroid3shm4Lock4lockEv \
    tests/host/proccredtest.cpp kernel/proc.cpp kernel/cred.cpp kernel/shm.cpp kernel/counter.cpp \
    -o build/host/proccredtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sensorstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/sensorstest.cpp kernel/sensors.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/sensorstest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memobjtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/memobjtest.cpp kernel/memobj.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/memobjtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/identitytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/identitytest.cpp kernel/identity.cpp kernel/path.cpp kernel/darwin.cpp -o build/host/identitytest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/signtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/signtest.cpp -o build/host/signtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/codesigntest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/codesigntest.cpp -o build/host/codesigntest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sysctltest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/sysctltest.cpp -o build/host/sysctltest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/framehinttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/framehinttest.cpp -o build/host/framehinttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/frametracetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/frametracetest.cpp -o build/host/frametracetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/peerwatchtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/peerwatchtest.cpp -o build/host/peerwatchtest
fi
# The GPU client's lock around a connection handshake, against a mock host in the test.
if [ "$TARGET" = local ] && [ ! -x build/host/gpulocktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/gpulocktest.cpp kernel/gpu.cpp kernel/diagnostics/b1p_shared.cpp -o build/host/gpulocktest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventidletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventidletest.cpp kernel/kevent.cpp kernel/commpage.cpp kernel/counter.cpp kernel/darwin.cpp kernel/shm.cpp kernel/log.cpp \
    -o build/host/keventidletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/signalkevtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/signalkevtest.cpp kernel/kevent.cpp kernel/commpage.cpp kernel/counter.cpp kernel/darwin.cpp kernel/shm.cpp kernel/log.cpp \
    -o build/host/signalkevtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/gpuperftest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/gpuperftest.cpp -o build/host/gpuperftest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/cputopotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/cputopotest.cpp -o build/host/cputopotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/iosurfacetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/iosurfacetest.cpp kernel/iosurface.cpp -o build/host/iosurfacetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/plainformtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/plainformtest.cpp -o build/host/plainformtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/panelreadtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/panelreadtest.cpp -o build/host/panelreadtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/regiontest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/regiontest.cpp -o build/host/regiontest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/akstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/akstest.cpp -o build/host/akstest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/acmtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/acmtest.cpp -o build/host/acmtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/wifitest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/wifitest.cpp kernel/wifi.cpp kernel/hostlink.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/wifitest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/wifipowertest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/wifipowertest.cpp kernel/wifi.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/wifipowertest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/commpagetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/commpagetest.cpp kernel/commpage.cpp kernel/counter.cpp -o build/host/commpagetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/aiotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/aiotest.cpp kernel/aio.cpp kernel/bsd_aio.cpp kernel/darwin.cpp kernel/path.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/aiotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/shareabletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/shareabletest.cpp kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/shareabletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/shmtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/shmtest.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/shmtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventdeletetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventdeletetest.cpp -o build/host/keventdeletetest
fi
# Interleave two event collectors deterministically during a Mach lookup.
if [ "$TARGET" = local ] && [ ! -x build/host/keventservicetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventservicetest.cpp kernel/kevent.cpp -o build/host/keventservicetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/inocachetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/inocachetest.cpp kernel/bsd_fs.cpp kernel/path.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp \
    -o build/host/inocachetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/iotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/iotest.cpp kernel/bsd_io.cpp kernel/darwin.cpp kernel/path.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/iotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/exctest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/exctest.cpp kernel/exc.cpp -o build/host/exctest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventtest.cpp kernel/kevent.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp \
    kernel/bsd_net.cpp kernel/bsd_if.cpp kernel/commpage.cpp kernel/log.cpp -x c++ - -o build/host/keventtest <<'CPP'
#include "kernel/ipc.h"
namespace idroid::ipc {
void set_ready_batch_hook(ReadyBatchHook) {}
uint64_t receive_into(uint32_t, uint64_t, uint64_t, uint32_t, uint32_t*, uint32_t*, bool*) {
  return MACH_RCV_TIMED_OUT;  // keventtest has no Mach messages (peek returns false).
}
}
CPP
fi
if [ "$TARGET" = local ] && [ ! -x build/host/procpathtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/procpathtest.cpp kernel/proc.cpp kernel/path.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp kernel/commpage.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp \
    -o build/host/procpathtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/fchmodexttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/fchmodexttest.cpp kernel/bsd_fs.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp kernel/stat_cache.cpp kernel/profile.cpp kernel/diagnostics/b1p_shared.cpp \
    -o build/host/fchmodexttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displayrefreshtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/displayrefreshtest.cpp -o build/host/displayrefreshtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displaygatetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/displaygatetest.cpp -o build/host/displaygatetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/clipboardrestoretest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/clipboardrestoretest.cpp -o build/host/clipboardrestoretest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/coalitionpolicytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/coalitionpolicytest.cpp kernel/proc.cpp kernel/shm.cpp kernel/counter.cpp \
    kernel/commpage.cpp -o build/host/coalitionpolicytest
fi
# systemeventtest needs nothing of the kernel beyond its own header.
if [ "$TARGET" = local ] && [ ! -x build/host/systemeventtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/systemeventtest.cpp -o build/host/systemeventtest
fi
# Exercise the native Linux workqueue and its guest upcall, with no firmware.
if [ "$TARGET" = local ] && [ ! -x build/host/workqtest ]; then
  WQOBJ="$OBJ/workq"
  mkdir -p "$WQOBJ"
  wq_objs=""
  for src in tests/host/workqtest.cpp kernel/entry.S kernel/*.cpp kernel/diagnostics/b1p_shared.cpp; do
    [ "$src" = kernel/main.cpp ] && continue
    o="$WQOBJ/$(basename "$src").o"
    wq_objs="$wq_objs $o"
    spawn "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -fno-stack-protector -c "$src" -o "$o"
  done
  wait_pool
  # shellcheck disable=SC2086
  "${CXX_HOST:-c++}" -static $wq_objs -o build/host/workqtest
  rm -rf "$WQOBJ"
fi
if [ "$TARGET" = local ] && [ ! -x build/host/pacgatest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/pacgatest.cpp kernel/pacga.cpp -o build/host/pacgatest
fi
[ "$1" = build ] && exit 0
if [ "$TARGET" = local ]; then
  rm -rf "$OBJ"
  . scripts/device.sh
  chmod_host_tests
  for t in $HOST_TESTS; do
    "build/host/$t"
  done
  build/host/workqtest
  exec build/host/locktest
fi
push_host_tests
for t in $HOST_TESTS locktest; do
  adb shell "/data/local/tmp/idroid/$t"
done
