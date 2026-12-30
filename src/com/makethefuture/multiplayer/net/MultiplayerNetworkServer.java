package com.makethefuture.multiplayer.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Iterator;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Host-side listener. Runs a daemon accept thread and supports up to maxPeers simultaneous
 * remote players (default 3 guests = 4 total players, configurable up to 7 guests = 8 players).
 * Extra connections beyond the cap are told the session is full and closed.
 */
public final class MultiplayerNetworkServer {
    private final int port;
    private volatile int maxPeers = 3;
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private volatile String bindError = null;
    private final CopyOnWriteArrayList<MultiplayerTransport> activePeers = new CopyOnWriteArrayList<MultiplayerTransport>();
    private final java.util.concurrent.ConcurrentLinkedQueue<MultiplayerTransport> accepted =
            new java.util.concurrent.ConcurrentLinkedQueue<MultiplayerTransport>();
    private final java.util.concurrent.CountDownLatch bound = new java.util.concurrent.CountDownLatch(1);
    private volatile int rejectedExtra = 0;
    public static final int MAX_PENDING_OVERFLOW = 4;
    private volatile boolean pendingHandshakesEnabled = false;
    private final java.util.Set<MultiplayerTransport> overflowPeers =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<MultiplayerTransport, Boolean>());

    /** Lets a small, bounded number of extra sockets handshake; the session enforces the actual player cap. */
    public void setPendingHandshakesEnabled(boolean enabled) {
        pendingHandshakesEnabled = enabled;
    }

    public boolean isOverflowPeer(MultiplayerTransport t) {
        return t != null && overflowPeers.contains(t);
    }

    public MultiplayerNetworkServer(int port) {
        this(port, 3);
    }

    public MultiplayerNetworkServer(int port, int maxPeers) {
        this.port = port;
        setMaxPeers(maxPeers);
    }

    public void setMaxPeers(int maxPeers) {
        this.maxPeers = Math.max(1, Math.min(7, maxPeers));
    }

    public int getMaxPeers() { return maxPeers; }

    /** Starts listening. Returns false if the port could not be opened. */
    public synchronized boolean start() {
        if (running) return true;
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            ss.setSoTimeout(500);
            serverSocket = ss;
        } catch (IOException e) {
            bindError = e.getMessage() == null ? e.toString() : e.getMessage();
            bound.countDown();
            return false;
        }
        running = true;
        bound.countDown();
        Thread t = new Thread(new Runnable() {
            public void run() { acceptLoop(); }
        }, "Multiplayer-HostListener");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public boolean isRunning() { return running; }
    public String getBindError() { return bindError; }
    public int getPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : port;
    }

    private void pruneClosed() {
        for (Iterator<MultiplayerTransport> it = activePeers.iterator(); it.hasNext(); ) {
            MultiplayerTransport t = it.next();
            if (t == null || !t.isOpen()) {
                activePeers.remove(t);
                if (t != null) overflowPeers.remove(t);
            }
        }
    }

    /** Back-compat helper: sets or clears the primary active peer. */
    public void setActive(MultiplayerTransport t) {
        pruneClosed();
        if (t == null) {
            activePeers.clear();
        } else if (!activePeers.contains(t)) {
            activePeers.add(t);
        }
    }

    public void removePeer(MultiplayerTransport t) {
        if (t != null) {
            activePeers.remove(t);
            overflowPeers.remove(t);
        }
    }

    public int activePeerCount() {
        pruneClosed();
        return activePeers.size();
    }

    public MultiplayerTransport pollAccepted() { return accepted.poll(); }

    public int drainRejectedExtra() {
        int n = rejectedExtra;
        rejectedExtra = 0;
        return n;
    }

    private void acceptLoop() {
        while (running) {
            Socket s;
            try {
                s = serverSocket.accept();
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                if (running) bindError = e.getMessage();
                break;
            }
            try {
                pruneClosed();
                boolean overflow = activePeers.size() >= maxPeers;
                if (overflow && (!pendingHandshakesEnabled || activePeers.size() >= maxPeers + MAX_PENDING_OVERFLOW)) {
                    reject(s, "full");
                    rejectedExtra++;
                    continue;
                }
                MultiplayerTransport t = new MultiplayerTransport(s);
                if (overflow) overflowPeers.add(t);
                activePeers.add(t);
                accepted.add(t);
            } catch (IOException e) {
                try { s.close(); } catch (IOException ignored) {}
            }
        }
        running = false;
    }

    private void reject(Socket s, String reason) {
        try {
            s.setTcpNoDelay(true);
            MultiplayerMessage m = new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", reason);
            s.getOutputStream().write((m.encode() + "\n").getBytes("UTF-8"));
            s.getOutputStream().flush();
        } catch (IOException ignored) {
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    public synchronized void stop() {
        running = false;
        activePeers.clear();
        overflowPeers.clear();
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) {}
        }
        serverSocket = null;
    }
}
