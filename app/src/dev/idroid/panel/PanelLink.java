// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames, the panel's power
 * state and the motion sensors iOS wants come in, touches, button changes and the sensors'
 * samples (MotionSensors) go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    /** The port a system serves the link on unless another program has it (Kernel.panelPort). */
    static final int PORT = 27042;
    private static final int FRAME = 0x42464449;         // 'IDFB'
    private static final int DIRTY_FRAME = 0x44464449;   // 'IDFD'
    private static final int DIRTY_ENABLE = 0x52444449;  // 'IDDR'
    static final int POWER = 0x57504449;  // 'IDPW': also the first thing a server sends
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int POINTER = 0x54504449;  // 'IDPT'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    static final int POINTER_ABSOLUTE = 1;
    /** HID usage pages. */
    static final int PAGE_KEYBOARD = 0x07, PAGE_CONSUMER = 0x0C;
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = 0x30, USAGE_VOLUME_UP = 0xE9, USAGE_VOLUME_DOWN = 0xEA;
    /** A watch's Digital Crown, pressed (a phone's Home button). */
    static final int USAGE_HOME = 0x40;
    // Media keys of the consumer page (HID Usage Tables, 15).
    static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_PLAY_PAUSE = 0xCD, USAGE_MUTE = 0xE2;

    interface Listener {
        /** A frame: width * height RGBA pixels in `pixels` (valid until the call returns). */
        void onFrame(int width, int height, ByteBuffer pixels);
        /** A dirty row band [y0, y0 + dirtyHeight) of RGBA pixels (valid until the call returns). */
        default void onDirtyFrame(int width, int height, int y0, int dirtyHeight, ByteBuffer pixels) {
            if (y0 == 0 && dirtyHeight == height) onFrame(width, height, pixels);
        }
        void onPower(boolean on);
        /** How often iOS draws at most, a second: what this screen should refresh at. */
        void onRefreshRate(int hz);
        void onConnection(PanelLink source, boolean connected);
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;
    private final LinkedBlockingQueue<Object> outgoing = new LinkedBlockingQueue<>();

    private static final class TimedTouch {
        final byte[] bytes;
        final long token;

        TimedTouch(byte[] bytes, long token) {
            this.bytes = bytes;
            this.token = token;
        }
    }
    private volatile boolean running = true;
    private boolean started;
    private int port = PORT;
    private volatile Socket socket;
    private long touchTime;  // the time the server has for the touches and samples that follow
    private boolean firstTouch;
    private B1Session benchmark;  // assigned before starting the reader
    private volatile boolean ringer = true;  // the ring/silent switch: at ring (ringer())
    private volatile boolean ringerSet;      // true once ringer() has recorded the phone's mode
    private Thread reader, writer;

    PanelLink(Listener listener, android.content.Context context) {
        this.listener = listener;
        this.context = context;
    }

    synchronized void start(int port, B1Session benchmark) {
        if (!running || started || port <= 0) return;
        this.port = port;
        this.benchmark = benchmark;
        started = true;
        sensors = new MotionSensors(context, this);
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void stop() {
        Socket s;
        Thread r, w;
        MotionSensors ms;
        synchronized (this) {
            running = false;
            s = socket;
            r = reader;
            w = writer;
            ms = sensors;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (r != null) r.interrupt();
        if (w != null) w.interrupt();
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    void touch(long nanos, int finger, int phase, float x, float y) {
        touch(nanos, finger, phase, x, y, -1, false);
    }

    synchronized void touch(long nanos, int finger, int phase, float x, float y,
                            long receivedUptimeMs, boolean history) {
        // iOS can miss the first orientation during startup. Without a fresh sample,
        // AssistiveTouch can wait for the phone to turn before opening its menu.
        if (firstTouch && phase == DOWN) {
            firstTouch = false;
            sensors.refreshOrientation();
        }
        if (nanos != touchTime) {
            touchTime = nanos;
            send(packet(TIME).putLong(nanos).putLong(0));
        }
        byte[] bytes = packet(TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y).array();
        boolean connected = socket != null;
        long now = benchmark == null ? 0 : B1Session.nowUs();
        boolean trackedGesture = benchmark != null && connected && receivedUptimeMs >= 0 && phase != MOVE;
        if (trackedGesture && phase == DOWN) benchmark.panelGesture(this, finger, phase, now);
        long token = benchmark == null ? 0 : benchmark.input.enqueue(this, connected,
                phase == MOVE, phase == CANCEL, history, nanos, receivedUptimeMs, now);
        if (connected) outgoing.offer(token == 0 ? bytes : new TimedTouch(bytes, token));
        if (trackedGesture && phase != DOWN) benchmark.panelGesture(this, finger, phase, now);
    }

    /** True when outgoing input packets are backed up; callers may drop intermediate historical MOVE samples. */
    boolean isMoveBacklogged() {
        return outgoing.size() > 4;
    }

    /** Pointer movement (relative pixels, or normalized 0..1 with POINTER_ABSOLUTE) and button mask. */
    synchronized void pointer(long nanos, int buttons, int flags, float x, float y) {
        time(nanos);
        send(packet(POINTER).putInt(buttons).putInt(flags).putFloat(x).putFloat(y));
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    synchronized void sensor(long nanos, int sensor, float x, float y, float z) {
        // Drop frequent samples when the writer falls behind touches. Keep orientation
        // events since the next one may not arrive until the phone turns.
        if (sensor != MotionSensors.ORIENTATION && outgoing.size() > 8) return;
        time(nanos);
        send(packet(SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z));
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    synchronized void deviceMotion(long nanos, float[] m) {
        if (outgoing.size() > 8) return;
        time(nanos);
        ByteBuffer b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION);
        for (float v : m) b.putFloat(v);
        send(b.putInt(0));
    }

    private void time(long nanos) {
        if (nanos != touchTime) {
            touchTime = nanos;
            send(packet(TIME).putLong(nanos).putLong(0));
        }
    }

    void key(int usage, boolean down) {
        hidKey(PAGE_CONSUMER, usage, down);
    }

    /** Sends a HID key press/release on any usage page (0x07 keyboard, 0x0C consumer). */
    void hidKey(int page, int usage, boolean down) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(down ? 1 : 0).putInt(0));
    }

    /** The ring/silent switch's position: at ring, or at silent. Each new server is told it. */
    void ringer(boolean ring) {
        if (ringerSet && ringer == ring) return;
        ringer = ring;
        ringerSet = true;
        sendRinger();
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(ringer ? 1 : 0).putInt(0));
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units. */
    void wheel(float turn) {
        wheel(turn, 0f);
    }

    void wheel(float dy, float dx) {
        send(packet(WHEEL).putFloat(dy).putFloat(dx).putInt(0).putInt(0));
    }

    private static ByteBuffer packet(int magic) {
        return ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic);
    }

    private void send(ByteBuffer packet) {
        if (socket != null) outgoing.offer(packet.array());
    }

    private void readLoop() {
        ByteBuffer pixels = null;
        byte[] header = new byte[16];
        while (running) {
            boolean notified = false;
            try (Socket s = new Socket()) {
                s.setReceiveBufferSize(4 * 1024 * 1024);
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    outgoing.clear();
                    if (benchmark != null) benchmark.input.discard(this);
                    touchTime = 0;
                    firstTouch = true;
                    socket = s;
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0));
                // Opt into dirty-strip frame updates ('IDFD') so partial UI updates skip unchanged rows.
                send(packet(DIRTY_ENABLE).putInt(1).putInt(0).putInt(0).putInt(0));
                sendRinger();
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt(), c = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
                    } else if (magic == SENSOR_RATE) {
                        sensors.rate(a, b);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        long byteSize = (long) a * b * 4L;
                        if (byteSize > 268_435_456L) throw new IOException("frame too large");
                        int size = (int) byteSize;
                        if (pixels == null || pixels.capacity() < size) pixels = ByteBuffer.allocate(size);
                        in.readFully(pixels.array(), 0, size);
                        if (benchmark != null) {
                            benchmark.input.frameReceived(this, B1Session.nowUs());
                            benchmark.panelFrameReceived();
                        }
                        pixels.clear();
                        pixels.limit(size);
                        listener.onFrame(a, b, pixels);
                    } else if (magic == DIRTY_FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        int y0 = c & 0xFFFF;
                        int dirtyH = (c >>> 16) & 0xFFFF;
                        if (dirtyH <= 0 || y0 + dirtyH > b) {
                            throw new IOException("invalid dirty strip y0=" + y0 + " h=" + dirtyH + " total=" + b);
                        }
                        long byteSize = (long) a * dirtyH * 4L;
                        if (byteSize > 268_435_456L) throw new IOException("dirty frame too large");
                        int size = (int) byteSize;
                        if (pixels == null || pixels.capacity() < size) pixels = ByteBuffer.allocate(size);
                        in.readFully(pixels.array(), 0, size);
                        pixels.clear();
                        pixels.limit(size);
                        listener.onDirtyFrame(a, b, y0, dirtyH, pixels);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                sensors.off();
                synchronized (this) {
                    socket = null;
                    if (benchmark != null) {
                        benchmark.input.disconnect(this, B1Session.nowUs());
                        benchmark.panelDisconnected(this);
                    }
                }
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private byte[] packetBytes(Object item) {
        if (!(item instanceof TimedTouch)) return (byte[]) item;
        TimedTouch timed = (TimedTouch) item;
        benchmark.input.dequeue(timed.token, B1Session.nowUs());
        return timed.bytes;
    }

    private void writeLoop() {
        try {
            byte[] batch = new byte[4096];
            while (running) {
                try {
                    byte[] first = packetBytes(outgoing.take());
                    Socket s = socket;
                    if (s == null) continue;
                    OutputStream out = s.getOutputStream();
                    int len = 0;
                    byte[] next = first;
                    while (next != null) {
                        if (len + next.length > batch.length) {
                            if (len > 0) {
                                out.write(batch, 0, len);
                                len = 0;
                            }
                            if (next.length > batch.length) {
                                out.write(next);
                                next = packetBytes(outgoing.poll());
                                continue;
                            }
                        }
                        System.arraycopy(next, 0, batch, len, next.length);
                        len += next.length;
                        next = packetBytes(outgoing.poll());
                    }
                    if (len > 0) out.write(batch, 0, len);
                    out.flush();
                } catch (InterruptedException e) {
                    return;
                } catch (IOException e) {
                    // The reader notices the broken connection and reconnects.
                }
            }
        } finally {
            if (benchmark != null) benchmark.input.discard(this);
        }
    }
}
