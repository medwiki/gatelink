package net.gatelink.core;

import net.gatelink.core.Directory.Relay;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** No network access. All connect calls use fake sockets, even for valid directory fixtures. */
public final class RelayPingTest {
    private static Relay row(String ip, int port) {
        return new Relay("public-vpn-85.opengw.net", ip, "Japan", port, 12, 5, 120, false);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            check(latch.await(3, TimeUnit.SECONDS), message);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private abstract static class FakeSocket extends Socket {
        @Override public abstract void connect(SocketAddress address, int timeout) throws IOException;
        @Override public OutputStream getOutputStream() { throw new AssertionError("Unexpected payload"); }
    }

    private static void results() {
        List<Relay> rows = new ArrayList<>();
        Relay ok = row("219.100.37.81", 1919);
        Relay duplicate = row(ok.ip, ok.port);
        Relay refused = row("219.100.37.115", 443);
        Relay timeout = row("219.100.37.127", 1800);
        Collections.addAll(rows, ok, duplicate, refused, timeout);
        for (String bad : new String[]{"127.0.0.1", "10.0.0.1", "172.18.0.1", "192.168.1.2",
                "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1", "203.0.113.25",
                "127.1", "localhost", "example.org", "219.100.37.081", "::1", null})
            rows.add(row(bad, 443));
        rows.add(row(ok.ip, 0));
        rows.add(row(ok.ip, 65536));
        rows.add(new Relay("example.org", ok.ip, "Japan", 443, -1, -1, 0, false));
        List<Relay> snapshot = new ArrayList<>(rows);
        CountDownLatch done = new CountDownLatch(rows.size());
        Map<Relay, Integer> values = new ConcurrentHashMap<>();
        List<String> attempts = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger closed = new AtomicInteger();
        Thread caller = Thread.currentThread();
        try (RelayPing batch = new RelayPing(rows, (relay, ms) -> {
            check(Thread.currentThread() != caller, "Callback ran on caller thread");
            check(values.put(relay, ms) == null, "Duplicate callback");
            done.countDown();
        }, () -> new FakeSocket() {
            @Override public void connect(SocketAddress address, int timeoutMs) throws IOException {
                InetSocketAddress endpoint = (InetSocketAddress) address;
                check(!endpoint.isUnresolved(), "Unresolved address");
                check(timeoutMs > 0 && timeoutMs <= 2000, "Unbounded timeout");
                attempts.add(endpoint.getAddress().getHostAddress() + ":" + endpoint.getPort());
                if (endpoint.getPort() == refused.port) throw new ConnectException();
                if (endpoint.getPort() == timeout.port) throw new SocketTimeoutException();
            }
            @Override public void close() throws IOException { closed.incrementAndGet(); super.close(); }
        })) {
            rows.clear();
            batch.start();
            batch.start();
            await(done, "Missing relay results");
        }
        check(attempts.size() == 3 && closed.get() == 3, "Duplicate attempts or leaked sockets");
        for (Relay row : List.of(ok, refused, timeout))
            check(attempts.contains(row.ip + ":" + row.port), "Wrong directory endpoint");
        check(values.get(ok) >= 1 && values.get(ok).equals(values.get(duplicate)), "Expected one measurement");
        for (Relay row : snapshot)
            if (row != ok && row != duplicate) check(values.get(row) == -1, "Failed endpoint reported up");
    }

    private static void cancellation() {
        List<Relay> rows = new ArrayList<>();
        for (int i = 1; i <= 12; i++) rows.add(row("219.100.37." + i, 443));
        AtomicInteger attempts = new AtomicInteger(), results = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(4), exited = new CountDownLatch(4);
        List<Thread> workers = Collections.synchronizedList(new ArrayList<>());
        RelayPing batch = new RelayPing(rows, (relay, ms) -> results.incrementAndGet(), () -> new FakeSocket() {
            final CountDownLatch closed = new CountDownLatch(1);
            @Override public void connect(SocketAddress address, int timeout) throws IOException {
                attempts.incrementAndGet();
                workers.add(Thread.currentThread());
                entered.countDown();
                await(closed, "Cancellation did not close the socket");
                exited.countDown();
                throw new ConnectException("Cancelled");
            }
            @Override public void close() throws IOException { closed.countDown(); super.close(); }
        });
        batch.start();
        await(entered, "Did not start four workers");
        batch.close();
        batch.close();
        batch.start();
        await(exited, "Workers did not unblock");
        for (Thread worker : new ArrayList<>(workers)) {
            try { worker.join(1000); } catch (InterruptedException e) { throw new AssertionError(e); }
            check(!worker.isAlive(), "Cancelled worker remained alive");
        }
        check(attempts.get() == 4 && results.get() == 0, "Cancellation leaked work or callbacks");
    }

    // Exercise the platform TCP stack while keeping every connection inside the lab.
    private static void loopback() throws IOException {
        InetAddress local=InetAddress.getByAddress(new byte[]{127,0,0,1});
        try (ServerSocket server=new ServerSocket(0,1,local)) {
            server.setSoTimeout(3000);
            AtomicInteger time=new AtomicInteger();
            CountDownLatch returned=new CountDownLatch(1);
            Relay relay=row("219.100.37.81",server.getLocalPort());
            try (RelayPing batch=new RelayPing(List.of(relay),(r,ms)->{
                time.set(ms);
                returned.countDown();
            },()->new Socket() {
                @Override public void connect(SocketAddress destination,int millis) throws IOException {
                    int port=((InetSocketAddress)destination).getPort();
                    super.connect(new InetSocketAddress(local,port),millis);
                }
            })) {
                batch.start();
                try (Socket connection=server.accept()) {
                    connection.setSoTimeout(3000);
                    check(connection.getInputStream().read()==-1,"Unexpected probe data");
                }
                await(returned,"Missing loopback timing");
                check(time.get()>0,"Missing successful TCP connect time");
            }
        }
    }

    public static void main(String[] args) throws IOException {
        loopback();
        results();
        cancellation();
        System.out.println("RelayPingTest passed");
    }
}
