package com.makethefuture.multiplayer.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Officer (Join) side connector. Each connection attempt runs on its own
 * short-lived daemon thread so the game never waits on the network.
 * Results are handed to the game thread through queues.
 */
public final class MultiplayerNetworkClient {
    private final String host;
    private final int port;
    private final int timeoutMs;
    private final ConcurrentLinkedQueue<MultiplayerTransport> connected = new ConcurrentLinkedQueue<MultiplayerTransport>();
    private final ConcurrentLinkedQueue<String> failures = new ConcurrentLinkedQueue<String>();
    private volatile boolean connecting = false;
    private volatile boolean cancelled = false;

    public MultiplayerNetworkClient(String host, int port, int timeoutMs) {
        this.host = host;
        this.port = port;
        this.timeoutMs = timeoutMs;
    }

    public boolean isConnecting() { return connecting; }

    /** Starts one connection attempt unless one is already running. */
    public synchronized void connectAsync() {
        if (connecting || cancelled) return;
        connecting = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(host, port), timeoutMs);
                    if (cancelled) {
                        s.close();
                        return;
                    }
                    connected.add(new MultiplayerTransport(s));
                } catch (IOException e) {
                    try { s.close(); } catch (IOException ignored) {}
                    failures.add(e.getMessage() == null ? e.toString() : e.getMessage());
                } catch (RuntimeException e) {
                    failures.add(String.valueOf(e));
                } finally {
                    connecting = false;
                }
            }
        }, "Multiplayer-JoinConnect");
        t.setDaemon(true);
        t.start();
    }

    public MultiplayerTransport pollConnected() { return connected.poll(); }
    public String pollFailure() { return failures.poll(); }

    public void cancel() {
        cancelled = true;
    }
}
