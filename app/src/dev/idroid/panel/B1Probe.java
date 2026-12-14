// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parent evidence for one fresh Setup probe, including its driver retries. */
final class B1Probe {
    private static final int MAX_RECORD_BYTES = 16 * 1024;
    /** Bounded child evidence; attempts past this are counted, not stored. */
    static final int MAX_CHILDREN = 16;
    static final String PARENT_ENTRY = "gpu-probe-parent.log";

    /** Atomic parent record, read once for both ZIP entries, independent of the child log. */
    static Snapshot snapshot(File home) {
        File file = new File(home, PARENT_ENTRY);
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[MAX_RECORD_BYTES];
            int used = 0;
            while (used < bytes.length) {
                int n = input.read(bytes, used, bytes.length - used);
                if (n < 0) break;
                used += n;
            }
            if (input.read() != -1) return new Snapshot(null, "parent_record_oversized");
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, used)).toString();
            if (!text.startsWith("gpu-probe: attempt id=") || !text.endsWith("\n"))
                return new Snapshot(null, "parent_record_invalid");
            return new Snapshot(text, null);
        } catch (java.io.FileNotFoundException ignored) {
            return new Snapshot(null, "parent_record_missing_or_inaccessible");
        } catch (IOException | RuntimeException ignored) {
            return new Snapshot(null, "parent_record_read_failed");
        }
    }

    static final class Snapshot {
        final String text, reason;

        private Snapshot(String text, String reason) {
            this.text = text;
            this.reason = reason;
        }

        // Keep the report on the same immutable attempt record as the archive entry.
        String[] lines() { return text == null ? new String[0] : text.split("\n"); }

        String archiveText() {
            return text == null ? "b1p_version=1\nstate=unavailable\nreason=" + reason + '\n' : text;
        }
    }
    private static final Pattern REVISION = Pattern.compile("-[0-9]+-g([0-9a-f]+)(?:-dirty)?$");
    private static final Object FILE_LOCK = new Object();
    private static final int WINDOW = 32 * 1024;
    private static final int MAX_DETAIL_BYTES = 2 * 1024;
    private static final int MAX_DETAIL_LINES = 8;
    private static final int MAX_LINE_CHARS = 256;
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern AUTH = Pattern.compile(
            "(?i)\\b(?:authorization|proxy-authorization|cookie|set-cookie)\\s*[:=].*$"
                    + "|\\b(?:bearer|basic)\\s+[^\\s,;]+");
    private static final Pattern VALUE = Pattern.compile(
            "(?:\\b[A-Z_][A-Z0-9_]*=|(?i:\\b[\\w.-]{0,96}(?:token|secret|password|passwd|api[-_]?key|"
                    + "credential|auth|session[-_]?id|private[-_]?key)[\\w.-]{0,96}[\\\"']?\\s*[:=]\\s*|"
                    + "--(?:env|token|secret|password|api[-_]?key|credential)(?:\\s+|=))).*$");
    private static final Pattern URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\\\"']+");
    private static final Pattern PATH = Pattern.compile(
            "\"(?:/|~/|(?i:[a-z]:\\\\))[^\"]+\"|'(?:/|~/|(?i:[a-z]:\\\\))[^']+'"
                    + "|(?<![\\w/])/(?![\\s/])[^\\s]+|(?i:[a-z]:\\\\)[^\\s]+|~/[^\\s]+");
    private static final Pattern FLOOR = Pattern.compile(
            "below the runtime(?:'s)? floor: it lacks|\\b(?:missing|lacks) (?:a )?required\\b"
                    + "|\\bmissing requirements?\\b");
    private static final Pattern INIT_FAILURE = Pattern.compile(
            "no graphics device|not the device, or not wire version|did not take driver_ready"
                    + "|\\b(?:cannot|could not|failed to|unable to) (?:create|initiali[sz]e|init)\\b"
                    + "|\\b(?:device[- ]creat(?:e|ion)|initiali[sz]ation|init)\\b.*\\b(?:fail\\w*|error|refused)\\b");

    enum State {
        READY("ready"), LAUNCH_FAILED("launch_failed"), EXITED("exited"), TIMED_OUT("timed_out"),
        INTERRUPTED("interrupted"), WAIT_FAILED("wait_failed"), UNKNOWN("unknown");

        final String label;

        State(String label) { this.label = label; }
    }

    private final File file;
    private final Consumer<Exception> onWriteFailure;
    private final String id = UUID.randomUUID().toString();
    private final String header;
    private final long launchMonoNs;
    private final List<Child> children = new ArrayList<>(4);
    private int childrenAttempted, childrenOmitted;
    private String result = "pending";
    private String reason = "probe_in_progress";
    private File output;
    private FileIdentity stat;
    private String outputIdentity = "unavailable";
    private String outputReason = "output_identity_unavailable";
    private boolean outputMayGrow;
    private String detailSource = "unavailable";
    private String detailMode = "unavailable";
    private String detailReason = "probe_in_progress";
    private String detail = "";
    private boolean detailTruncated, rawFallback, parentFallback;
    private long elapsedUs;
    private long cachedCount, cachedUtcMs;
    private boolean cacheWriteScheduled;

    B1Probe(File file, String versionCode, String versionName, long launchUtcMs, long launchMonoNs,
            Consumer<Exception> onWriteFailure) {
        this.file = file;
        this.onWriteFailure = onWriteFailure;
        this.launchMonoNs = launchMonoNs;
        String name = clean(versionName);
        Matcher match = REVISION.matcher(name);
        String revision = match.find() ? match.group(1) : "unavailable";
        String identity = versionCode + "/" + name;
        header = "gpu-probe: attempt id=" + id + " source=fresh build=" + identity
                + "\nb1p_version=1\nattempt_id=" + id
                + "\nbuild_version_code=" + versionCode + "\nbuild_version_name=" + name
                + "\nbuild_revision=" + revision + "\nlaunch_utc_ms=" + launchUtcMs
                + "\nlaunch_mono_ns=" + launchMonoNs + "\nmonotonic_scope=parent_process\n";
        persist(false);
    }

    String attemptId() { return id; }

    Child beforeLaunch(Gpu.Attempt attempt, long nowNs) {
        Child child = new Child(++childrenAttempted, attempt, nowNs);
        if (children.size() < MAX_CHILDREN) children.add(child);
        else childrenOmitted++;
        persist(false);
        return child;
    }

    void started(Child child) {
        child.started = "yes";
        persist(false);
    }

    interface FileIdentity {
        String read(FileDescriptor fd) throws IOException;
    }

    void bindOutput(File log, FileIdentity stat) {
        if (outputReason.equals("output_replaced") || outputReason.equals("output_identity_read_failed")) return;
        try (FileInputStream in = new FileInputStream(log)) {
            String identity = stat.read(in.getFD());
            if (output != null && !outputIdentity.equals(identity)) {
                outputReason = "output_replaced";
                output = null;
                outputIdentity = "unavailable";
            } else {
                output = log;
                this.stat = stat;
                outputIdentity = identity;
            }
        } catch (IOException | RuntimeException e) {
            outputReason = "output_identity_read_failed";
            output = null;
            outputIdentity = "unavailable";
        }
    }

    void outputResetFailed() {
        outputReason = "prior_output_could_not_be_removed";
    }

    void observe(Child child, State state, State readiness, long nowNs, Boolean ended, Integer exit,
                 Exception failure) {
        if (state == State.LAUNCH_FAILED) child.started = "no";
        child.state = state;
        child.readiness = readiness;
        child.elapsedUs = (nowNs - child.startNs) / 1_000;
        child.ended = ended;
        child.exit = exit;
        if ("yes".equals(child.started) && !Boolean.TRUE.equals(ended)) outputMayGrow = true;
        if (failure != null) {
            child.errorCategory = failure.getClass().getSimpleName();
            child.error = clean(failure.getMessage());
        }
        persist(false);
    }

    void finish(String result, String reason, long nowNs) {
        this.result = result;
        this.reason = reason;
        this.elapsedUs = (nowNs - launchMonoNs) / 1_000;
        selectDetail();
        persist(false);
    }

    String detail() { return detail; }

    void cached(Executor executor) {
        synchronized (this) {
            if (cachedCount < Long.MAX_VALUE) cachedCount++;
            cachedUtcMs = System.currentTimeMillis();
            if (cacheWriteScheduled) return;
            cacheWriteScheduled = true;
        }
        try {
            executor.execute(this::persistCache);
        } catch (RuntimeException e) {
            synchronized (this) { cacheWriteScheduled = false; }
            onWriteFailure.accept(e);
        }
    }

    private void persistCache() {
        while (true) {
            long count;
            synchronized (this) { count = cachedCount; }
            persist(true);
            synchronized (this) {
                if (count == cachedCount) {
                    cacheWriteScheduled = false;
                    return;
                }
            }
        }
    }

    private String cacheFields() {
        synchronized (this) {
            String fields = "cached_lookup_count=" + cachedCount + "\ncached_lookup_utc_ms="
                    + (cachedCount == 0 ? "unavailable" : cachedUtcMs) + "\n";
            if (cachedCount == 0) return fields;
            return fields + "gpu-probe: attempt id=" + id + " source=cached result=" + result + "\n";
        }
    }

    private void persist(boolean cached) {
        synchronized (FILE_LOCK) {
            File fresh = new File(file.getPath() + ".new");
            try {
                // A delayed cache update can never replace a newer attempt's record.
                if (cached && !ownsRecord()) return;
                byte[] bytes = record().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_RECORD_BYTES) throw new IOException("probe record exceeds limit");
                try (FileOutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                    out.getFD().sync();
                }
                if (!fresh.renameTo(file)) throw new IOException("cannot replace probe record");
            } catch (IOException | RuntimeException e) {
                onWriteFailure.accept(e);
                try { fresh.delete(); }
                catch (SecurityException ignored) { }
            }
        }
    }

    private boolean ownsRecord() throws IOException {
        byte[] prefix = ("gpu-probe: attempt id=" + id + " ").getBytes(StandardCharsets.UTF_8);
        try (FileInputStream in = new FileInputStream(file)) {
            for (byte b : prefix) if (in.read() != (b & 0xff)) return false;
            return true;
        }
    }

    private String record() {
        String started = "pending";
        for (Child child : children) {
            started = child.started;
            if ("yes".equals(started)) break;
        }
        if (children.isEmpty() && !"pending".equals(result)) started = "no";
        StringBuilder data = new StringBuilder(header)
                .append("child_started=").append(started).append('\n')
                .append("outcome=").append(result).append('\n')
                .append("outcome_reason=").append(reason).append('\n')
                .append("elapsed_us=").append("pending".equals(result) ? "unavailable" : elapsedUs).append('\n')
                .append("output_identity=").append(outputIdentity).append('\n')
                .append("detail_source=").append(detailSource).append('\n')
                .append("detail_read=").append(detailMode).append('\n')
                .append("detail_reason=").append(detailReason).append('\n')
                .append("detail_coverage=").append(detailCoverage()).append('\n')
                .append("detail_truncated=").append(yesNo(detailTruncated)).append('\n')
                .append("detail_raw_fallback=").append(yesNo(rawFallback)).append('\n')
                .append("detail_parent_fallback=").append(yesNo(parentFallback)).append('\n')
                .append(cacheFields())
                .append("child_attempted_count=").append(childrenAttempted).append('\n')
                .append("child_recorded_count=").append(children.size()).append('\n')
                .append("child_omitted_count=").append(childrenOmitted).append('\n');
        for (Child child : children) {
            data.append("gpu-probe: launch id=").append(id).append(child.identity())
                    .append(" child_started=").append(child.started).append('\n');
            if (child.state != null) {
                data.append(outcomeLine(child)).append(" elapsed_us=").append(child.elapsedUs).append('\n');
            }
            if (child.errorCategory != null) data.append("exception_category=").append(child.errorCategory)
                    .append(" error_detail=").append(child.error).append('\n');
        }
        if (!detail.isEmpty()) {
            for (String line : detail.substring(1).split("\n")) data.append("detail_line=").append(line).append('\n');
        }
        return data.toString();
    }

    private String detailCoverage() {
        if ("pending".equals(result)) return "incomplete";
        if (children.isEmpty() || "launch_failed".equals(detailReason)) return "not_exercised";
        if (!"available".equals(detailReason)) return "unavailable";
        if (outputMayGrow) return "incomplete";
        return "head_tail".equals(detailMode) ? "sampled" : "measured";
    }

    private String outcomeLine(Child child) {
        String processState = child.ended == null ? "unavailable" : child.ended ? "terminated" : "alive";
        String stuck = processStuck(child);
        return "gpu-probe: outcome id=" + id + child.identity() + " state=" + child.state.label
                + " readiness=" + (child.readiness == null ? "unavailable" : child.readiness.label)
                + " elapsed_ms=" + child.elapsedUs / 1_000 + " exit=" + (child.exit == null ? "na" : child.exit)
                + " ended=" + yesNo(child.ended) + " stuck=" + stuck + " process_state=" + processState;
    }

    private static String processStuck(Child child) {
        if (Boolean.TRUE.equals(child.ended) || child.state == State.LAUNCH_FAILED) return "no";
        // An interrupted or failed wait can leave a live child before its cleanup deadline.
        if (child.state == State.INTERRUPTED || child.state == State.WAIT_FAILED) return "unknown";
        return yesNo(child.ended == null ? null : !child.ended);
    }

    private static String yesNo(Boolean value) {
        if (value == null) return "unknown";
        return value ? "yes" : "no";
    }

    private void selectDetail() {
        Set<String> floor = new LinkedHashSet<>(), init = new LinkedHashSet<>();
        Set<String> stage = new LinkedHashSet<>(), raw = new LinkedHashSet<>();
        for (String line : readOutput()) {
            String printable = sanitize(line);
            if (printable.isEmpty()) continue;
            String lower = printable.toLowerCase(Locale.ROOT);
            if (FLOOR.matcher(lower).find()) floor.add(printable);
            else if (INIT_FAILURE.matcher(lower).find()) init.add(printable);
            else if (lower.startsWith("gpu-probe:") || lower.startsWith("gpu-host:")
                    || lower.startsWith("reims-vgpu:") || lower.startsWith("metal2vulkan:")) {
                // Keep the last occurrence of a repeated stage in chronological order.
                stage.remove(printable);
                stage.add(printable);
            } else {
                raw.add(printable);
            }
        }
        if (detailReason.equals("available") && floor.isEmpty() && init.isEmpty()
                && stage.isEmpty() && raw.isEmpty()) detailReason = "no_printable_output";

        Set<String> selected = new LinkedHashSet<>();
        selected.addAll(floor);
        selected.addAll(init);
        boolean specificChild = !selected.isEmpty();
        if (children.isEmpty()) {
            selected.add("gpu-probe: attempt id=" + id + " outcome=" + result + " reason=" + reason);
        }
        for (int i = children.size() - 1; i >= 0; i--) {
            Child child = children.get(i);
            if (child.state != null) selected.add(outcomeLine(child));
            if (child.errorCategory != null) {
                selected.add("gpu-probe: " + child.errorCategory + ": " + child.error);
            }
        }
        List<String> stages = new ArrayList<>(stage);
        for (int i = stages.size() - 1; i >= 0; i--) selected.add(stages.get(i));
        int rawStart = selected.size();
        if (!specificChild && stages.isEmpty()) selected.addAll(raw);

        parentFallback = !specificChild;
        if (specificChild) detailSource = "child_output";
        else detailSource = "parent_evidence";
        StringBuilder body = new StringBuilder();
        int bytes = result.getBytes(StandardCharsets.UTF_8).length, lines = 1;
        int index = 0;
        for (String line : selected) {
            if (lines == MAX_DETAIL_LINES || bytes + 1 >= MAX_DETAIL_BYTES) {
                detailTruncated = true;
                break;
            }
            String bounded = clip(line, MAX_LINE_CHARS, MAX_DETAIL_BYTES - bytes - 1);
            if (bounded.length() < line.length()) detailTruncated = true;
            if (bounded.isEmpty()) break;
            body.append('\n').append(bounded);
            bytes += 1 + bounded.getBytes(StandardCharsets.UTF_8).length;
            lines++;
            if (index++ >= rawStart) rawFallback = true;
        }
        detail = body.toString();
    }

    private List<String> readOutput() {
        List<String> lines = new ArrayList<>();
        if (output == null) {
            detailReason = outputReason;
            if (children.isEmpty()) detailReason = reason;
            else if (children.size() == 1 && children.get(0).state == State.LAUNCH_FAILED
                    && outputReason.equals("output_identity_unavailable")) detailReason = "launch_failed";
            return lines;
        }
        try (RandomAccessFile in = new RandomAccessFile(output, "r")) {
            if (!outputIdentity.equals(stat.read(in.getFD()))) {
                detailReason = "output_replaced";
                return lines;
            }
            long size = in.length();
            if (size <= 2 * WINDOW) {
                detailMode = "full";
                readSlice(in, 0, (int) size, false, outputMayGrow, lines);
            } else {
                detailMode = "head_tail";
                detailTruncated = true;
                readSlice(in, 0, WINDOW, false, true, lines);
                long tail = size - WINDOW;
                in.seek(tail - 1);
                boolean partialStart = in.read() != '\n';
                readSlice(in, tail, WINDOW, partialStart, outputMayGrow, lines);
            }
            detailReason = size == 0 ? "empty_output" : "available";
        } catch (IOException | RuntimeException e) {
            lines.clear();
            detailReason = "output_read_failed";
        }
        return lines;
    }

    private void readSlice(RandomAccessFile in, long offset, int length, boolean partialStart,
                           boolean partialEnd, List<String> lines) throws IOException {
        byte[] bytes = new byte[length];
        in.seek(offset);
        in.readFully(bytes);
        int start = 0;
        for (int end = 0; end <= length; end++) {
            if (end < length && bytes[end] != '\n') continue;
            if (end == length && partialEnd && end > start) detailTruncated = true;
            if (!partialStart && (end < length || !partialEnd) && end > start) {
                try {
                    lines.add(StandardCharsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(bytes, start, end - start)).toString());
                } catch (CharacterCodingException e) {
                    detailTruncated = true;
                }
            }
            partialStart = false;
            start = end + 1;
        }
    }

    private static String sanitize(String text) {
        if (text == null) return "";
        String line = CONTROL.matcher(text.replace('\t', ' ')).replaceAll("");
        line = AUTH.matcher(line).replaceAll("[redacted]");
        line = VALUE.matcher(line).replaceAll("[redacted]");
        line = URL.matcher(line).replaceAll("[url]");
        return PATH.matcher(line).replaceAll("[path]").trim();
    }

    static boolean failureLine(String line) {
        String lower = line.toLowerCase(java.util.Locale.ROOT);
        return FLOOR.matcher(lower).find() || INIT_FAILURE.matcher(lower).find()
                || line.contains("VK_ERROR_") || line.startsWith("gpu-host: cannot listen")
                || line.startsWith("gpu-host: --driver:") || line.startsWith("gpu-host: probe-failed:");
    }

    static String clean(String text) {
        if (text == null) return "unavailable";
        return clip(sanitize(text), MAX_LINE_CHARS, MAX_DETAIL_BYTES);
    }

    private static String clip(String text, int characters, int bytes) {
        int end = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int next = end + Character.charCount(cp);
            int width = cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (next > characters || width > bytes) break;
            bytes -= width;
            end = next;
        }
        return text.substring(0, end);
    }

    static final class Child {
        private final int index;
        private final Gpu.Attempt attempt;
        private final long startNs;
        private String started = "pending";
        private State state, readiness;
        private long elapsedUs;
        private Boolean ended;
        private Integer exit;
        private String errorCategory, error;

        private Child(int index, Gpu.Attempt attempt, long startNs) {
            this.index = index;
            this.attempt = attempt;
            this.startNs = startNs;
        }

        private String identity() {
            return " child=" + index + " driver=" + attempt.driver.id + " mode=" + attempt.probe
                    + " floor=" + (attempt.small ? "small" : "full") + " adapt=" + attempt.adapt
                    + " shim_requested=" + attempt.shimRequested();
        }
    }
}
