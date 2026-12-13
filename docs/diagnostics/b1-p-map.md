# B1-P source map

Baseline `e0f1e370b6ef89cc9dfc6cf122b3be233a5b29ae` on `diag/b1-p` in `zshadowultra/iDroid`. The initial worktree was clean. Both origin URLs are `https://github.com/zshadowultra/iDroid.git`. `git merge-base --is-ancestor a11203f e0f1e37` succeeded. `a11203f2c69f559d8c2b70ddc12a46f59ee882c8` is the first parent and `e4f9d94936490b4b62eac6b65ed9be4f391af960` is the second. The signed-off baseline is the December 13 merge `merge/upstream-20261213`.

This map records current source boundaries. Clocks, IDs, and counters below are existing unless marked proposed. `Unavailable` identifies a missing measurement or an unverified device capability. The shared schema, time conversion, sampling, storage budgets, and reporting limits proposed for later briefs are separate from this baseline.

## Alias resolutions

The discovery groups refer to section 5 of the parent plan. Paths and symbols below refer to the baseline. All listed implementation paths are fork-owned unless identified as a dependency, generated output, or proposed path.

| Alias | Resolved tracked path and owner | Discovery |
| --- | --- | --- |
| `J` | `app/src/dev/idroid/panel/`, Java package `dev.idroid.panel`, including `Gpu.java`. | U2–U3 |
| `S` | `app/src/dev/idroid/panel/IdroidApp.java`, `MainActivity.java`, `Kernel.java`, `Gpu.java`, `BootStats.java`, `HomeReady.java`, `ExitReport.java` in that package, with `app/AndroidManifest.xml` declaring the entry points. | U3 |
| `Z` | `app/src/dev/idroid/panel/SettingsActivity.java::shareLogs`, `LogShare.java::collect/share`, `LogProvider.java::{dir,openFile}` in that package. | U2 |
| `W` | `app/src/dev/idroid/panel/MainActivity.java` lifecycle and `BackgroundService.java` in that package. `SettingsActivity.java` and `BootDiagnostics.java` own the separate diagnostics dialog refresh. | U3, U10 |
| `K` | `kernel/signals.cpp`, `kernel/trap.cpp`, `kernel/bsd.cpp`, `kernel/proc.cpp`. | U4–U5 |
| `L` | `app/src/dev/idroid/panel/Kernel.java::boot` → `kernel/main.cpp::main` → `kernel/proc.cpp::exec_image`; `kernel/loader.cpp` maps guest images and dyld. | U3–U5 |
| `H` | `kernel/hostlink.{cpp,h}` and `kernel/iokit.cpp` for panel scanout and input. GPU RPC is separately owned by `kernel/gpu.cpp`, `kernel/gpu_link.h`, and `gpu/host/gpu-host.cpp`. | U5, U7–U9 |
| `IC` | `guest/installer/idroid-installd.m::watchHome`, `app/src/dev/idroid/panel/HomeReady.java`, `kernel/bsd.cpp`, and `kernel/profile.cpp` provide startup and cache-file proxies. Per-icon request, population, completion, and count are **unavailable**, inside guest firmware. | U6 |
| `CA` | `kernel/bsd.cpp`, `kernel/stat_cache.cpp`, `kernel/bsd_fs.cpp`, `kernel/profile.cpp` own metadata cache and read-ahead hooks. Guest per-icon image cache hit/miss and decode are **unavailable**. | U6 |
| `R` | `kernel/iokit.cpp::{swap_end,show_swaps,present,Composer::shown}`, `kernel/gpu.cpp::present_surface`, `gpu/host/gpu-host.cpp`, `kernel/hostlink.cpp::{scan,serve_client}`. Guest render request and CPU render span are **unavailable** inside QuartzCore and guest producers. | U7–U8 |
| `A` | `app/src/dev/idroid/panel/PanelView.java` and `BootAnimation.java` for Android boot art, `app/jni/display.c` and `gpu/host/display_out.hpp` for display pacing. Guest animation tick and advancement are **unavailable**. | U7 |
| `P` | `gpu/host/display_out.hpp`, `tools/display-relay.c`, `app/jni/display.c`, `app/src/dev/idroid/panel/DisplayLink.java`; CPU alternate path in `PanelLink.java` and `PanelView.java` in that package. Per-frame physical display is **unavailable**. | U7 |
| `G` | `kernel/gpu.cpp`, `gpu/host/gpu-host.cpp`, `gpu/host/display_out.hpp`, `app/src/dev/idroid/panel/Gpu.java`. Runtime internals are dependency-owned via `gpu/sources.lock` and `gpu/patches/{reims-vgpu,metal2vulkan}/`. | U8 |
| `I` | `app/src/dev/idroid/panel/PanelView.java`, `PanelLink.java` in that package, `kernel/hostlink.cpp::touch_main`, `kernel/iokit.cpp::{input_from_host,touch_from_host,hid_enqueue}`. Causal input-to-frame correlation is **unavailable**. | U9 |
| `M` | `app/src/dev/idroid/panel/Kernel.java::killAll`, `BootDiagnostics.java::summary` in that package, `kernel/proc.cpp`, `kernel/bsd_proc.cpp`. Group RSS/PSS coverage and Android `/proc` access require phone verification. | U10 |
| `N` | `app/src/dev/idroid/panel/DisplayLink.java` ↔ `app/jni/display.c` is an existing display JNI bridge. `Kernel.java` and `Gpu.java` launch separate executables. A shared diagnostics bridge is **unavailable** at base. | U3–U4 |
| `B` | `CMakeLists.txt`, `scripts/build.sh`, `scripts/build-gpu.sh`, `scripts/build-apk.sh`; also `app/build.gradle.kts` and `.github/workflows/build-idroid.yml` for the alternate lane. | U1, U4, U11 |
| `D` | Proposed `kernel/diagnostics/` alongside `kernel/shm.{h,cpp}`, with the shared headers available from the GPU host's existing `-I kernel`. No tracked diagnostics implementation here at base. | U4 |
| `T` | Tracked `tests/android/`, `tests/host/`, `tests/guest/`, `tests/abi/`. Proposed `tests/b1p/{probe,metrics,integration}/` under `tests/` for isolated fixtures. | U11–U12 |

## Probe, from setup to export

1. **Cache and dispatch.** `app/src/dev/idroid/panel/SetupActivity.java::gpu`, on the UI thread, checks `Gpu.supportsHost()` first. The process-local static `gpu`, `gpuFor`, and `probing` hold the last result, selected `Device`, and in-flight flag. An idle device mismatch clears the result. A miss starts the `gpu probe` Java thread, which calls `Gpu.probe` and posts the result and captured device through `main`. The callback clears `probing` and rerenders if the originating activity is still on this step and is not finishing. A hit or an in-flight observation can reuse state across Activity instances in the same app process. The current device is the cache key. There is no attempt ID or cache timestamp. `Gpu.remember` separately persists a successful driver with install `lastUpdateTime` and Android `Build.FINGERPRINT`. That record is driver preference, with wall-clock install milliseconds, and has no attempt identity.
2. **Fresh probe and child launch.** `app/src/dev/idroid/panel/Gpu.java::probe` returns `NO_HOST` before touching the log if the SDK gate or packaged `libgpuhost.so` fails. Otherwise it prepares `files/gpu/tmp` and the GPU cache, attempts `gpu-probe.log` deletion, and tries system driver followed by packaged Turnip if available. Watch can run an additional pass with `M2V_SMALL_FLOOR=1`. Each child uses `-v @dev.adroid.gpu-probe --profile auto --probe-bench --cache-dir …` and has no display relay arguments. `launch` sets the working directory and `HOME` to `files/gpu`, sets `TMPDIR`, applies profile/cache/shader environment, merges stderr into stdout and opens the log in append mode via `ProcessBuilder.start()`. Each invocation has a Java `Process`, driver/pass, and a pre-launch byte offset. There is no persisted numeric PID/exit/timing record for the attempt.
3. **Native readiness.** `gpu/host/gpu-host.cpp::main` installs `exit_on_sigterm`, parses options, configures the profile/driver, and opens, binds and calls `listen` on the Unix `SOCK_SEQPACKET` endpoint **before** device creation. It configures the optional `DisplayOut` and calls `Host::start`. That fork-owned method times dependency API `rvg_graphics_device_create` with `steady_clock` in milliseconds and emits the result under `--probe-bench`, then accesses the GPU region and sets up host service on success. `main` marks `started`, prints `gpu-host: listening on …`, then enters the `accept4` loop. The Java probe observes the log line and process liveness. Socket setup alone occurs earlier. Fine-grained driver and runtime helper work is inside the dependency or vendor stack.
4. **Wait and termination.** `Gpu.listens` polls `says` for the socket-specific complete line, then checks `Process.isAlive` in that iteration. It returns as soon as both hold, early on exit, or after 150 polls with 100 ms sleeps. This is a nominal 15 s polling budget plus read/work overhead. `says` seeks to `min(from, length)` and reads up to 65,536 bytes from there as ISO-8859-1. `Gpu.end` runs even after a ready result. It calls `destroy` (SIGTERM under the Android process implementation), waits up to 3 seconds, then calls `destroyForcibly` and waits another 3 seconds. The native SIGTERM waiter `_exit(0)`s before startup or calls `rvg_quiesce_for_exit(2500)` before `_exit(0)` after startup. A ready result wins even when `end` returned false. On a failed ready check, false stops retries. `IOException` and `InterruptedException` fall through to `REFUSED` and a logcat warning. This catch does not reassert interruption or unconditionally clean up a child when a wait threw. Successful outcomes are `YES` or watch-small-floor `APPS`. The probe never reads `exitValue()`, and no separate timeout, launch failure, stuck-child, or interrupted result survives as structured evidence.
5. **Detail.** For failed cached outcomes the UI calls `Gpu.probeDetail`. `NO_HOST` skips the file because a prior log may survive. Other results read the **first** 65,536 bytes as UTF-8, split and trim lines, and keep `gpu-host:` lines and the two runtime-floor spellings. The body is limited to 1,024 Java characters per line and 4,096 in total. The outcome line is prepended. Unreadable, empty, or unmatched text yields the localized missing detail. Child retries can share the same file, a failed deletion can leave old content, and display extraction has no attempt byte bounds. Copy sends that displayed string to the clipboard.
6. **Archive.** `SettingsActivity.shareLogs` guards a single collection for that Activity, starts the `logs` worker, calls `LogShare.collect`, then posts the result to the UI to call `LogShare.share`. The ZIP uses `LogProvider`'s cache directory and includes the available tail of `gpu-probe.log` as a regular entry regardless of the current setup cache. The ZIP can carry a probe log from an earlier app version. See retention limits below.

## Startup, process and transport boundaries

- **Android app.** `IdroidApp.onCreate` installs crash handling. `MainActivity.onStart` starts the `boot` worker and calls `Kernel.boot`. `Kernel.boot` can reuse its living `Process` or a saved port whose panel answers. On the new boot path it calls `killAll`, increments the in-memory generation, constructs `BootStats`, clears `home-ready`, and prepares guest files, the display bridge and GPU host. `Gpu.start` tries eligible packaged GPU configurations, installs the matching bundle and returns kernel arguments on readiness or the CPU-path result if no configuration is usable. `Kernel.boot` starts `libikernel.so` with redirected merged output to `files/ikernel.log` and records launch after `ProcessBuilder.start` succeeds. `MainActivity` starts `PanelLink` and `AudioLink` and the `HomeReady` observer. A Java generation and `Process` handle identify one local boot attempt. A saved panel port identifies a connection target across app restarts. BootStats uses `elapsedRealtime()` milliseconds and aggregate frame counts. Generation can advance before launch or during reboot handling and is process-local.
- **Foreground and exit.** `MainActivity.onResume/onPause` and `onStart/onStop` describe Activity visibility and attachment. Panel/audio can stay connected until `onStop`, and `BackgroundService.start/onStartCommand/onDestroy` owns foreground-service notification/lifetime while guest processes can remain up. `Kernel.watchEnd` and `MainActivity.watchBoot` use the generation and guest end marker when deciding whether to report or restart. `ExitReport.watch` waits on the Java child in a worker and `finish` can collect an already-ended child. Thread/reconnect/activity state and actual launch state have different lifetimes. No sustained benchmark phase or foreground-session identity exists at base.
- **Guest start and exec.** `kernel/main.cpp::main` runs in the native child, sets up root/profile/logging, initializes `shm`, process, IPC, IOKit, IOSurface and input state and optional GPU link, installs handlers/seccomp, then calls `kernel/proc.cpp::exec_image`. That routine resets guest mappings, maps the shared cache/main image/dyld through `kernel/loader.cpp`, builds the guest stack, and enters guest registers with `idroid_enter_guest_regs`. Earliest source boundaries are native `main` and the final guest entry. Guest dyld/launchd progress beyond entry is outside that span. Existing identity includes Linux PID/TID and Darwin PID (normally launchd = 1). No common timestamp is authored at all these steps.
- **Guest process creation.** The guest thread traps through `kernel/signals.cpp::idroid_signal_dispatch`'s `SIGSYS` branch to `kernel/trap.cpp::dispatch` and `kernel/bsd.cpp`'s BSD dispatch. `idroid_fast_svc_dispatch` also calls the central dispatch, so a `SIGSYS`-only observation has narrower coverage. `kernel/proc.cpp::{posix_spawn,fork}` wrap host `fork`, register guest/host identity and reset child-side state including threads, kqueue, GPU, IOKit and locks. Only the calling thread survives host fork in the new child. Spawn can enter a new image through `exec_image`; guest `execve` and the spawn `SETEXEC` path reuse the host process and enter a new guest image without host `execve`. Guest-created threads, file descriptors and mappings follow the explicit reset/close rules in `proc.cpp`, and the shared arena stays mapped. `proc.cpp` also contains `waitpid` paths for reaping/guest wait. Parent return, child creation, guest image entry, and reap are separate boundaries. PID/TID and parent/child IDs correlate within a boot. No structured fork/exec/reap clock accompanies them.
- **Shared state and native workers.** `kernel/shm.cpp::init` creates a CLOEXEC memfd, maps it `MAP_SHARED | MAP_NORESERVE`, closes the fd, and initializes its allocator. Forked ikernel guests inherit it and their in-process guest exec preserves it. The app Java process, GPU host (separate `ProcessBuilder` child), GPU compile helper, and display relay have separate address spaces. `gpu/host/display_out.hpp::link_loop` forks from the GPU host and execs the relay through `/system/bin/sh`, preserving the socket endpoint and pruning other FDs. A host exec replaces the address space. `tools/display-relay.c::main` forwards packets and SCM_RIGHTS between that endpoint and the app's native listener. `Kernel.killAll` enumerates UID-filtered `/proc` entries and recognizes executables by name, sends GPU SIGTERM and kills guest/helper processes, then polls with an uptime-ms deadline before killing remaining GPU hosts.
- **Existing transports.** `kernel/hostlink.cpp` owns panel TCP listener/client workers, pixel and control packets, and separate input reader per connection. `kernel/gpu.cpp` and `kernel/gpu_link.h` define Unix GPU requests and replies, FD passing and shared region/queue use with `Host::serve` and its service thread. `DisplayLink` JNI loads `libidroidpanel.so` in the app and exposes layer, size and aggregate frame counters. The display socket and relay carry buffer handles, fences and timing controls. `home-ready`, reboot markers and redirected logs cross process boundaries as files. None carries a shared B1-P record or installed build/session identity across all participants. An inherited arena can cover guest descendants. A shared store that includes Java/JNI, GPU host and relay would need explicit mapping or transfer.
- **Trap and RPC intervals.** The `SIGSYS` handler dispatches on the trapping guest's host thread, with the syscall/trap number and context. Entry through result/register update before signal return can bound fork-owned handling. `Host::serve` receives GPU requests and sends replies on a per-client host thread. `kernel/gpu.cpp::plain_call/display_call` can bound synchronous request/reply with the operation, socket and client context. Hostlink panel writes finish at `write_all`, and input ingress finishes at its sink call. No generic event ID or common per-request timer covers those paths. Trap-path collection needs bounded operations safe in that execution context.

## Frame identity from startup to display

| Stage and owner | Start → finish and existing correlation |
| --- | --- |
| Android startup, panel connection and home | `Kernel.boot` prepares/starts child → `PanelLink.readLoop` connects and calls `PanelView.onConnection` → `PanelView.observe` samples `BootStats`/`DisplayLink.frames` plus panel frames → `HomeReady.check` calls `PanelView.onReady`. App boot worker, panel reader, and app UI/FileObserver participate. BootStats uses elapsed-realtime ms, generation, and aggregate counters. First counter movement and the home marker are separate milestones. Neither carries a frame ID. |
| Guest frame production request | Guest QuartzCore and render producers are inaccessible. `kernel/iokit.cpp` handles IOMobileFramebuffer `io_connect_method` selectors 4 (`SwapBegin`, returns swap ID) and 5 (`SwapEnd`, parses layer surfaces and event objects). Arrival at these interfaces observes guest publication and its synchronization contract. It cannot recover the original request, animation tick, or CPU render start. |
| Kernel swap and render readiness | `swap_end` queues the swap and stamps `frames_now_ns()` (`CLOCK_MONOTONIC` ns) when using the worker. `show_swaps` dequeues it, waits for shared event name/value where present and calls `Composer::shown`/`present`. The no-events or worker-start-failure path can compose and publish inline on the guest caller. `Composer::shown` can return an existing surface or finish a fork-owned layered CPU copy. Swap ID is process/display-local, surface IDs are reused, and event name/value identify specific synchronization points when supplied. Wait timeout can still lead to publication. Existing `--log frames` aggregates in ms. |
| GPU command buffer | `kernel/gpu.cpp` forwards request traffic. `gpu/host/gpu-host.cpp::Host::serve` handles submit and batch operations, posts/publishes queue records and rings the device. `service_loop` calls `note_completed` to read client completion rings, including `RGFX_EVT_CB_COMPLETE`, and wakes clients. Client/context, queue, record sequence or command-buffer identity scope the work. `note_delivery` uses reported `gpu_start_ns/gpu_end_ns` and host `record_now_ns()` to report GPU work and completion delivery separately. The code documents Android `CLOCK_MONOTONIC` ns for those timestamps. A command buffer can do work unrelated to a displayed swap. |
| GPU display copy | `kernel/iokit.cpp::present` → `kernel/gpu.cpp::present_surface` passes surface ID, queue timestamp and period in ns. The swap ID ends at the kernel boundary. `Host::present/post_present` allocates transaction ID and control-ring `seqno`, posts `RGFX_CMD_PRESENT_SURFACE`, and waits for that sequence in `copies_`. `service_loop` handles `kPresentCopied` by sequence, separately from the control `RGFX_EVT_COMPLETE` acceptance/refusal. The copied bit means the runtime acknowledged its draw's hold of that source. The tracked dependency patch fires the acknowledgement at scheduling for GPU-ordered writes and at successful completion for other sources, so the bit has different completion strength on those paths. A successful RPC can return with copied false after the bounded wait. Host uses steady-clock ns spans and the queue timestamp for a monotonic frame-hint duration. The tracked `gpu/patches/reims-vgpu/0011-The-window-s-draw-says-which-display-image-it-read-f.patch` carries the dependency callback and its echoed control sequence. |
| Image acquisition and relay | `gpu/host/display_out.hpp::DisplayOut::image_available` acquires an image/fence from `AImageReader`, identifies the `AHardwareBuffer`, allocates a new relay `seq_`, and sends `kDisplayFrame` over the socket. `tools/display-relay.c::main` forwards packets and FDs. Its completion is the send, with no timing stamp or new ID. The relay sequence plus connection and buffer ID identify this acquisition. The control-ring sequence, guest swap and source surface IDs do not travel on this packet. `note_presented` and `image_available` share a last-start timestamp for work hints in monotonic ns. That shared scalar does not join individual copies to image arrivals. |
| Android GPU layer submission | `app/jni/display.c::listen_main` calls `serve`, which receives frame/handle/fence and calls `apply` for a known buffer and active layer. `apply` sets the buffer and calls `ASurfaceTransaction_apply`. An absent layer/buffer takes the release path instead. `g_frames` increments for apply-path arrivals, and `DisplayLink.frames()` exports the aggregate. The native callback identity is `g_generation` plus relay sequence. Listener work duration uses `mono_ns`. It covers apply or release handoff, with no completion timestamp for physical display. |
| Android transaction/reuse feedback | `app/jni/display.c::on_buffer_release` returns or waits on a release fence. The fallback `on_complete` uses the **previous** buffer's release fence and `replaced_seq`. `acknowledge` validates connection generation and sends `kDisplayReleased`; `DisplayOut::link_loop` uses the sequence to release the held image. Release can also follow a dropped frame. These are transaction/reuse boundaries. A hardware VSync tick has its own frame time/sequence and carries no relay buffer identity. The code consumes no per-buffer physical-present timestamp or fence that proves a distinct physical display. |
| CPU panel route | `kernel/iokit.cpp::present` updates the front and calls `hostlink::changed()` for pixel transport where the GPU route is unused/refused. `kernel/hostlink.cpp::serve_client` waits for change, rate-limits, calls `scan` to copy/convert/hash, suppresses duplicate hashes, then writes header and pixels. Header field 4 is the change counter, with no swap ID. `PanelLink.readLoop` consumes width/height and pixels and drops the change identity when calling `PanelView.onFrame`. `PanelView.draw` copies/draws and posts through `unlockCanvasAndPost` where the canvas path runs. Scan and draw are accessible CPU spans. Notifications can coalesce, pixel hash proves equality only under that hash, and a canvas post provides submission evidence. |

Requested animation frames, guest-rendered frames, accepted swaps, GPU command completions, copied images, layer submissions, retired buffers and distinct physical refreshes are separate counts. Current timing can distinguish named host-side intervals. Joining every interval for the same guest frame requires identity across the handoffs above. Neither the CPU nor GPU path currently exposes a physical display confirmation.

## Icon and animation coverage

- **Home readiness proxy.** `guest/installer/idroid-installd.m::main` calls `watchHome` to register `com.apple.springboard.finishedstartup`. On a guest global dispatch queue the callback writes and closes `home-ready.part` and renames it to `/private/var/idroid/home-ready`. `HomeReady.start` watches the corresponding file under app `files/root`, checks for existence on registration and on a relevant FileObserver callback, and `PanelView.onReady` records elapsed-realtime ms in the current `BootStats`. `HomeReady.isSince` separately compares file mtime to wall-clock ms. File existence and the current boot generation provide coarse correlation within a boot. The marker carries only `1`, with no icon identity, list or timestamp payload. Guest notification production is inaccessible. The signal establishes startup notification arrival, with icon population progress and completeness unavailable.
- **Metadata and read-ahead.** `kernel/bsd.cpp::do_stat` gives stat lookups a `stat_cache::lookup` or `lookup_missing` path before host stat and stores eligible positive and negative results. `kernel/stat_cache.cpp` owns shared entries, with path/follow and the cache's generation rules as correlation. `kernel/bsd_fs.cpp` invalidates bundle entries on qualifying mutations. Successful `do_open` and eligible `do_mmap` paths call `kernel/profile.cpp::{prewarm_if_icon_cache,prewarm_mmap_if_icon_cache}` on the guest calling thread. Their filter matches `com.apple.IconsCache` and `MappedImageCache` alongside backgrounds, `Assets.car` and other eligible assets. After checks and within the budget they call `posix_fadvise` or `madvise` with WILLNEED. Entry/return bounds the advisory call, with host path/FD or mapping address and length as local context. It carries no icon key or completion clock. Advice submission, metadata hits, and decode success are different operations. Per-icon hit/miss, decode/raster duration, cache population and first visible icon are unavailable. Android resource icons and splash assets in `app/res/` are app assets.
- **Android boot art tick.** `PanelView.keepMoving` requests its UI `Choreographer` callback. `PanelView.tick` drives `draw`, and `PanelView.drawSplash` calls `BootAnimation.draw` with progress in seconds derived from `splashStart` and uptime ms. `BootAnimation.draw` returns after canvas drawing. `PanelView.draw` can then post a surface buffer. The callback and local splash state can bound Android splash work. There is no guest animation identity on the callback. `app/jni/display.c::{vsync_main,emit_vsync_tick}` and `DisplayOut::link_loop` carry pacing timestamps and period in monotonic ns over the relay. VSync, repeated panel updates and GPU completions provide cadence observations. The guest animation request, advance, settle, and frame attribution per animation are unavailable.

## Input and memory coverage

- **Ingress → socket.** `app/src/dev/idroid/panel/PanelView.java::onTouchEvent` hands eligible touches to `touch` and `send` on the UI thread. `touch` can consume splash, wake, or local gestures. It maps Android pointer IDs to finger slots and walks historical move samples. `timeOf` converts event time to uptime-based ns (millisecond precision where converted from milliseconds). `PanelLink.touch` queues a TIME packet when the timestamp changes and a TOUCH packet with slot, phase and normalized coordinates. Synthetic back gestures can carry zero. `PanelLink.writeLoop` writes and flushes on its writer thread. The connection plus finger/phase/time scopes evidence. IDs and timestamps can repeat. The socket write completes transport submission and the connection can drop queued packets.
- **Socket → guest queue.** `kernel/hostlink.cpp::touch_main` on the per-client input thread reads the full packet, reconstructs `Input` using the last TIME stamp and source fd, and calls the sink installed by IOKit. `kernel/iokit.cpp::input_from_host` handles source/slot ownership and `touch_from_host` builds the digitizer report. `hid_enqueue` checks that the guest mapped the shared data queue and supplied a notify port, copies the report and advances the tail if there is room, and can send a Mach notification. No queue or a full queue can drop a sample. A successful queue operation is a guest-delivery proxy through the fork-owned boundary. `touches_note` already summarizes arrival/stamped timing under frame logging. A zero origin can use receiver time. The guest dequeue/dispatch, reaction, damage, and production of a particular response frame are inaccessible. There is no input ID on `SwapEnd` or the Android display packet. The next frame can provide a named temporal proxy and cannot establish causal input response.
- **Memory.** `Kernel.killAll` provides an existing UID/exe inventory, built on the boot/stop worker before cleanup, with PID and scan uptime in ms. `kernel/proc.cpp`'s process table and `kernel/bsd_proc.cpp`'s process-query handlers expose guest/host process bookkeeping within the native guest group. `BootDiagnostics.summary` reads system-wide available/total bytes and thermal status for the dialog, formatted in MiB. Its roughly one-second UI refresh is active while the dialog is showing, with `SettingsActivity.onStart/onStop` controlling it. There is no periodic performance-session inventory or complete app/guest/GPU group PSS/RSS sample in this workflow. Per-process `/proc` readability, shared-page accounting, helper inclusion and long-running foreground coverage remain unverified on device.
- **Clock comparison.** The native display, swap and GPU record times above use monotonic ns where the code identifies that clock. MotionEvent uses uptime and can be coarser. `BootStats` and `ExitReport` use Android elapsed realtime, which includes suspend, and wall time serves for file mtime, ZIP names, build install stamps and report dates. C++ `steady_clock` supplies local durations where used. Cross-process comparisons must use a verified common domain or a measured conversion. Timing equality or proximity supplies no missing correlation ID.

## Logs and diagnostics retention

| Owner | Current size, rollover and archive boundary |
| --- | --- |
| `app/src/dev/idroid/panel/Gpu.java::{probe,start,launch}` | Fresh eligible probe attempts to delete `gpu-probe.log` once before trying drivers. The launch path appends merged streams. `Gpu.start` attempts to delete `gpu-host.log` before its launch loop when it reaches that setup path. No size rotation in these writers. Parse windows for readiness and detail are 65,536 bytes as above. |
| `app/src/dev/idroid/panel/Kernel.java::{boot,why}` and `kernel/log.cpp::{log_init,vlogf}` | New child launch redirects to `ikernel.log` with truncation. Kernel opens a separate append FD when stderr is a regular file. `vlogf` formats into a 4,608-byte buffer and writes a bounded line. The file grows during the run. `Kernel.why` reads the last 64 KiB for an exit explanation. |
| `BootStats.java`, `BootDiagnostics.java`, `ExitReport.java`, `IdroidApp.java` in the panel package | `Kernel.stats` retains current in-process boot counters/timestamps. The dialog renders them on demand. ExitReport keeps a single latest nonzero exit summary in preferences, with version/category/code, UTC minute and elapsed seconds. Java crash capture overwrites its report file and caps the report string sent by Intent at 180,000 characters before adding its truncation notice. These stores have separate lifetimes. |
| `app/src/dev/idroid/panel/LogShare.java::{collect,tail,logcat,crashReports}` | `collect` deletes prior files in `cache/logs` and writes a new time-named ZIP. `device.txt` has version name, device/setup facts and a one-level file listing with sizes and mtimes. `tail` seeks to the final 16 MiB per listed log/settings file, aligns to the next line when truncated and reads to EOF. A live file can grow past the original length during collection, so the seek window is not a hard ZIP size cap. Missing files are skipped. `logcat -d -v threadtime` is streamed into a 4 MiB tail ring for `logcat.txt`. The newest 30 files in each of the two guest crash directories are eligible, with a 1 MiB tail window apiece. ZIP close completes collection, and Android's chooser receives the content URI. There is no aggregate archive cap or structured performance entry. |

## B1-P v1 metrics schema

`kernel/diagnostics/b1p_metrics.h` and `app/src/dev/idroid/panel/B1Stats.java` define a
289,832-byte little-endian snapshot for one session. Its 40-byte header has four
32-bit fields (`B1PM` magic, `b1p_version`, byte size, clock ID), two 64-bit UUID
words (most significant first), a 32-bit snapshot state, and a reserved 32-bit
zero. Clock ID 1 denotes microseconds in Android's `CLOCK_MONOTONIC` domain.

The 128 metric slots are 2,264 bytes each. Fixed ID ranges begin at 0 (startup),
16 (icon), 32 (frame), 48 (animation), 64 (input), 80 (guest), 96 (GPU) and 112
(memory). Slot fields are 32-bit state and reason, then 64-bit counter, eligible,
observed, dropped, saturated, duration count, total µs, min µs, max µs, counts
strictly above 16,700 and 50,000 µs, overflow count, and 270 bucket counts.
State codes 0–5 are `unavailable`, `measured`, `sampled`, `estimated`,
`not_exercised`, and `incomplete`. State/reason and eligible/observed/dropped
counts carry coverage. Zero-initialized slots are unavailable with reason
`uninstrumented`. Empty histograms have unavailable extrema and percentiles.
Counter and total additions saturate at 2^63−1 and record saturation.

Buckets 0–255 cover inclusive 250 µs ranges from 0 through 63,999 µs. The next
14 cover `[64000 × 2^i, 64000 × 2^(i+1) − 1]` µs for `i = 0…13`. Values at
or above 1,048,576,000 µs use overflow. p50 and p95 use nearest rank and return
the inclusive interval of the bucket, or `[1048576000, max_us]` for overflow.
Frame and move timing use zero-based eligible ordinals divisible by 16. Gesture
starts and ends bypass sampling. Correlation capacity is 256 per class. The
schema has a dropped-record counter. The correlation tables and cross-process
publication protocol belong to their respective producer and transport briefs.
Updates require one writer per slot or external synchronization. A stable
snapshot is required for percentile reporting. Native compile-time checks cover
byte order, offsets, size and lock-free aligned 64-bit atomics. The APK workflow
runs the fixture that compares Java and native snapshot bytes.

## B1-P Android startup evidence

`B1Session` reserves a launch ID when `Kernel.boot` takes its new-launch path and
publishes it as `session_id` only after `ProcessBuilder.start()` returns. A launch
that fails first retains a separate failed-launch record and ID. The app process
holds any pending launch, the active session, the last session whose child ended
or was superseded, and the last failed launch. Activity recreation and link attachment reuse the
session for the corresponding `BootStats` and panel port. An app process attaching
to a guest it did not launch cannot reconstruct that guest's startup session.
Android UI and launch coordination run in the same app process. The guest child,
runtime GPU host, and relay remain separate processes.

The timeline uses integer microseconds from `System.nanoTime()`. The observed
Android process-start marker is the entry to `IdroidApp.onCreate`. Activity
creation is the entry to the first associated `MainActivity.onCreate`, when there
is one. The launch request is the decision to take the new-launch path after checking
for a reusable guest. The child-start marker is the return from `ProcessBuilder.start`.
Surface readiness records the panel surface callback and can precede the launch
request. CPU receipt is the first full frame packet observed by a link attached
to the launch. Unjoined GPU ingress and physical presentation have explicit
unavailable reasons. Setup's same-device preflight attempt ID is a one-time
in-process handoff at Start. It identifies setup evidence and carries no claim
about which runtime GPU configuration was selected.

Stage totals cover launch preparation, the guest-prep worker's asset/profile
calls, the synchronous `Gpu.start` call, the existing `guestPrep.join` wait,
and the guest `ProcessBuilder` launch. The GPU and guest-prep spans overlap.
`Gpu.start` includes its existing eligibility checks and retries. A missing end
or interrupted join has no fabricated duration. The display JNI samples
`CLOCK_MONOTONIC` between two Java clock reads and retains the raw nanosecond pair
and bracket. The bracket gives an offset interval for the sample. Cross-process
publication and on-device verification of that mapping are downstream work.

## B1-P icon coverage

`B1Stats.IconUnavailable` exposes the guest icon lifecycle, the five population
milestones, stage timing, and guest icon-cache outcomes for reports. SpringBoard
and its guest services own these boundaries. There is no stable icon or request
identity, authoritative expected count, or visibility signal at the fork-owned
boundary. The existing `GUEST_UI_READY` startup marker stays separate. Repeated
file operations add to the file counters and supply no population progress.

The native slots 20–31 cover only the `/var/mobile/Library/Caches/com.apple.IconsCache`
store under the configured guest root, including its `/private/var` spelling.
They record `open(2)` duration and return outcomes, the metadata lookup branch
in `do_stat`, and durations and error returns of existing `posix_fadvise` and
`madvise` calls that reach the store. The mmap advice measurement uses the
existing fd-path read and skips possibly truncated paths. Advice durations end
when the calls return. They have no evidence of storage reads or cache fills.
Other mapped image stores and generic assets are outside this scope.

Metadata results are positive hit, negative hit, miss after a table check, or
bypass when both tables decline the lookup. The mutable icon-store paths bypass
both tables with the current policy. The metadata hit rate uses classified
hits divided by hits plus misses and is unavailable without a classified
denominator. The lookup timing slot records eligible starts, observed durations
and dropped timings. The outcome counters record classified returns including
bypasses. A gap from eligible starts can include in-flight operations, since
the snapshot is stable per metric and there is no common cut across slots.
Each timing distribution has its own count. Open, lookup, and advice timings
have no shared request identity or end-to-end total.

## B1-P input coverage

The Android session records touch packets offered by `PanelLink`, including
synthetic panel touches, with all starts, ends and cancels and every 16th move
starting at ordinal zero. `input_event_to_android_us` uses MotionEvent's uptime
base and the `SystemClock.uptimeMillis()` reading at entry to
`PanelView.onTouchEvent`. It reports whole-millisecond differences in
microseconds. Synthetic touches have no Android event age. `input_clock_invalid`
is the ingress metric's dropped count for sampled invalid or future timestamps.
`input_events_coalesced_observed` counts forwarded historical pointer samples
from Android's move batches. It has no coverage of samples discarded before
dispatch. `input_bridge_queue_us` uses `System.nanoTime()` and a local token on
the existing outbound item, from queue offer preparation to writer dequeue.

The native socket independently samples touch packets with its own move ordinal.
`input_socket_to_guest_queue_us` starts at complete packet receipt and ends at
IOHID digitizer queue tail publication. Its selected and dropped counts cover
missing delivery and capacity overflow. `input_events_delivered` counts each
successful touch publication, including unsampled touches. Pointer-mode
translation, internally generated contact cleanup and guest dequeue are outside
this delivery count. The Android token never goes on the wire. The protocol's
reused slot and timestamps do not establish a unique join, so
`input_android_to_guest_us` is unavailable.

`Timeline.inputResponse` exposes `input_to_next_observed_frame_us` as an
estimated proxy from Android writer-queue enqueue to the next complete CPU
panel frame receipt on the same connection. Both timestamps come from the
same Java monotonic clock. GPU frames have no receipt identity here. Queue
and proxy pending records each have a capacity of 256 per session. Proxy
records expire at five seconds on input or frame activity, and remaining
records are retired on disconnect or session end. Counts retain expired and
otherwise dropped candidates. The proxy is separate from causal metrics and
has its own count and percentile intervals. `B1Stats.InputUnavailable`
provides reasons for missing causal stages, causal match and ambiguity counts,
and physical presentation. `unmatched` counts all sampled Android input
events without causal attribution, including proxy matches. No diagnostics
record stores input payloads.

## Build, tests and workflow

- **Authoritative APK lane.** `.github/workflows/apk.yml` uses `xcode-27` with full history/tags, builds ikernel via `scripts/build.sh`, guest components on the iOS SDK, GPU components via `scripts/build-gpu.sh`, then packages via `scripts/build-apk.sh`. Push triggers are `main` and `v*` tags. Pull requests and manual dispatch are supported. The push/PR path filter ignores Markdown-only edits. The job rejects missing-component warnings from packaging, uploads an APK plus SHA-256, and has a tag release job. Repository `ANDROID_KEYSTORE` is the stable signing source, with its absence fatal for tag releases. Local script signing uses `build/debug.keystore`, creating it when absent. The APK package is renamed `dev.adroid` at `aapt2 link`, its label is `A droid` in `app/AndroidManifest.xml`, and its code defaults to `git rev-list --count HEAD`. Version name comes from `git describe` with a fallback. `UpdateCheck.currentVersion` reads the installed version name. `device.txt` has no separate installed `versionCode` or revision field. The revision can be present in the version name depending on how the APK was produced.
- **Source inclusion.** `scripts/build-apk.sh` compiles Java under `app/src` and generated `R` sources using `javac --release 8`, then `d8`. It explicitly compiles `app/jni/{display,audio}.c` into `libidroidpanel.so` and `tools/display-relay.c` into `libidroidrelay.so`. The APK carries the ikernel executable as `libikernel.so`, with GPU executables/libraries and helper assets when built. `scripts/build.sh` uses CMake/Ninja and the NDK, with explicit `add_executable(ikernel …)` inputs in root `CMakeLists.txt`. `scripts/build-gpu.sh host` explicitly lists C++ sources under `gpu/host`, includes `kernel/`, and links the dependency library. The B1-P metrics header is compiled by the native schema fixture in `apk.yml`. Runtime consumption of the header begins with the shared transport. New compiled diagnostics sources need to be listed by each consuming build. `app/build.gradle.kts` and `.github/workflows/build-idroid.yml` form a separate Ubuntu Gradle and optional native lane on main/master pushes and PRs and manual dispatch. Gradle uses its own fixed version fields and app source sets. The macOS CLI lane supplies the required release identity.
- **Dependency ownership.** `gpu/sources.lock` pins reims-vgpu `abc5591f05303feed659d4236edfdef15c03aec7` and metal2vulkan `ea3ae5c095719234b213ec521b67e16b5dffc6d5`. `scripts/gpu-sources.sh` materializes patched dependency checkouts under ignored `work/src/`. Tracked patch files establish visible dependency boundaries, including the surface-copy acknowledgement and runtime floor. Driver/device selection, model-specific feature support, actual Vulkan `queue_submit`/`queue_present` work, runtime wait/fence/GPU internals and vendor driver execution remain dependency/platform-owned below the host calls and observable ring records. Existing failure lines and exported timing can be consumed without patch changes. Successful probe readiness cannot establish rendering during boot or performance on a phone.
- **Standalone checks.** `tests/android/` has plain Java `main` fixtures. `.github/workflows/test.yml` demonstrates targeted `javac --release 8` and `java -cp` on the host JVM. `scripts/test-host.sh` builds/runs native host tests in `tests/host/`; `scripts/test-guest.sh`, `scripts/test-abi.sh`, and `scripts/test-gpu.sh` cover guest, XNU ABI comparison and GPU workloads with their SDK, firmware and target prerequisites. `IDROID_TARGET=local` is supported for guest/host tests in the documented arm64 Linux setup. `scripts/test-gpu-patches.sh series|commits` uses its own working copies. `test.yml` runs on main and `ci/**` pushes, PRs and manual dispatch and ignores Markdown-only changes. `gpu-patches.yml` filters GPU source/patch/build paths and supports manual dispatch. B1-P fixtures can follow the host Java/native conventions under the proposed test root.
- **Change boundary.** `CONTRIBUTING.md` and `AGENTS.md` require clean-room source, applicable SPDX for new source files, and signed-off commits. This map is left uncommitted for mediator verification. No dedicated repository Markdown checker was found. The document can be checked for whitespace, tracked-path accuracy and alias coverage without an APK build.
