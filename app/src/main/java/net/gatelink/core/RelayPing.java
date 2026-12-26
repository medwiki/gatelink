package net.gatelink.core;

import net.gatelink.core.Directory.Relay;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One user-requested TCP connect time per advertised endpoint. Sends no application data. */
public final class RelayPing implements AutoCloseable {
    public interface Listener {
        /** Called on a worker. Post the result to the UI and return promptly. */
        void result(Relay relay, int millis);
    }

    private static final int WORKERS = 4, TIMEOUT_MS = 1200, MAX_ROWS = 512;
    private static final Pattern DDNS = Pattern.compile(
            "(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.opengw\\.net");

    private final Listener listener;
    private final Supplier<Socket> sockets;
    private final Socket[] active = new Socket[WORKERS];
    private final List<Map.Entry<InetSocketAddress, List<Relay>>> jobs;
    private int next;
    private boolean started, closed;

    public RelayPing(List<Relay> rows, Listener listener) {
        this(rows, listener, () -> new Socket(Proxy.NO_PROXY));
    }

    // Tests inject sockets, keeping the same destination checks as the app.
    RelayPing(List<Relay> rows, Listener listener, Supplier<Socket> sockets) {
        this.listener = Objects.requireNonNull(listener);
        this.sockets = Objects.requireNonNull(sockets);
        if (rows.size() > MAX_ROWS) throw new IllegalArgumentException("Too many directory entries");
        Map<InetSocketAddress, List<Relay>> grouped = new LinkedHashMap<>();
        for (Relay row : rows) {
            // Duplicate rows share one measurement. Invalid endpoints form a no-I/O group.
            grouped.computeIfAbsent(endpoint(row), ignored -> new ArrayList<>()).add(row);
        }
        jobs = new ArrayList<>(grouped.entrySet());
    }

    private static InetSocketAddress endpoint(Relay row) {
        if (row.host == null || !DDNS.matcher(row.host).matches() || row.port < 1 || row.port > 65535
                || row.ip == null || !Directory.publicIp(row.ip)) return null;
        String[] octets = row.ip.split("\\.");
        byte[] raw = new byte[4];
        for (int i = 0; i < raw.length; i++) raw[i] = (byte) Integer.parseInt(octets[i]);
        try {
            // Construct directly from validated bytes. Never ask DNS to resolve a directory field.
            return new InetSocketAddress(InetAddress.getByAddress(raw), row.port);
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** Starts at most once. Closing before start also cancels the batch. */
    public synchronized void start() {
        if (started || closed) return;
        started = true;
        for (int i = 0; i < Math.min(WORKERS, jobs.size()); i++) {
            int slot = i;
            Thread worker = new Thread(() -> run(slot), "GateLink-Ping-" + i);
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void run(int slot) {
        while (true) {
            Map.Entry<InetSocketAddress, List<Relay>> job;
            synchronized (this) {
                if (closed || next == jobs.size()) return;
                job = jobs.get(next++);
            }
            int ms = job.getKey() == null ? -1 : measure(slot, job.getKey());
            for (Relay row : job.getValue()) {
                synchronized (this) {
                    if (closed) return;
                    listener.result(row, ms);
                }
            }
        }
    }

    private int measure(int slot, InetSocketAddress address) {
        try (Socket socket = sockets.get()) {
            synchronized (this) {
                if (closed) return -1;
                active[slot] = socket;
            }
            long start = System.nanoTime();
            socket.connect(address, TIMEOUT_MS);
            return (int) Math.max(1, (System.nanoTime() - start + 500_000L) / 1_000_000L);
        } catch (IOException | SecurityException unavailable) {
            return -1;
        } finally {
            synchronized (this) { active[slot] = null; }
        }
    }

    /** Discard pending work and actively unblock any connect calls in progress. */
    @Override public void close() {
        Socket[] pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = active.clone();
        }
        for (Socket socket : pending) {
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
    }
}
