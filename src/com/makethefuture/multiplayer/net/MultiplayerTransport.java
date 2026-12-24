package com.makethefuture.multiplayer.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.Charset;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final ConcurrentLinkedQueue<MultiplayerMessage> inbound = new ConcurrentLinkedQueue<MultiplayerMessage>();
    private final ConcurrentLinkedQueue<MultiplayerMessage> outbound = new ConcurrentLinkedQueue<MultiplayerMessage>();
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

    /** Queues a message to be sent. Safe from any thread. */
    public void send(MultiplayerMessage m) {
        if (m == null || !open.get()) return;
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
        return inbound.poll();
    }

    public void close(String reason) {
        if (!open.compareAndSet(true, false)) return;
        closeReason = reason;
        try { socket.close(); } catch (IOException ignored) {}
        synchronized (writeLock) {
            writeLock.notifyAll();
        }
    }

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
                                inbound.add(m);
                            } else {
                                inbound.add(m);
                            }
                        }
                    } else {
                        if (bufLen >= MultiplayerProtocol.MAX_LINE_CHARS) {
                            close("Partner sent an oversized message");
                            return;
                        }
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
