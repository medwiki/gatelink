package net.gatelink.core;

import javax.net.ssl.*;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lab-only, no internet. Swap the client and remote numeric IPs after public
 * endpoint validation so the ordinary production sockets go to loopback only.
 * Substitute ephemeral high ports so no DNS service privileges are required.
 * The production resolver, TLS factory, SNI and hostname verifier are unmodified.
 */
public class LoopTest {
    private static final String NAME = "dns.example.invalid";
    private static InetAddress loop(int n) throws Exception {
        return InetAddress.getByAddress(new byte[]{127, 0, 0, (byte)n});
    }

    static Object field(Object o, String field, Object replacement) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        if (replacement != null) f.set(o, replacement);
        return f.get(o);
    }

    private static byte[] query() throws Exception {
        Method m = DnsTest.class.getDeclaredMethod("udp");
        m.setAccessible(true);
        byte[] p = (byte[])m.invoke(null);
        System.arraycopy(loop(1).getAddress(), 0, p, 12, 4);
        return p;
    }

    private static byte[] answer(byte[] query) throws Exception {
        Method m = DnsTest.class.getDeclaredMethod("answer", byte[].class);
        m.setAccessible(true);
        return (byte[])m.invoke(null, query);
    }

    private static String line(DataInputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\r') line.append((char)c);
        if (in.read() != '\n') throw new IOException();
        return line.toString();
    }

    private static SSLServerSocketFactory factory(Path certificate) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        char[] password = "123456".toCharArray();
        try (InputStream input = Files.newInputStream(certificate)) { store.load(input, password); }
        KeyManagerFactory manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(manager.getKeyManagers(), null, null);
        return context.getServerSocketFactory();
    }

    enum Scenario { OK, CHUNKED, WRONG_HOST, UNTRUSTED }

    private static void run(String mode, Scenario test, Path td) throws Exception {
        boolean wrong = test == Scenario.WRONG_HOST || test == Scenario.UNTRUSTED;
        String authority = test == Scenario.WRONG_HOST ? "other.example.invalid" : NAME;
        boolean udp = mode.equals("UDP"), http = mode.equals("DoH");
        String endpoint = udp ? "192.0.2.20" : http ? "https://" + authority + "/dns-query?key=1" : authority;
        BlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        Path keyFile = td.resolve(test == Scenario.UNTRUSTED ? "untrusted.p12" : "trusted.p12");
        try (DnsProxy dns = new DnsProxy(mode, endpoint, "192.0.2.20", "10.10.10.2", packets::add);
             DatagramSocket d = new DatagramSocket(0, loop(2));
             SSLServerSocket s = (SSLServerSocket)factory(keyFile).createServerSocket(0, 4, loop(2))) {
            field(dns, "client", loop(1));
            field(dns, "clientBytes", loop(1).getAddress());
            DnsProxy.Resolver up = (DnsProxy.Resolver)field(dns, "resolver", null);
            field(up, "address", loop(2));
            field(up, "port", udp ? d.getLocalPort() : s.getLocalPort());
            // Capture the actual error thrown by the real transport before it becomes SERVFAIL.
            AtomicReference<Throwable> failure = new AtomicReference<>();
            field(dns, "resolver", (DnsProxy.Resolver)(owner, q, tcp) -> {
                try { return up.ask(owner, q, tcp); }
                catch (IOException | RuntimeException e) { failure.set(e); throw e; }
            });
            s.setSoTimeout(4000);
            d.setSoTimeout(4000);
            if (http) {
                SSLParameters params = s.getSSLParameters();
                params.setApplicationProtocols(new String[]{"http/1.1"});
                s.setSSLParameters(params);
            }
            byte[] input = query();
            byte[] wire = Arrays.copyOfRange(input, 28, input.length);
            if (!dns.intercept(input, input.length)) throw new AssertionError("Missed interception");
            if (udp) {
                DatagramPacket recv = new DatagramPacket(new byte[512], 512);
                d.receive(recv);
                if (!recv.getAddress().equals(loop(1)) || !Arrays.equals(wire,
                        Arrays.copyOf(recv.getData(), recv.getLength()))) throw new AssertionError("UDP payload");
                byte[] result = answer(wire);
                d.send(new DatagramPacket(result, result.length, recv.getSocketAddress()));
            } else try (SSLSocket c = (SSLSocket)s.accept()) {
                if (!c.getInetAddress().equals(loop(1))) throw new AssertionError("Source IP");
                c.setSoTimeout(4000);
                c.startHandshake();
                if (wrong) throw new AssertionError("Handshake should have failed");
                ExtendedSSLSession ses = (ExtendedSSLSession)c.getSession();
                if (!ses.getRequestedServerNames().equals(List.of(new SNIHostName(NAME))))
                    throw new AssertionError("Missing TLS SNI");
                DataInputStream in = new DataInputStream(c.getInputStream());
                DataOutputStream out = new DataOutputStream(c.getOutputStream());
                int n;
                if (http) {
                    if (!c.getApplicationProtocol().equals("http/1.1")) throw new AssertionError("ALPN");
                    if (!line(in).equals("POST /dns-query?key=1 HTTP/1.1")) throw new AssertionError("URL");
                    Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    for (;;) {
                        String h = line(in);
                        if (h.isEmpty()) break;
                        int colon = h.indexOf(':');
                        headers.put(h.substring(0, colon), h.substring(colon + 1).trim());
                    }
                    if (!headers.get("Host").equals(NAME + ":" + s.getLocalPort())
                            || !headers.get("Accept").equals("application/dns-message")
                            || !headers.get("Content-Type").equals("application/dns-message"))
                        throw new AssertionError("DoH headers");
                    n = Integer.parseInt(headers.get("Content-Length"));
                } else n = in.readUnsignedShort();
                byte[] q = in.readNBytes(n);
                byte[] expected = wire.clone();
                if (http) expected[0] = expected[1] = 0;
                if (!Arrays.equals(q, expected)) throw new AssertionError("Unexpected DNS payload");
                byte[] r = answer(q);
                if (http) {
                    out.writeBytes("HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\n");
                    if (test == Scenario.CHUNKED)
                        out.writeBytes("Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(r.length) + "\r\n");
                    else out.writeBytes("Content-Length: " + r.length + "\r\n\r\n");
                } else out.writeShort(r.length);
                out.write(r);
                if (test == Scenario.CHUNKED) out.writeBytes("\r\n0\r\n\r\n");
                out.flush();
            } catch (IOException e) {
                if (!wrong) throw e;
            }
            byte[] result = packets.poll(4, TimeUnit.SECONDS);
            if (result == null || result[28] != 0x12 || result[29] != 0x34 || result[31] != (wrong ? (byte)0x82 : (byte)0x80))
                throw new AssertionError(mode + " response: " + Arrays.toString(result), failure.get());
            if (wrong) {
                String expected = test == Scenario.WRONG_HOST ? "No subject alternative DNS name" : "PKIX path building failed";
                if (!(failure.get() instanceof SSLHandshakeException) || !failure.get().toString().contains(expected))
                    throw new AssertionError("Expected " + expected, failure.get());
            } else if (!Arrays.equals(answer(wire), Arrays.copyOfRange(result, 28, result.length)))
                throw new AssertionError("Malformed DNS reply");
            System.out.println("PASS loopback " + mode + " " + test + (wrong ? " -> SERVFAIL (" + failure.get() + ")" : ""));
        }
    }

    public static void main(String[] args) throws Exception {
        Path td = Path.of(args[0]);
        run("UDP", Scenario.OK, td);
        run("DoH", Scenario.CHUNKED, td);
        for (String m : List.of("DoT", "DoH")) {
            run(m, Scenario.OK, td);
            run(m, Scenario.WRONG_HOST, td);
            run(m, Scenario.UNTRUSTED, td);
        }
    }
}
