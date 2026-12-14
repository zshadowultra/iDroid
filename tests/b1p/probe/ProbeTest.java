// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

public final class ProbeTest {
    private static final int WINDOW = 32 * 1024;
    private static final long START = 100_000;
    private static final long END = 2_100_000;

    private interface Case {
        void run(Fixture f) throws Exception;
    }

    private static final class Fixture {
        final File record;
        final File log;
        final B1Probe probe;

        Fixture(Path dir) {
            record = dir.resolve("gpu-probe-parent.log").toFile();
            log = dir.resolve("gpu-probe.log").toFile();
            probe = fresh();
        }

        B1Probe fresh() {
            return new B1Probe(record, "10", "v1-2-gabc123", 1, START,
                    e -> { throw new AssertionError("writing evidence", e); });
        }

        String record() throws IOException {
            return new String(Files.readAllBytes(record.toPath()), StandardCharsets.UTF_8);
        }

        void output(B1Probe target, byte[] bytes, String identity) throws IOException {
            Files.write(log.toPath(), bytes);
            target.bindOutput(log, fd -> identity);
        }

        void output(String text) throws IOException {
            output(probe, text.getBytes(StandardCharsets.UTF_8), "fixture-output");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void contains(String actual, String expected) {
        check(actual.contains(expected), "missing: " + expected + "\nin: " + actual);
    }

    private static void excludes(String actual, String unwanted) {
        check(!actual.contains(unwanted), "unexpected: " + unwanted + "\nin: " + actual);
    }

    private static String field(String record, String key) {
        for (String line : record.split("\n")) {
            if (line.startsWith(key + "=")) return line.substring(key.length() + 1);
        }
        throw new AssertionError("missing field: " + key);
    }

    private static final Gpu.Attempt SYSTEM_FULL =
            new Gpu.Attempt(Gpu.Driver.SYSTEM, false, false, Gpu.Probe.YES);

    private static B1Probe.Child started(B1Probe probe) {
        B1Probe.Child child = probe.beforeLaunch(SYSTEM_FULL, START);
        probe.started(child);
        return child;
    }

    private static void refuse(B1Probe probe, B1Probe.State state, Boolean ended, Integer exit) {
        probe.observe(started(probe), state, state, END, ended, exit, null);
        probe.finish("REFUSED", "host_not_ready", END);
    }

    private static void launchFailed(Fixture f) throws IOException {
        B1Probe.Child child = f.probe.beforeLaunch(SYSTEM_FULL, START);
        f.probe.observe(child, B1Probe.State.LAUNCH_FAILED, null, END, null, null,
                new IOException("synthetic launch failure"));
        f.probe.finish("REFUSED", "launch_failed", END);
        String record = f.record();
        contains(record, "\nchild_started=no\n");
        contains(record, "state=launch_failed readiness=unavailable elapsed_ms=2 exit=na ended=unknown stuck=no");
        contains(record, "\nexception_category=IOException error_detail=synthetic launch failure\n");
        contains(record, "\ndetail_coverage=not_exercised\n");
    }

    private static void exited(Fixture f, int exit, String expected) throws IOException {
        refuse(f.probe, B1Probe.State.EXITED, true, exit);
        String record = f.record();
        contains(record, "\nchild_started=yes\n");
        contains(record, "state=exited readiness=exited elapsed_ms=2 exit=" + expected
                + " ended=yes stuck=no process_state=terminated");
        contains(record, "\noutcome=REFUSED\n");
        contains(record, "\nelapsed_us=2000\n");
    }

    private static void timeout(Fixture f, boolean ended) throws IOException {
        refuse(f.probe, B1Probe.State.TIMED_OUT, ended, ended ? 0 : null);
        String expected = ended ? "exit=0 ended=yes stuck=no process_state=terminated"
                : "exit=na ended=no stuck=yes process_state=alive";
        contains(f.record(), "state=timed_out readiness=timed_out elapsed_ms=2 " + expected);
    }

    private static void interrupted(Fixture f) throws IOException {
        B1Probe.Child child = started(f.probe);
        Thread.currentThread().interrupt();
        try {
            Thread.sleep(1);
            throw new AssertionError("sleep should have thrown an InterruptedException");
        } catch (InterruptedException e) {
            check(!Thread.currentThread().isInterrupted(), "sleep should clear the flag when it throws");
            f.probe.observe(child, B1Probe.State.INTERRUPTED, null, END, false, null, e);
            f.probe.finish("REFUSED", "interrupted", END);
            check(!Thread.currentThread().isInterrupted(), "evidence changed the cleared interrupt flag");
        } finally {
            Thread.interrupted();
        }
        contains(f.record(), "state=interrupted readiness=unavailable elapsed_ms=2 exit=na"
                + " ended=no stuck=unknown process_state=alive");
        contains(f.record(), "\nexception_category=InterruptedException ");
    }

    private static void emptyOutput(Fixture f) throws IOException {
        f.output("");
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        contains(f.probe.detail(), "state=exited");
        contains(f.record(), "detail_source=parent_evidence\ndetail_read=full\ndetail_reason=empty_output");
        contains(f.record(), "\ndetail_parent_fallback=yes\n");
    }

    private static void missingOutput(Fixture f) throws IOException {
        f.output("gpu-host: no graphics device (old file)\n");
        Files.delete(f.log.toPath());
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        contains(f.probe.detail(), "exit=23");
        excludes(f.probe.detail(), "old file");
        contains(f.record(), "\ndetail_reason=output_read_failed\ndetail_coverage=unavailable\n");
    }

    private static void largeOutput(Fixture f) throws IOException {
        byte[] refusal = ("reims-vgpu: fixture GPU: the device is below the runtime's floor: "
                + "it lacks VK_KHR_swapchain; VkPhysicalDeviceVulkan12Features.shaderOutputLayer\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] log = new byte[256 * 1024];
        Arrays.fill(log, (byte) 'x');
        log[log.length - refusal.length - 1] = '\n';
        System.arraycopy(refusal, 0, log, log.length - refusal.length, refusal.length);
        f.output(f.probe, log, "large-output");
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        contains(f.probe.detail(), "it lacks VK_KHR_swapchain; VkPhysicalDeviceVulkan12Features.shaderOutputLayer");
        contains(f.record(), "detail_source=child_output\ndetail_read=head_tail\ndetail_reason=available"
                + "\ndetail_coverage=sampled\ndetail_truncated=yes");
        excludes(f.probe.detail(), "xxxxxxxx");
    }

    private static void unknownPrefix(Fixture f) throws IOException {
        f.output("vendor-fallback: unreadable\u0007 /private/fixture/driver.so\n");
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        contains(f.probe.detail(), "vendor-fallback: unreadable [path]");
        contains(f.record(), "\ndetail_raw_fallback=yes\n");
        excludes(f.probe.detail(), "/private/fixture");
    }

    private static void splitUtf8(Fixture f) throws IOException {
        byte[] log = new byte[256 * 1024];
        Arrays.fill(log, (byte) 'x');
        byte[] head = "\ngpu-host: partial head 雪".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(head, 0, log, WINDOW - head.length + 1, head.length);
        byte[] tail = "\ngpu-host: partial tail 雪\ngpu-host: complete tail 雪\n".getBytes(StandardCharsets.UTF_8);
        int split = "\ngpu-host: partial tail ".getBytes(StandardCharsets.UTF_8).length + 1;
        System.arraycopy(tail, 0, log, log.length - WINDOW - split, tail.length);
        f.output(f.probe, log, "split-utf8");
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        contains(f.probe.detail(), "gpu-host: complete tail 雪");
        excludes(f.probe.detail(), "partial head");
        excludes(f.probe.detail(), "partial tail");
        excludes(f.probe.detail(), "\ufffd");
        contains(f.record(), "\ndetail_truncated=yes\n");
    }

    private static void cached(Fixture f) throws IOException {
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        String id = field(f.record(), "attempt_id");
        f.probe.cached(Runnable::run);
        f.probe.cached(Runnable::run);
        String record = f.record();
        contains(record, "\nattempt_id=" + id + "\n");
        contains(record, "gpu-probe: attempt id=" + id + " source=cached result=REFUSED");
        contains(record, "\ncached_lookup_count=2\n");
        check(record.split("gpu-probe: launch id=", -1).length == 2, "cache changed the launch count");
    }

    private static void twoAttempts(Fixture f) throws IOException {
        f.output("gpu-host: no graphics device (first-attempt-only)\n");
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        String first = field(f.record(), "attempt_id");
        contains(f.probe.detail(), "first-attempt-only");
        Runnable[] delayedCache = new Runnable[1];
        f.probe.cached(task -> delayedCache[0] = task);
        B1Probe second = f.fresh();
        String secondId = field(f.record(), "attempt_id");
        check(!first.equals(secondId), "fresh probe reused the attempt id");
        UUID.fromString(secondId);
        Files.delete(f.log.toPath());
        f.output(second, "gpu-host: no graphics device (second-attempt-only)\n"
                .getBytes(StandardCharsets.UTF_8), "new-output");
        refuse(second, B1Probe.State.EXITED, true, 0);
        delayedCache[0].run();
        contains(second.detail(), "second-attempt-only");
        excludes(second.detail(), "first-attempt-only");
        excludes(second.detail(), first);
        String record = f.record();
        contains(record, "\nattempt_id=" + secondId + "\n");
        excludes(record, first);
        excludes(record, "first-attempt-only");
    }

    private static void sensitive(Fixture f) throws IOException {
        StringBuilder output = new StringBuilder("gpu-host: no graphics device at /fixture/private/file "
                + "https://example.test/private Authorization: Bearer synthetic-credential\n");
        for (int i = 0; i < 12; i++) {
            output.append("gpu-host: stage marker ").append(i).append(' ');
            for (int j = 0; j < 200; j++) output.append("雪😀");
            output.append('\n');
        }
        output.append("gpu-host: header cookie=synthetic-cookie\n");
        output.append("gpu-host: loader token=synthetic-token\n");
        f.output(output.toString());
        refuse(f.probe, B1Probe.State.EXITED, true, 23);
        String record = f.record();
        String detail = "REFUSED" + f.probe.detail();
        contains(detail, "[path] [url] [redacted]");
        contains(detail, "gpu-host: header [redacted]");
        contains(detail, "gpu-host: loader [redacted]");
        for (String text : Arrays.asList(detail, record)) {
            for (String secret : Arrays.asList("/fixture/private/file", "example.test",
                    "synthetic-credential", "synthetic-cookie", "synthetic-token", "\ufffd")) {
                excludes(text, secret);
            }
        }
        check(detail.getBytes(StandardCharsets.UTF_8).length <= 2048, "detail exceeds byte cap");
        check(detail.split("\n").length <= 8, "detail exceeds line cap");
        for (String line : detail.split("\n")) check(line.length() <= 256, "line exceeds character cap");
        check(f.record.length() <= 16 * 1024, "parent record exceeds byte cap");
        contains(record, "\ndetail_truncated=yes\n");

        B1Probe byteBounded = f.fresh();
        StringBuilder dense = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            dense.append("gpu-host: stage ").append(i).append(' ');
            for (int j = 0; j < 220; j++) dense.append("雪");
            dense.append('\n');
        }
        f.output(byteBounded, dense.toString().getBytes(StandardCharsets.UTF_8), "dense-output");
        refuse(byteBounded, B1Probe.State.EXITED, true, 23);
        int detailBytes = ("REFUSED" + byteBounded.detail()).getBytes(StandardCharsets.UTF_8).length;
        check(detailBytes >= 2046 && detailBytes <= 2048, "multi-byte detail did not hit the byte cap");
        contains(f.record(), "\ndetail_truncated=yes\n");
    }

    private static void sevenChildren(Fixture f) throws IOException {
        // The phone matrix: every child represented, PanVK and the adapter distinct.
        Gpu.Attempt[] matrix = {
                new Gpu.Attempt(Gpu.Driver.TURNIP, false, false, Gpu.Probe.YES),
                SYSTEM_FULL,
                new Gpu.Attempt(Gpu.Driver.PANVK, false, false, Gpu.Probe.EXPERIMENTAL),
                new Gpu.Attempt(Gpu.Driver.SYSTEM, true, true, Gpu.Probe.APPS),
                new Gpu.Attempt(Gpu.Driver.TURNIP, true, false, Gpu.Probe.SERVICES),
                new Gpu.Attempt(Gpu.Driver.SYSTEM, true, false, Gpu.Probe.SERVICES),
                new Gpu.Attempt(Gpu.Driver.PANVK, true, false, Gpu.Probe.EXPERIMENTAL)};
        for (int i = 0; i < matrix.length; i++) {
            B1Probe.Child child = f.probe.beforeLaunch(matrix[i], START);
            f.probe.started(child);
            boolean last = i == matrix.length - 1;
            f.probe.observe(child, last ? B1Probe.State.READY : B1Probe.State.EXITED,
                    last ? B1Probe.State.READY : B1Probe.State.EXITED, END, true, last ? null : 1, null);
        }
        f.probe.finish("EXPERIMENTAL", "host_ready", END);
        String record = f.record();
        contains(record, "child=2 driver=system mode=YES floor=full adapt=false shim_requested=false");
        contains(record, "child=3 driver=panvk mode=EXPERIMENTAL floor=full adapt=false shim_requested=true");
        contains(record, "child=4 driver=system mode=APPS floor=small adapt=true shim_requested=true");
        contains(record, "child=6 driver=system mode=SERVICES floor=small adapt=false shim_requested=false");
        contains(record, "child=7 driver=panvk mode=EXPERIMENTAL floor=small");
        contains(record, "\nchild_attempted_count=7\nchild_recorded_count=7\nchild_omitted_count=0\n");
        check(record.getBytes(StandardCharsets.UTF_8).length <= 16 * 1024, "seven-child record bound");
    }

    private static void omittedChildren(Fixture f) throws IOException {
        for (int i = 0; i < B1Probe.MAX_CHILDREN + 1; i++) {
            B1Probe.Child child = f.probe.beforeLaunch(SYSTEM_FULL, START);
            f.probe.observe(child, B1Probe.State.EXITED, B1Probe.State.EXITED, END, true, 1, null);
        }
        f.probe.finish("REFUSED", "host_not_ready", END);
        String record = f.record();
        contains(record, "\nchild_attempted_count=" + (B1Probe.MAX_CHILDREN + 1)
                + "\nchild_recorded_count=" + B1Probe.MAX_CHILDREN + "\nchild_omitted_count=1\n");
        excludes(record, "child=" + (B1Probe.MAX_CHILDREN + 1) + " ");
        check(record.getBytes(StandardCharsets.UTF_8).length <= 16 * 1024, "omission record bound");
    }

    private static void run(String name, Case test) throws Exception {
        Path dir = Files.createTempDirectory("b1p-probe-");
        Fixture fixture = null;
        try {
            fixture = new Fixture(dir);
            test.run(fixture);
        } catch (AssertionError e) {
            throw new AssertionError(name, e);
        } finally {
            if (fixture != null) {
                Files.deleteIfExists(fixture.log.toPath());
                Files.deleteIfExists(fixture.record.toPath());
                Files.deleteIfExists(dir.resolve("gpu-probe-parent.log.new"));
            }
            Files.delete(dir);
        }
    }

    public static void main(String[] args) throws Exception {
        String[] names = {"launch exception", "exit 0", "exit 23", "timeout terminated",
                "timeout live", "interrupted wait", "empty output", "missing output", "256 KiB log",
                "unknown prefix", "split UTF-8", "cached result", "two attempts", "sensitive output", "seven children", "omitted children"};
        Case[] tests = {ProbeTest::launchFailed, f -> exited(f, 0, "0"), f -> exited(f, 23, "23"),
                f -> timeout(f, true), f -> timeout(f, false), ProbeTest::interrupted,
                ProbeTest::emptyOutput, ProbeTest::missingOutput, ProbeTest::largeOutput,
                ProbeTest::unknownPrefix, ProbeTest::splitUtf8, ProbeTest::cached,
                ProbeTest::twoAttempts, ProbeTest::sensitive, ProbeTest::sevenChildren, ProbeTest::omittedChildren};
        check(names.length == tests.length, "fixture name and test counts differ");
        for (int i = 0; i < tests.length; i++) run(names[i], tests[i]);
        System.out.println("B1-P probe: " + tests.length + " JVM fixtures passed");
    }
}
