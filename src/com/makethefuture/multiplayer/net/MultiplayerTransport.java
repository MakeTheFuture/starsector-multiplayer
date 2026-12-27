package com.makethefuture.multiplayer.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.Charset;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One established TCP link. Owns a reader thread and a writer thread (both
 * daemon threads) and two thread-safe queues:
 *  - inbound:  messages received from the partner (drained on the game thread)
 *  - outbound: messages queued by the game thread to be sent
 *
 * Uses only java.io streams (allowed in the sandbox), never the blocked file classes.
 */
public final class MultiplayerTransport {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Socket socket;
    /** 1.1.0 security (HIGH #7): hard queue caps per peer connection (prevents OOM DoS by malicious host or guest). */
    public static final int MAX_INBOUND_QUEUE = 4096;
    public static final int MAX_OUTBOUND_QUEUE = 4096;

    private final ConcurrentLinkedQueue<MultiplayerMessage> inbound = new ConcurrentLinkedQueue<MultiplayerMessage>();
    private final ConcurrentLinkedQueue<MultiplayerMessage> outbound = new ConcurrentLinkedQueue<MultiplayerMessage>();
    private final AtomicInteger inboundCount = new AtomicInteger(0);
    private final AtomicInteger outboundCount = new AtomicInteger(0);
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final Object writeLock = new Object();
    private volatile String closeReason = null;
    private volatile long lastReceivedMs = System.currentTimeMillis();
    private volatile long lastSentMs = System.currentTimeMillis();
    private final String remoteAddress;
    private volatile boolean autoReplyPing = false;
    /** 0.7.2: last ping RTT (ms) measured directly on the socket reader thread (bypasses 60 FPS frame wait). */
    private final AtomicLong lastMeasuredRttMs = new AtomicLong(-1L);
    /** Messages queued for sending, and messages written and flushed so far. */
    private final AtomicLong queuedToSend = new AtomicLong();
    private final AtomicLong flushed = new AtomicLong();
    /** 0.5.0: bytes written to / read from the connection, for the connection quality display. */
    private final AtomicLong bytesSent = new AtomicLong();
    private final AtomicLong bytesReceived = new AtomicLong();

    public MultiplayerTransport(Socket socket) throws IOException {
        this.socket = socket;
        this.remoteAddress = String.valueOf(socket.getRemoteSocketAddress());
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        Thread reader = new Thread(new Runnable() {
            public void run() { readLoop(); }
        }, "Multiplayer-LinkReader");
        Thread writer = new Thread(new Runnable() {
            public void run() { writeLoop(); }
        }, "Multiplayer-LinkWriter");
        reader.setDaemon(true);
        writer.setDaemon(true);
        reader.start();
        writer.start();
    }

    public String getRemoteAddress() { return remoteAddress; }
    public boolean isOpen() { return open.get(); }
    public String getCloseReason() { return closeReason; }
    public long getLastReceivedMs() { return lastReceivedMs; }
    public void setAutoReplyPing(boolean enabled) { this.autoReplyPing = enabled; }
    public long getLastMeasuredRttMs() { return lastMeasuredRttMs.get(); }

    /** Total bytes written to the connection so far. */
    public long getBytesSent() { return bytesSent.get(); }
    /** Total bytes read from the connection so far. */
    public long getBytesReceived() { return bytesReceived.get(); }
    /** Messages queued for sending that have not been written yet. */
    public long getPendingSendCount() { return Math.max(0L, queuedToSend.get() - flushed.get()); }
    /** Current inbound queue depth. */
    public int getInboundQueueSize() { return Math.max(0, inboundCount.get()); }
    /** Current outbound queue depth. */
    public int getOutboundQueueSize() { return Math.max(0, outboundCount.get()); }

    /** Queues a message to be sent. Safe from any thread. Closes connection if outbound cap is exceeded. */
    public void send(MultiplayerMessage m) {
        if (m == null || !open.get()) return;
        if (outboundCount.incrementAndGet() > MAX_OUTBOUND_QUEUE) {
            outboundCount.decrementAndGet();
            LOG.warn("Multiplayer: closing connection to " + remoteAddress
                    + " — outbound queue exceeded cap (" + MAX_OUTBOUND_QUEUE + ")");
            close("Outbound queue overflow");
            return;
        }
        queuedToSend.incrementAndGet();
        outbound.add(m);
        synchronized (writeLock) {
            writeLock.notifyAll();
        }
    }

    /** True once every message queued so far has been written to the connection and flushed. */
    public boolean allSent() {
        return flushed.get() >= queuedToSend.get();
    }

    /**
     * Waits (up to timeoutMs) until everything queued has been written and flushed, then closes.
     * Used after sending a rejection, so the other side receives it before the connection ends.
     * Call from a background thread, never the game thread.
     */
    public void closeAfterFlush(String reason, long timeoutMs) {
        long end = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (open.get() && !allSent() && System.currentTimeMillis() < end) {
            try { Thread.sleep(5); } catch (InterruptedException e) { break; }
        }
        // Everything is in the operating system's send buffer now; closing sends it before the end of the connection.
        try { Thread.sleep(20); } catch (InterruptedException ignored) {}
        close(reason);
    }

    /** Next received message, or null. Call from the game thread only. */
    public MultiplayerMessage poll() {
        MultiplayerMessage m = inbound.poll();
        if (m != null) inboundCount.decrementAndGet();
        return m;
    }

    private boolean enqueueInbound(MultiplayerMessage m) {
        if (inboundCount.incrementAndGet() > MAX_INBOUND_QUEUE) {
            inboundCount.decrementAndGet();
            LOG.warn("Multiplayer: closing connection from " + remoteAddress
                    + " — inbound queue exceeded cap (" + MAX_INBOUND_QUEUE + ")");
            close("Inbound queue overflow");
            return false;
        }
        inbound.add(m);
        return true;
    }

    public void close(String reason) {
        if (!open.compareAndSet(true, false)) return;
        closeReason = reason;
        try { socket.close(); } catch (IOException ignored) {}
        while (outbound.poll() != null) outboundCount.decrementAndGet();
        synchronized (writeLock) {
            writeLock.notifyAll();
        }
    }

    /** 1.1.0 security: warn once per connection when a line reaches 75% of the maximum line length. */
    public static final int LINE_HIGH_WATERMARK = MultiplayerProtocol.MAX_LINE_CHARS * 3 / 4;
    private static final long REJECT_LOG_INTERVAL_MS = 10_000L;
    private boolean lineWatermarkWarned = false;
    private long lastRejectLogMs = 0L;
    private int suppressedRejectLogs = 0;

    private void noteLineLength(String remote, int len) {
        if (!lineWatermarkWarned && len >= LINE_HIGH_WATERMARK) {
            lineWatermarkWarned = true;
            LOG.warn("Multiplayer: incoming line length high-watermark from " + remote + ": " + len
                    + " chars >= 75% of cap " + MultiplayerProtocol.MAX_LINE_CHARS);
        }
    }

    /** Rate-limited (10 s) one-line warning when a line exceeds the cap, with a suppressed count. */
    private void noteLineRejected(String remote, int len) {
        long now = System.currentTimeMillis();
        if (lastRejectLogMs != 0L && now - lastRejectLogMs < REJECT_LOG_INTERVAL_MS) {
            suppressedRejectLogs++;
            return;
        }
        LOG.warn("Multiplayer: rejected oversized line from " + remote + ": " + len + " chars > cap "
                + MultiplayerProtocol.MAX_LINE_CHARS + " (suppressed " + suppressedRejectLogs + " earlier)");
        lastRejectLogMs = now;
        suppressedRejectLogs = 0;
    }

    private static final org.apache.log4j.Logger LOG =
            org.apache.log4j.Logger.getLogger(MultiplayerTransport.class);

    private void readLoop() {
        try {
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[512];
            int bufLen = 0;
            byte[] chunk = new byte[4096];
            int n;
            while (open.get() && (n = in.read(chunk)) != -1) {
                bytesReceived.addAndGet(n);
                for (int i = 0; i < n; i++) {
                    byte b = chunk[i];
                    if (b == '\n') {
                        String line = new String(buf, 0, bufLen, UTF8);
                        bufLen = 0;
                        lastReceivedMs = System.currentTimeMillis();
                        MultiplayerMessage m = MultiplayerMessage.decode(line);
                        if (m != null) {
                            if (autoReplyPing && MultiplayerProtocol.PING.equals(m.type)) {
                                send(new MultiplayerMessage(MultiplayerProtocol.PONG).put("t", m.get("t", "0")));
                            } else if (MultiplayerProtocol.PONG.equals(m.type)) {
                                long sent = m.getLong("t", -1L);
                                if (sent > 0L) {
                                    long rtt = Math.max(0L, lastReceivedMs - sent);
                                    lastMeasuredRttMs.set(rtt);
                                    m.put("rtt", rtt);
                                }
                                if (!enqueueInbound(m)) return;
                            } else {
                                if (!enqueueInbound(m)) return;
                            }
                        }
                    } else {
                        if (bufLen >= MultiplayerProtocol.MAX_LINE_CHARS) {
                            noteLineRejected(remoteAddress, bufLen + 1);
                            close("Partner sent an oversized message");
                            return;
                        }
                        noteLineLength(remoteAddress, bufLen + 1);
                        if (bufLen == buf.length) {
                            int nextCap = Math.min(buf.length * 2, MultiplayerProtocol.MAX_LINE_CHARS);
                            byte[] grown = new byte[nextCap];
                            System.arraycopy(buf, 0, grown, 0, bufLen);
                            buf = grown;
                        }
                        buf[bufLen++] = b;
                    }
                }
            }
            close("Partner closed the connection");
        } catch (SocketException e) {
            close(open.get() ? "Connection lost" : closeReason);
        } catch (IOException e) {
            close("Connection error: " + e.getMessage());
        } catch (RuntimeException e) {
            close("Connection error: " + e);
        }
    }

    private void writeLoop() {
        try {
            OutputStream out = socket.getOutputStream();
            while (open.get()) {
                MultiplayerMessage m = outbound.poll();
                if (m != null) outboundCount.decrementAndGet();
                if (m == null) {
                    synchronized (writeLock) {
                        if (open.get() && outbound.isEmpty()) {
                            try { writeLock.wait(500); } catch (InterruptedException e) { return; }
                        }
                    }
                    continue;
                }
                byte[] data = (m.encode() + "\n").getBytes(UTF8);
                out.write(data);
                out.flush();
                bytesSent.addAndGet(data.length);
                flushed.incrementAndGet();
                lastSentMs = System.currentTimeMillis();
            }
        } catch (IOException e) {
            close(open.get() ? "Connection lost while sending" : closeReason);
        } catch (RuntimeException e) {
            close("Send error: " + e);
        }
    }
}
