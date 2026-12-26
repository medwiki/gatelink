package net.gatelink.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deterministic host-JVM tests. All upstream lookups are injected, never sent. */
public final class DnsTest {
    private static final String CLIENT = "10.10.10.2";
    private static final int PORT = 33512;
    private static final byte[] QUERY = {
            0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'o', 'r', 'g', 0, 0, 1, 0, 1};
    private static final byte[] ANSWER = {
            (byte)0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, (byte)192, 0, 2, 1};

    private static boolean intercept(DnsProxy dns, byte[] packet) {
        return dns.intercept(packet, packet.length);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void invalid(String mode, String endpoint, String ip) {
        try { DnsProxy.validate(mode, endpoint, ip); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Accepted " + endpoint + " / " + ip);
    }

    private static int u16(byte[] p, int at) { return (p[at] & 255) * 256 + (p[at + 1] & 255); }
    private static int u32(byte[] p, int at) { return u16(p, at) << 16 | u16(p, at + 2); }
    private static void put(byte[] p, int at, int n) {
        p[at] = (byte)(n >>> 8);
        p[at + 1] = (byte)n;
    }

    private static byte[] packet(int protocol, int len) {
        byte[] p = new byte[len];
        p[0] = 0x45;
        put(p, 2, len);
        p[8] = 64;
        p[9] = (byte)protocol;
        p[12] = p[13] = p[14] = 10;
        p[15] = 2;
        p[16] = (byte)192;
        p[18] = 2;
        p[19] = 53;
        put(p, 20, PORT);
        put(p, 22, 53);
        return p;
    }

    private static byte[] udp() {
        byte[] p = packet(17, 28 + QUERY.length);
        put(p, 24, p.length - 20);
        System.arraycopy(QUERY, 0, p, 28, QUERY.length);
        return p;
    }

    private static byte[] tcp(int flags, int seq, int ack, byte[] body) {
        byte[] p = packet(6, 40 + body.length);
        put(p, 24, seq >>> 16);
        put(p, 26, seq);
        put(p, 28, ack >>> 16);
        put(p, 30, ack);
        p[32] = 0x50;
        p[33] = (byte)flags;
        put(p, 34, 13000);
        System.arraycopy(body, 0, p, 40, body.length);
        return p;
    }

    private static int sum(byte[] b, int start, int end, int carry) {
        for (int i = start; i < end; i++) carry += (b[i] & 255) << (i % 2 == 0 ? 8 : 0);
        while (carry > 65535) carry = (carry & 65535) + (carry >>> 16);
        return carry;
    }

    private static byte[] next(BlockingQueue<byte[]> packets, int proto) throws Exception {
        byte[] answer = packets.poll(2, TimeUnit.SECONDS);
        check(answer != null, "Missing packet");
        check(answer[9] == proto && answer.length == u16(answer, 2) && answer.length <= 1350, "MTU or protocol");
        check(u32(answer, 12) == 0xc0000235 && u32(answer, 16) == 0x0a0a0a02, "Address reversal");
        check(u16(answer, 20) == 53 && u16(answer, 22) == PORT, "Ports");
        check(sum(answer, 0, 20, 0) == 65535, "IPv4 checksum");
        check(sum(answer, 12, answer.length, proto + answer.length - 20) == 65535, "Transport checksum");
        return answer;
    }

    private static byte[] answer(byte[] query) {
        byte[] a = Arrays.copyOf(query, query.length + ANSWER.length);
        System.arraycopy(ANSWER, 0, a, query.length, ANSWER.length);
        put(a, 2, 0x8180);
        put(a, 6, 1);
        return a;
    }

    private static void testUdp() throws Exception {
        BlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        try (DnsProxy dns = new DnsProxy(CLIENT, packets::add, (owner, query, tcp) -> {
            if (tcp) throw new IOException();
            switch (query[0]) {
                case 1: throw new IOException("Offline");
                case 2: return Arrays.copyOf(answer(query), 1000);
                case 3: byte[] bad = answer(query); bad[0] ^= 1; return bad;
                case 4: byte[] bogus = answer(query); bogus[13] ^= 1; return bogus;
                default: return answer(query);
            }
        })) {
            BlockingQueue<byte[]> questions = new LinkedBlockingQueue<>();
            dns.onQuestion(q -> questions.add(q.clone()));
            byte[] datagram = udp();
            byte[] scratch = Arrays.copyOf(datagram, 2048);
            check(dns.intercept(scratch, datagram.length - 1), "Truncated virtual packet escaped");
            check(packets.poll(60, TimeUnit.MILLISECONDS)==null, "Read DNS past the end of a TUN packet");
            check(dns.intercept(scratch, datagram.length), "DNS escaped");
            Arrays.fill(scratch, (byte) 0);
            byte[] reply = next(packets, 17);
            check(Arrays.equals(QUERY,questions.poll()) && questions.isEmpty(),"UDP observation");
            check(u16(reply, 24) == reply.length - 20, "UDP length");
            check(Arrays.equals(Arrays.copyOfRange(reply, 28, reply.length), answer(QUERY)), "UDP response");
            for (int i = 1; i <= 4; i++) {
                datagram[28] = (byte)i;
                intercept(dns, datagram);
                reply = next(packets, 17);
                check(reply[28] == i && reply[29] == 0x34 && u16(reply, 34) == 0, "Short reply header");
                check(u16(reply, 30) == (i == 2 ? 0x8380 : 0x8182), "Expected TC or SERVFAIL");
            }
            datagram[19] = 54;
            check(!intercept(dns, datagram), "Captured non-virtual destination");
            datagram[19] = 53;
            datagram[6] = 0x20;
            check(intercept(dns, datagram) && packets.isEmpty(), "Fragment escaped");
            Random r = new Random(123);
            for (int i = 0; i < 2000; i++) {
                byte[] malformed = new byte[r.nextInt(160)];
                r.nextBytes(malformed);
                if (malformed.length >= 20) {
                    System.arraycopy(datagram, 12, malformed, 12, 8);
                    malformed[0] = (byte)(0x40 | (malformed[0] & 15));
                    malformed[9] = (byte)(i % 2 == 0 ? 17 : 6);
                    malformed[6] = malformed[7] = 0;
                    put(malformed, 2, r.nextInt(200));
                }
                intercept(dns, malformed);
            }
        }
    }

    private static void testTcp() throws Exception {
        BlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        AtomicBoolean asked = new AtomicBoolean();
        byte[] response = Arrays.copyOf(answer(QUERY), 1525);
        try (DnsProxy dns = new DnsProxy(CLIENT, packets::add, (owner, query, tcp) -> {
            asked.set(tcp && Arrays.equals(query, QUERY));
            return response;
        })) {
            BlockingQueue<byte[]> questions = new LinkedBlockingQueue<>();
            dns.onQuestion(q -> questions.add(q.clone()));
            byte[] empty = {};
            int seq = -12;
            intercept(dns, tcp(2, seq++, 0, empty));
            byte[] synAck = next(packets, 6);
            check(synAck[33] == 18 && u32(synAck, 28) == seq, "SYN/ACK");
            int ack = u32(synAck, 24) + 1;
            intercept(dns, tcp(16, seq, ack, empty));
            intercept(dns, tcp(24, seq, ack, new byte[]{0, (byte)QUERY.length}));
            seq += 2;
            check(u32(next(packets, 6), 28) == seq, "TCP length prefix acknowledgement");
            check(questions.isEmpty(),"Partial query");
            intercept(dns, tcp(24, seq, ack, QUERY));
            seq += QUERY.length;
            check(u32(next(packets, 6), 28) == seq, "TCP query acknowledgement");
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            while (payload.size() < 2 + response.length) {
                byte[] data = next(packets, 6);
                check(u32(data, 24) == ack && u32(data, 28) == seq && data.length > 40, "TCP sequence");
                payload.write(data, 40, data.length - 40);
                ack += data.length - 40;
                intercept(dns, tcp(16, seq, ack, empty));
            }
            byte[] body = payload.toByteArray();
            check(Arrays.equals(QUERY,questions.poll()) && questions.isEmpty(),"TCP observation");
            check(asked.get() && u16(body, 0) == response.length, "DNS-over-TCP length");
            check(Arrays.equals(response, Arrays.copyOfRange(body, 2, body.length)), "TCP payload");
            intercept(dns, tcp(17, seq++, ack, empty));
            check(next(packets, 6)[33] == 16, "FIN acknowledgement");
            check(next(packets, 6)[33] == 17, "FIN");
            intercept(dns, tcp(16, seq, ack + 1, empty));
        }
    }

    private static byte[] http(String response) throws IOException {
        return DnsProxy.readHttp(new ByteArrayInputStream(response.getBytes(StandardCharsets.US_ASCII)));
    }

    private static void testHttp() throws IOException {
        String valid = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\n";
        byte[] payload = "12345".getBytes(StandardCharsets.US_ASCII);
        check(Arrays.equals(http(valid + "Content-Length: 5\r\n\r\n12345"), payload), "Fixed length");
        check(Arrays.equals(http(valid + "transfer-encoding: chunked\r\n\r\n3\r\n123\r\n2\r\n45\r\n0\r\n\r\n"), payload), "Chunked");
        check(Arrays.equals(http(valid + "\r\n12345"), payload), "Until EOF");
        String[] bad = {
                "HTTP/1.1 302 Found\r\nLocation: https://example.org\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n",
                valid + "Content-Length: 65536\r\n\r\n",
                valid + "Content-Length: 6\r\n\r\n12345",
                valid + "Transfer-Encoding: chunked\r\n\r\n10000\r\n",
                valid + "X: " + "x".repeat(18000) + "\r\n\r\n"
        };
        for (String s : bad) {
            try { http(s); throw new AssertionError("HTTP response should have failed"); }
            catch (IOException expected) { /* expected */ }
        }
    }

    public static void main(String[] args) throws Exception {
        DnsProxy.validate("UDP", "1.1.1.1", "");
        DnsProxy.validate("DoT", "dns.google", "8.8.8.8");
        DnsProxy.validate("DoH", "https://dns.example.net:8443/dns-query?k=1", "192.0.2.2");
        invalid("UDP", "127.0.0.1", "");
        invalid("UDP", "1.2.3.999", "");
        invalid("UDP", DnsProxy.VIRTUAL, "");
        invalid("DoT", "dns.google", "dns.google");
        invalid("DoT", "dns.google:853", "8.8.8.8");
        invalid("DoH", "http://dns.google/dns-query", "8.8.8.8");
        invalid("DoH", "https://dns.google@other.org/", "8.8.8.8");
        invalid("DoH", "https://8.8.8.8/", "8.8.8.8");
        testUdp();
        testTcp();
        testHttp();
        System.out.println("PASS DNS configuration, UDP, TCP, checksums, truncation, errors and DoH parser");
    }
}
