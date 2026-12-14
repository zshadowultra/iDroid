<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# B1-P verification

## Evidence sources

The fork’s macOS `apk.yml` is the APK build gate. For the reviewed commit, check the workflow’s checkout SHA and the uploaded APK checksum. Check that the installed package is `dev.adroid`, the label is `A droid`, and the signing certificate matches the prior install. The expected version code is `git rev-list --count <commit>`. The expected version name comes from `git describe --tags --match 'v[0-9]*' <commit>` with the leading `v` removed, or `0.0-unknown` when there is no matching tag. If the version name omits the revision, use the workflow SHA and artifact checksum to establish the build identity.

The host integration runner compiles the app’s Java sources against Android API 36 and runs the production summary formatter, bounded parent record reader and archive writer. Each archive is named `synthetic-*`. It supplies fixture log files, device info and logcat text. The runner checks emitted fields, section order, preservation of the original probe log, ZIP entry names and sizes, repeated export, and rejection of false target eligibility. Synthetic ground truth can describe events beyond the production sources. It establishes expected reporting behavior for those cases. APK CI establishes buildability. Phone measurements require an actual Share logs ZIP from the matching diagnostic build.

```sh
sh tests/b1p/metrics/run.sh
ANDROID_HOME=/path/to/android-sdk sh tests/b1p/integration/run.sh
```

## Synthetic fixture ledger

Targets are `inconclusive` and ineligible in each fixture unless the table specifies otherwise. Field names use `section.key` notation.

| Fixture | Expected evidence and interpretation |
| --- | --- |
| 01. Launcher failure | `gpu_probe.child_started=no`, `child.1.state=launch_failed`, exit unavailable and detail `not_exercised`. A separate guest launcher failure has a launch request ID, no session ID, and `coverage.native.state=not_exercised`. The steady memory comparison is `not_exercised` for that guest failure. |
| 02. Nonzero exit with empty output | `gpu_probe.child.1.exit=23` and `process_state=terminated`. Child detail is unavailable. |
| 03. Timeout with and without termination | `gpu_probe.child.1.readiness=timed_out` in both variants. `ended`, `stuck`, and exit distinguish the terminated child from the child still observed alive. |
| 04. Failure after an initialization stage | `gpu_probe.detail_coverage=measured`. Selected lines carry the device-create stage and failure. |
| 05. Late floor refusal in a large log | `gpu_probe.detail_coverage=sampled`. The bounded selection retains the late floor line. |
| 06. Cached refusal | `gpu_probe.cache_status=cached_lookup_observed`, the lookup count increments, and the original attempt ID and elapsed time remain. |
| 07. CPU path and five-minute home population scenario | `gpu_runtime.gpu_software_frames.counter` and the sampled `frames.frame_software_cpu_composition_us` remain available with a refused probe. The reported five minutes end at the estimated home-ready marker. `icons.icon_population_complete_us.state=unavailable`. |
| 08. High trap volume with low hostlink activity | `guest.trap_dispatch.counter=750000` and `hostlink_requests.counter=7` are independent measured counts. |
| 09. Long icon queue and short decode | Synthetic ground truth is 4 s queued and 2 ms decoding. `icons.icon_queue_us` and `icon_decode_us` are unavailable. `icons_cache_file_open_us` has a measured 150 µs example. |
| 10. Successful GPU submissions with missing completion | `gpu_runtime.gpu_queue_publications.counter=90`. Completion state is incomplete and hardware submit success is unavailable. The exposed counter measures bridge queue publications. |
| 11. Animation production exceeds physical display | Synthetic ground truth has 20 displayed frames. The summary shows 100 produced and 80 submitted per second for Android boot art. Physical display count and rate are unavailable. |
| 12. Fast delivery with delayed verified response | Synthetic ground truth associates a 110 ms response with the input and would miss the 50 ms target. The exported `input_socket_to_guest_queue_us` samples a 1 ms delivery, with `input_event_to_present_us` unavailable at the production boundary. |
| 13. Next-frame proxy without causality | `input.input_to_next_observed_frame_us.state=estimated`, one sampled event is causally unmatched and causal matches are unavailable. |
| 14. Partial memory coverage | The sample row classifies PSS as incomplete. The observed peak is available and full-group sample count is zero. |
| 15. Interrupted benchmark | `coverage.sustained.state=incomplete`, 100 s of active time, and incomplete steady PSS coverage. |
| 16. Complete benchmark | `coverage.sustained.state=measured`, `sustained_active_us=600000000`. The 24 covered steady periods give a sampled 1,500,000 KiB full-group median and p95. The steady memory comparison is eligible and `met`. A variant with 24 samples in one period reports incomplete coverage and is ineligible. |
| 17. Stale probe or native evidence | `integrity.probe_session_join` reports rejection by build or attempt ID. The independent parent record stays in the archive. A mismatched snapshot presented to the formatter leaves `coverage.native.reason=stale_native_session_rejected` and its counters unavailable. The runtime mapping reader can reject a stale mapping earlier with `invalid_or_missing_metrics_mapping`. |
| 18. Saturation, correlation exhaustion and cap pressure | Trap saturation, frame correlation overflow and native drop counts survive both exports. `integrity.summary_truncated=true` and the omission count identify removed optional rows. Required families and populated distributions remain under 65,536 UTF-8 bytes. |
| Missing logs | `gpu-probe-parent.log` carries an unavailable record. Missing legacy log files are skipped, and `b1-performance.txt`, `device.txt` and `logcat.txt` remain in the ZIP. |

## Phone protocol

1. Install the diagnostic APK through the normal installation route using the project’s signing identity. Record the APK workflow SHA and checksum.
2. Open the app normally and allow home population to proceed.
3. Scroll, open applications and move through transitions as you normally would. The sustained window starts with the first qualifying primary touch forwarded on a connected panel after the readiness boundary. A connected touch can itself supply the readiness proxy.
4. Keep the guest foregrounded for at least ten minutes from that interaction. Only resumed MainActivity time outside picture-in-picture accrues. Settings and other background time can pause the clock. Check `coverage.sustained.state` and `sustained_active_us` in the ZIP.
5. Open Settings → Share logs once and save the ZIP.
6. Evaluate the entries using the ledger below.

A warm comparison requires a genuinely observed qualifying additional guest launch. Cache presence on the first run and reattachment to an already living guest do not establish warm-launch eligibility. In B1-P v1, guest icon-cache warmth and authoritative population completion remain unavailable.

## Phone ZIP ledger

1. Match `identity.build_version_code`, `build_version_name`, and `build_revision` when available to the reviewed artifact. Use `identity.summary_slot` and `session_id` to identify the launch summarized in the metric sections. Active takes precedence over previous, pending and failed launch. The other slots preserve launch identities and end reasons.
2. Check `integrity.probe_session_join` before attributing `gpu_probe` evidence to setup for that launch. `gpu-probe-parent.log` is the independent attempt record. `gpu-probe.log` and `gpu-host.log` are original logs with separate lifetimes. A cached lookup keeps the fresh attempt ID. A build match alone supplies no session relationship.
3. Read each metric’s `state` and `reason` along with its coverage. The four coverage values are eligible, observed, dropped and saturated. Where present, `durations` follows `coverage.metric_distribution_columns`. Percentiles are inclusive bucket intervals. Missing values are `unavailable` or carry an unavailable state. A measured zero has a declared source. Metric counts are cumulative for the selected launch. Phase deltas cover the declared Android counters. Native metrics are copied per slot with no shared cut across all processes. The JNI clock bracket records an offset interval. Phone clock agreement across all participants is unverified.
4. Read the startup home-ready marker as a proxy. Icon file opens, metadata lookups and advice calls describe only the specific icon-cache store and their host-side boundaries. Guest birth, exit and trap counts cover the fork-owned observation points. Software composition, GPU queue publication, command completion and Android canvas post each measure their named stages. A renderer route count or buffer submission cannot establish distinct physical display or hardware execution for an individual frame. Boot-art rates describe Android animation. Input queue delivery ends at digitizer queue publication. The next CPU frame proxy has no causal attribution.
5. Check the memory source flags, coverage, startup peak and sustained distributions. The steady memory comparison uses the full-group PSS median in the final 120 active seconds. It requires a stable full-group PSS sample in each of the 24 five-second periods of a complete 600-second sustained window. PSS is summed across the observed group with proportional shared-page accounting. RSS may count shared pages repeatedly. Unverified GPU helper enumeration, missing process reads or changing inventory can leave only partial observations.
6. Use `targets` for comparisons. Expect `inconclusive` for unavailable authoritative icon population, missing hardware execution joined to the frame boundary, missing distinct displayed animation frames and missing causal physical input response. An eligible sampled value is `met` or `missed` only when the relevant interval is wholly on one side of the threshold, accounting for the inclusive limit. Check the integrity fields for failures, stale data, saturation, drops and truncation before interpreting a missing value.

Device performance claims are pending until a real ZIP from the matching phone run is inspected.
