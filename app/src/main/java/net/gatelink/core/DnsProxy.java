package net.gatelink.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Per-VPN DNS forwarder. Intercepts only packets for the synthetic resolver.
 * Upstream sockets use a numeric target and the tunnel's local IPv4 address.
 * Never protect these sockets or exclude this app from the VPN.
 */
public final class DnsProxy implements Closeable {
    public static final String VIRTUAL = "192.0.2.53";
    public interface Sink { void write(byte[] ipv4) throws IOException; }

    private static final int MTU = 1350, TIMEOUT = 4500;
    private static final int DNS_MAX = 65535, HTTP_MAX = 16384;
    private static final byte[] VIP = parseIp(VIRTUAL).getAddress();
    private final InetAddress client;
    private final byte[] clientBytes;
    private final Sink sink;
    private final Resolver resolver;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            6, 6, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private final Set<Closeable> pending = new HashSet<>();
    private final Map<Integer, Flow> tcp = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    public DnsProxy(String mode, String endpoint, String bootstrap, String clientIp, Sink sink) {
        this(clientIp, sink, new Upstream(mode, endpoint, bootstrap));
    }

    // Package-private so the complete TUN side can be tested without network access.
    interface Resolver { byte[] ask(DnsProxy owner, byte[] query, boolean tcpClient) throws IOException; }

    DnsProxy(String clientIp, Sink sink, Resolver resolver) {
        client = parseIp(clientIp);
        clientBytes = client.getAddress();
        if (clientIp.equals(VIRTUAL)) throw new IllegalArgumentException("DNS address conflicts with VPN lease");
        this.sink = sink;
        this.resolver = resolver;
        workers.allowCoreThreadTimeOut(true);
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public static void validate(String mode, String endpoint, String bootstrap) {
        new Upstream(mode, endpoint, bootstrap);
    }

    private static InetAddress parseIp(String s) {
        if (s == null || s.length() > 15 || !s.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))
            throw new IllegalArgumentException("Enter a numeric IPv4 address");
        String[] parts = s.split("\\.");
        byte[] ip = new byte[4];
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255 || (parts[i].length() > 1 && parts[i].startsWith("0")))
                throw new IllegalArgumentException("Invalid IPv4 address");
            ip[i] = (byte) n;
        }
        if (ip[0] == 0 || ip[0] == 127 || (ip[0] & 255) >= 224)
            throw new IllegalArgumentException("Enter a unicast IPv4 address");
        try { return InetAddress.getByAddress(ip); }
        catch (UnknownHostException e) { throw new AssertionError(e); }
    }

    private static final class Upstream implements Resolver {
        final String mode, host, path;
        final InetAddress address;
        final int port;

        Upstream(String mode, String endpoint, String bootstrap) {
            this.mode = mode;
            if (endpoint == null || endpoint.isEmpty() || endpoint.length() > 2048)
                throw new IllegalArgumentException("Enter a DNS endpoint");
            if ("UDP".equals(mode)) {
                address = parseIp(endpoint);
                host = path = null;
                port = 53;
            } else if ("DoT".equals(mode)) {
                host = endpoint;
                address = parseIp(bootstrap);
                port = 853;
                path = null;
            } else if ("DoH".equals(mode)) {
                URI uri;
                try { uri = URI.create(endpoint); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("Invalid DoH URL"); }
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                        || uri.getUserInfo() != null || uri.getFragment() != null
                        || uri.getPort() == 0 || uri.getPort() > 65535
                        || !endpoint.equals(uri.toASCIIString()))
                    throw new IllegalArgumentException("Use an HTTPS URL with an ASCII hostname and path");
                host = uri.getHost();
                port = uri.getPort() < 0 ? 443 : uri.getPort();
                path = (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                        + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
                address = parseIp(bootstrap);
            } else {
                throw new IllegalArgumentException("Unsupported DNS mode");
            }
            if (Arrays.equals(VIP, address.getAddress()))
                throw new IllegalArgumentException("Choose an address other than the virtual DNS server");
            if (host != null) {
                if (host.length() > 253 || !host.matches("[A-Za-z0-9.-]+")
                        || host.indexOf('.') <= 0 || host.matches("[0-9.]+"))
                    throw new IllegalArgumentException("Enter a DNS hostname, e.g. dns.google");
                for (String label : host.split("\\.", -1))
                    if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-"))
                        throw new IllegalArgumentException("Invalid DNS hostname");
            }
        }

        @Override public byte[] ask(DnsProxy owner, byte[] q, boolean tcpClient) throws IOException {
            if (address.equals(owner.client)) throw new IOException("Resolver matches VPN address");
            InetSocketAddress local = new InetSocketAddress(owner.client, 0);
            InetSocketAddress remote = new InetSocketAddress(address, port);
            // DNS over TCP is used only for the plain resolver's TCP retry.
            if ("UDP".equals(mode) && !tcpClient) {
                try (DatagramSocket socket = new DatagramSocket(null)) {
                    ScheduledFuture<?> timer = owner.track(socket);
                    try {
                        socket.setSoTimeout(TIMEOUT);
                        socket.bind(local);
                        socket.connect(remote);
                        socket.send(new DatagramPacket(q, q.length, remote));
                        DatagramPacket p = new DatagramPacket(new byte[DNS_MAX], DNS_MAX);
                        socket.receive(p);
                        return Arrays.copyOf(p.getData(), p.getLength());
                    } finally { owner.untrack(socket, timer); }
                }
            }
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                ScheduledFuture<?> timer = owner.track(socket);
                try {
                    socket.bind(local);
                    socket.connect(remote, TIMEOUT);
                    socket.setSoTimeout(TIMEOUT);
                    socket.setTcpNoDelay(true);
                    if ("UDP".equals(mode)) return framed(socket, q);
                    SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                    // The supplied hostname is for SNI and identity verification. The connected
                    // socket already has its numeric destination, so there is no DNS recursion.
                    try (SSLSocket tls = (SSLSocket) factory.createSocket(socket, host, port, true)) {
                        SSLParameters params = tls.getSSLParameters();
                        params.setEndpointIdentificationAlgorithm("HTTPS");
                        params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                        if (path != null) params.setApplicationProtocols(new String[]{"http/1.1"});
                        tls.setSSLParameters(params);
                        tls.setSoTimeout(TIMEOUT);
                        tls.startHandshake();
                        if (path == null) return framed(tls, q);
                        return post(tls, q);
                    }
                } finally { owner.untrack(socket, timer); }
            }
        }

        private static byte[] framed(Socket socket, byte[] q) throws IOException {
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(q.length);
            out.write(q);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            byte[] answer = new byte[in.readUnsignedShort()];
            in.readFully(answer);
            return answer;
        }

        private byte[] post(Socket socket, byte[] q) throws IOException {
            String head = "POST " + path + " HTTP/1.1\r\nHost: " + host + (port == 443 ? "" : ":" + port)
                    + "\r\nAccept: application/dns-message\r\nContent-Type: application/dns-message"
                    + "\r\nContent-Length: " + q.length + "\r\nConnection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            // RFC 8484 §4.1 recommends a zero ID in the HTTP request.
            byte[] wire = q.clone();
            put16(wire, 0, 0);
            out.write(wire);
            out.flush();
            byte[] answer = readHttp(socket.getInputStream());
            if (answer.length < 12 || u16(answer, 0) != 0) throw new IOException("Invalid DoH response ID");
            put16(answer, 0, u16(q, 0));
            return answer;
        }
    }

    private static String line(InputStream in, int[] budget) throws IOException {
        StringBuilder b = new StringBuilder();
        while (--budget[0] >= 0) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            if (c == '\r') {
                if (in.read() != '\n') throw new IOException("Invalid HTTP line");
                return b.toString();
            }
            if (c == '\n') throw new IOException("Invalid HTTP line");
            b.append((char)c);
        }
        throw new IOException("Excessive HTTP headers");
    }

    // A single HTTP/1.1 POST. No redirects, decompression, ambient proxy or hostname lookup.
    static byte[] readHttp(InputStream source) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(source));
        int[] budget = {HTTP_MAX};
        String status = line(in, budget);
        if (!status.matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException("DoH request failed");
        boolean typeOk = false, chunked = false;
        int length = -1;
        for (;;) {
            String h = line(in, budget);
            if (h.isEmpty()) break;
            int p = h.indexOf(':');
            if (p <= 0) throw new IOException("Invalid DoH header");
            String name = h.substring(0, p), value = h.substring(p + 1).trim();
            if (name.equalsIgnoreCase("Content-Type")) {
                typeOk = value.split(";", 2)[0].trim().equalsIgnoreCase("application/dns-message");
            } else if (name.equalsIgnoreCase("Content-Length")) {
                if (length >= 0 || !value.matches("[0-9]{1,5}") || (length = Integer.parseInt(value)) > DNS_MAX)
                    throw new IOException("Invalid DoH length");
            } else if (name.equalsIgnoreCase("Transfer-Encoding")) {
                if (chunked || !"chunked".equalsIgnoreCase(value)) throw new IOException("Unexpected encoding");
                chunked = true;
            }
        }
        if (!typeOk || (chunked && length >= 0)) throw new IOException("Invalid DoH headers");
        if (length >= 0) {
            byte[] result = new byte[length];
            in.readFully(result);
            return result;
        }
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        if (chunked) {
            while (true) {
                String hex = line(in, budget).split(";", 2)[0].trim();
                if (!hex.matches("[0-9A-Fa-f]{1,7}")) throw new IOException("Invalid HTTP chunk");
                int n = Integer.parseInt(hex, 16);
                if (n == 0) break;
                if (n > DNS_MAX - result.size()) throw new IOException("DoH body too large");
                byte[] chunk = new byte[n];
                in.readFully(chunk);
                result.write(chunk);
                if (!line(in, budget).isEmpty()) throw new IOException("Bad HTTP chunk terminator");
            }
        } else {
            byte[] block = new byte[2048];
            for (int n; (n = in.read(block)) != -1;) {
                if (n > DNS_MAX - result.size()) throw new IOException("DoH body too large");
                result.write(block, 0, n);
            }
        }
        return result.toByteArray();
    }

    private ScheduledFuture<?> track(Closeable socket) throws IOException {
        synchronized (pending) {
            if (closed) throw new IOException("VPN is closing");
            pending.add(socket);
            // Also bound total lifetime, including TLS and slow-drip HTTP responses.
            return deadlines.schedule(() -> quietClose(socket), TIMEOUT + 1500, TimeUnit.MILLISECONDS);
        }
    }

    private void untrack(Closeable socket, ScheduledFuture<?> timer) {
        timer.cancel(false);
        synchronized (pending) { pending.remove(socket); }
    }

    private static void quietClose(Closeable c) {
        try { c.close(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        closed = true;
        workers.shutdownNow();
        deadlines.shutdownNow();
        synchronized (pending) {
            for (Closeable c : pending) quietClose(c);
            pending.clear();
        }
        synchronized (tcp) { tcp.clear(); }
    }

    private static int questionEnd(byte[] q) {
        if (q.length < 17 || u16(q, 4) != 1) return -1;
        int i = 12;
        while (i < q.length && i < 267) {
            int size = q[i++] & 255;
            if (size == 0) return i + 4 <= q.length ? i + 4 : -1;
            if (size > 63) return -1;
            i += size;
        }
        return -1;
    }

    private static int udpLimit(byte[] q, int end) {
        if (end + 11 <= q.length && u16(q, 6) == 0 && u16(q, 8) == 0 && u16(q, 10) != 0
                && q[end] == 0 && u16(q, end + 1) == 41)
            return Math.min(MTU - 28, Math.max(512, u16(q, end + 3)));
        return 512;
    }

    private static byte[] shortAnswer(byte[] q, int flags) {
        int end = questionEnd(q);
        byte[] result = Arrays.copyOf(q, end < 0 ? 12 : end);
        put16(result, 2, 0x8080 | (u16(q, 2) & 0x0110) | flags); // QR, RA, echoed RD/CD
        put16(result, 4, end < 0 ? 0 : 1);
        Arrays.fill(result, 6, 12, (byte)0);
        return result;
    }

    private static boolean matches(byte[] q, int end, byte[] answer) {
        if (questionEnd(answer) != end || u16(q, 0) != u16(answer, 0)
                || (u16(answer, 2) & 0xf800) != 0x8000) return false;
        for (int i = 12; i < end; i++) {
            int x = q[i] & 255, y = answer[i] & 255;
            if (x == y) continue;
            if (i >= end - 4 || (x ^ y) != 32 || (x | 32) < 'a' || (x | 32) > 'z') return false;
        }
        return true;
    }

    private interface Reply { void done(byte[] response); }

    private java.util.function.Consumer<byte[]> observer;
    /** Set before the TUN reader starts. The receiver must not retain or modify the query. */
    public void onQuestion(java.util.function.Consumer<byte[]> observer) { this.observer=observer; }

    private void resolve(byte[] q, boolean tcpClient, Reply reply) {
        int end = questionEnd(q);
        if (q.length < 12) return;
        if (end < 0 || (u16(q, 2) & 0xf800) != 0) {
            reply.done(shortAnswer(q, 1));
            return;
        }
        if (observer!=null) observer.accept(q);
        long queued = System.nanoTime();
        try {
            workers.execute(() -> {
                if (closed) return;
                byte[] answer;
                try {
                    if (System.nanoTime() - queued > 2_000_000_000L) throw new IOException("DNS queue timeout");
                    answer = resolver.ask(this, q, tcpClient);
                    if (!matches(q, end, answer)) throw new IOException("Invalid DNS reply");
                    if (!tcpClient && answer.length > udpLimit(q, end)) answer = shortAnswer(q, 0x0200);
                } catch (IOException | RuntimeException failure) {
                    // Never downgrade an encrypted request to plaintext.
                    answer = shortAnswer(q, 2);
                }
                if (!closed) reply.done(answer);
            });
        } catch (RejectedExecutionException full) {
            if (!closed) reply.done(shortAnswer(q, 2));
        }
    }

    /** Return true for every packet to VIRTUAL, including fragments and unsupported protocols. */
    public boolean intercept(byte[] p, int length) {
        if (length < 20 || length > p.length || (p[0] & 0xf0) != 0x40 || !sameIp(p, 16, VIP)) return false;
        int h = (p[0] & 15) * 4, n = u16(p, 2);
        if (closed || !sameIp(p, 12, clientBytes) || h < 20 || n > length
                || n < h + 8 || (u16(p, 6) & 0x3fff) != 0) return true;
        int port = u16(p, h);
        if (p[9] == 17 && u16(p, h + 2) == 53 && u16(p, h + 4) == n - h && n <= MTU) {
            resolve(Arrays.copyOfRange(p, h + 8, n), false, answer -> {
                byte[] out = packet(17, port, 8 + answer.length);
                put16(out, 24, answer.length + 8);
                System.arraycopy(answer, 0, out, 28, answer.length);
                send(out);
            });
        } else if (p[9] == 6 && n >= h + 20) {
            receiveTcp(p, h, n, port);
        }
        return true;
    }

    private static boolean sameIp(byte[] p, int i, byte[] ip) {
        for (int k = 0; k < 4; k++) if (p[i + k] != ip[k]) return false;
        return true;
    }

    private byte[] packet(int proto, int clientPort, int len) {
        byte[] p = new byte[20 + len];
        p[0] = 0x45;
        put16(p, 2, p.length);
        p[6] = 0x40; // DF
        p[8] = 64;
        p[9] = (byte)proto;
        System.arraycopy(VIP, 0, p, 12, 4);
        System.arraycopy(clientBytes, 0, p, 16, 4);
        put16(p, 10, checksum(p, 0, 20, 0));
        put16(p, 20, 53);
        put16(p, 22, clientPort);
        return p;
    }

    private void send(byte[] p) {
        int sum = checksum(p, 12, p.length, p[9] + p.length - 20);
        put16(p, p[9] == 6 ? 36 : 26, sum == 0 ? 0xffff : sum);
        if (!closed) {
            try { sink.write(p); } catch (IOException ignored) { /* interface closing */ }
        }
    }

    private static int checksum(byte[] p, int pos, int end, int sum) {
        for (; pos + 1 < end; pos += 2) sum += u16(p, pos);
        if (pos < end) sum += (p[pos] & 255) << 8;
        while ((sum >>> 16) != 0) sum = (sum & 0xffff) + (sum >>> 16);
        return ~sum & 0xffff;
    }

    private static int u16(byte[] p, int i) { return (p[i] & 255) << 8 | (p[i + 1] & 255); }
    private static int u32(byte[] p, int i) { return u16(p, i) << 16 | u16(p, i + 2); }
    private static void put16(byte[] p, int i, int x) { p[i] = (byte)(x >>> 8); p[i + 1] = (byte)x; }
    private static void put32(byte[] p, int i, int x) { put16(p, i, x >>> 16); put16(p, i + 2, x); }

    // Small TCP peer for Android's TCP retries. Both endpoints are on the same device.
    // Bound to 32 flows, one outstanding response segment per flow, a 16 KiB receive
    // window and in-order delivery. The local kernel can retransmit out-of-order data.
    private static final int FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16, WINDOW = 16384;
    private static final class Flow {
        int nextIn, nextOut, used, sent, mss = 536, peerWindow;
        boolean busy, peerFin, finSent;
        long last;
        byte[] response;
        final byte[] buffer = new byte[WINDOW];
    }

    private void receiveTcp(byte[] p, int h, int n, int port) {
        int data = h + ((p[h + 12] & 0xf0) >>> 2);
        if (data > n || data < h + 20 || n > MTU) return;
        int flags = p[h + 13] & 255, dst = u16(p, h + 2);
        int seq = u32(p, h + 4), ack = u32(p, h + 8);
        synchronized (tcp) {
            long now = System.nanoTime();
            tcp.values().removeIf(f -> now - f.last > 30_000_000_000L);
            Flow f = tcp.get(port);
            if ((flags & RST) != 0) {
                if (dst == 53) tcp.remove(port);
                return;
            }
            if (dst == 53 && (flags & (SYN | ACK)) == SYN && (tcp.size() < 32 || f != null)) {
                f = new Flow();
                f.nextIn = seq + 1;
                f.nextOut = random.nextInt();
                f.last = now;
                for (int i = h + 20; i < data;) {
                    int kind = p[i] & 255;
                    if (kind == 0) break;
                    if (kind == 1) { i++; continue; }
                    if (i + 2 > data) break;
                    int length = p[i + 1] & 255;
                    if (length < 2 || i + length > data) break;
                    if (kind == 2 && length == 4)
                        f.mss = Math.max(64, Math.min(MTU - 40, u16(p, i + 2)));
                    i += length;
                }
                tcp.put(port, f);
                segment(port, f, SYN | ACK, 0);
                return;
            }
            if (dst != 53 || f == null) {
                byte[] reset = packet(6, port, 20);
                put16(reset, 20, dst);
                reset[32] = 0x50;
                if ((flags & ACK) != 0) {
                    reset[33] = RST;
                    put32(reset, 24, ack);
                } else {
                    reset[33] = RST | ACK;
                    put32(reset, 28, seq + n - data + Integer.bitCount(flags & (SYN | FIN)));
                }
                send(reset);
                return;
            }
            if ((flags & ACK) == 0) return;
            f.last = now;
            f.peerWindow = u16(p, h + 14);
            if (seq != f.nextIn || ack - f.nextOut > 0) {
                segment(port, f, ACK, 0);
                return;
            }
            if (data < n || (flags & FIN) != 0) {
                if (n - data > WINDOW - f.used || f.peerFin) {
                    segment(port, f, ACK, 0);
                    return;
                }
                System.arraycopy(p, data, f.buffer, f.used, n - data);
                f.used += n - data;
                f.nextIn += n - data;
                if ((flags & FIN) != 0) {
                    f.peerFin = true;
                    f.nextIn++;
                }
                segment(port, f, ACK, 0);
            }
            if (ack == f.nextOut) {
                if (f.finSent) tcp.remove(port);
                else advance(port, f);
            }
        }
    }

    private void advance(int port, Flow f) {
        if (f.response != null) {
            int remaining = f.response.length - f.sent;
            if (remaining > 0) {
                int n = Math.min(remaining, Math.min(f.mss, f.peerWindow));
                if (n > 0) segment(port, f, PSH | ACK, n);
                return;
            }
            f.response = null;
        }
        if (f.busy) return;
        if (f.used >= 2) {
            int len = u16(f.buffer, 0);
            if (len < 12 || len > WINDOW - 2) {
                segment(port, f, RST | ACK, 0);
                tcp.remove(port);
                return;
            }
            if (f.used >= len + 2) {
                byte[] query = Arrays.copyOfRange(f.buffer, 2, len + 2);
                f.used -= len + 2;
                System.arraycopy(f.buffer, len + 2, f.buffer, 0, f.used);
                f.busy = true;
                resolve(query, true, answer -> {
                    synchronized (tcp) {
                        if (closed || tcp.get(port) != f) return;
                        f.busy = false;
                        f.response = new byte[2 + answer.length];
                        put16(f.response, 0, answer.length);
                        System.arraycopy(answer, 0, f.response, 2, answer.length);
                        f.sent = 0;
                        advance(port, f);
                    }
                });
                return;
            }
        }
        if (f.peerFin) {
            f.finSent = true;
            segment(port, f, FIN | ACK, 0);
        }
    }

    private void segment(int port, Flow f, int flags, int bytes) {
        boolean syn = (flags & SYN) != 0;
        byte[] p = packet(6, port, (syn ? 24 : 20) + bytes);
        put32(p, 24, f.nextOut);
        put32(p, 28, f.nextIn);
        p[32] = (byte)(syn ? 0x60 : 0x50);
        p[33] = (byte)flags;
        put16(p, 34, WINDOW - f.used);
        if (syn) {
            put16(p, 40, 0x0204);
            put16(p, 42, MTU - 40);
        } else if (bytes != 0) {
            System.arraycopy(f.response, f.sent, p, 40, bytes);
            f.sent += bytes;
        }
        f.nextOut += bytes + Integer.bitCount(flags & (SYN | FIN));
        send(p);
    }
}
