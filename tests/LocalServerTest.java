package net.gatelink.core;

import java.net.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.naming.ldap.LdapName;
import javax.net.ssl.*;

/** Only connects to an operator-controlled SoftEther lab on IPv4 loopback. */
public final class LocalServerTest {
    /** The separate lab JVM trusts only the administrator's verified loopback certificate. */
    private static String configureLabTrust(int port, String fingerprint) throws Exception {
        byte[] expected = HexFormat.of().parseHex(fingerprint.replace(":", ""));
        if (expected.length != 32) throw new IllegalArgumentException("Supply the lab SHA-256 fingerprint");
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        X509TrustManager verifier = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException("Unexpected client authentication");
            }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                if (chain == null || chain.length == 0 ||
                        !MessageDigest.isEqual(expected, sha256.digest(chain[0].getEncoded())))
                    throw new CertificateException("Unexpected lab certificate");
                chain[0].checkValidity();
            }
        };
        SSLContext probe = SSLContext.getInstance("TLS");
        probe.init(null, new TrustManager[]{verifier}, null);
        X509Certificate certificate;
        try (SSLSocket socket = (SSLSocket) probe.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.startHandshake();
            certificate = (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("loopback", certificate);
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext lab = SSLContext.getInstance("TLS");
        lab.init(null, trust.getTrustManagers(), null);
        SSLContext.setDefault(lab);

        // The stock SoftEther test server uses its machine name as the common name.
        var names = certificate.getSubjectAlternativeNames();
        if (names != null) for (var entry : names)
            if (Integer.valueOf(2).equals(entry.get(0))) return (String) entry.get(1);
        for (var name : new LdapName(certificate.getSubjectX500Principal().getName()).getRdns())
            if (name.getType().equalsIgnoreCase("CN")) return name.getValue().toString();
        throw new CertificateException("The lab certificate needs a DNS hostname");
    }

    private static short checksum(byte[] data, int from, int end) {
        int sum = 0;
        for (int i = from; i < end; i += 2) {
            sum += (data[i] & 255) << 8;
            if (i + 1 < end) sum += data[i + 1] & 255;
        }
        while ((sum >>> 16) != 0) sum = (sum & 65535) + (sum >>> 16);
        return (short) ~sum;
    }

    /** The only destination is the SecureNAT gateway inside the loopback lab. */
    private static byte[] echoRequest(Link link, int size, int sequence) throws IOException {
        byte[] request = new byte[size];
        new SecureRandom().nextBytes(request);
        ByteBuffer b = ByteBuffer.wrap(request);
        b.putShort((short) 0x4500).putShort((short) size).putInt(0);
        b.put((byte) 1).put((byte) 1).putShort((short) 0); // TTL 1, ICMP
        b.put(InetAddress.getByName(link.address()).getAddress());
        b.put(InetAddress.getByName(link.gateway()).getAddress());
        b.putShort(10, checksum(request, 0, 20));
        b.putShort((short) 0x0800).putShort((short) 0).putShort((short) 0x474c).putShort((short) sequence);
        b.putShort(22, checksum(request, 20, size));
        return request;
    }

    private static boolean echoReply(byte[] packet, byte[] request) {
        if (packet == null || packet.length < 28 || packet[9] != 1) return false;
        int header = (packet[0] & 15) * 4;
        return header >= 20 && packet.length - header == request.length - 20
                && Arrays.equals(packet, 12, 16, request, 16, 20)
                && Arrays.equals(packet, 16, 20, request, 12, 16)
                && packet[header] == 0 && packet[header + 1] == 0
                && checksum(packet, header, packet.length) == 0
                && Arrays.equals(packet, header + 4, packet.length, request, 24, request.length);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Supply TCP port and SHA-256 certificate fingerprint");
        int port = Integer.parseInt(args[0]);
        String host = configureLabTrust(port, args[1]);
        try (Socket socket = new Socket("127.0.0.1", port);
             SoftEther unexpected = new SoftEther(socket, "wrong-name.invalid", stage -> {})) {
            throw new AssertionError("Accepted a mismatched VPN relay hostname");
        } catch (SSLHandshakeException expected) {
            System.out.println("OK rejected mismatched VPN relay hostname");
        }
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        AtomicReference<Exception> failure = new AtomicReference<>();
        try (Socket socket = new Socket("127.0.0.1", port);
             SoftEther tunnel = new SoftEther(socket, host, System.out::println)) {
            AtomicReference<byte[]> delivered = new AtomicReference<>();
            Link link = new Link(new Link.IO() {
                public void sendFrame(byte[] frame) throws IOException { tunnel.send(frame); }
                public void deliver(byte[] frame, int offset, int length) {
                    delivered.set(Arrays.copyOfRange(frame, offset, offset + length));
                }
            });
            timer.scheduleAtFixedRate(() -> {
                try { link.tick(System.nanoTime()/1_000_000); }
                catch (Exception e) {
                    failure.compareAndSet(null,e);
                    try { socket.close(); } catch (Exception ignored) {}
                }
            },0,250,TimeUnit.MILLISECONDS);
            timer.scheduleAtFixedRate(() -> {
                try { tunnel.keepAlive(); } catch (Exception e) { failure.compareAndSet(null,e); }
            },0,tunnel.keepaliveMs,TimeUnit.MILLISECONDS);
            while (!link.ready()) {
                byte[] frame = tunnel.read();
                if (frame != null) link.receive(frame);
            }
            System.out.println("OK " + tunnel.tlsVersion + "  " + link.address() + "/" + link.prefix()
                    + "  gateway " + link.gateway() + "  DNS " + link.dns());
            int sequence = 0;
            for (int size : new int[]{61, 1350}) {
                ScheduledFuture<?> deadline = timer.schedule(() -> {
                    failure.compareAndSet(null, new SocketTimeoutException("SecureNAT gateway echo timed out"));
                    try { socket.close(); } catch (IOException ignored) {}
                }, 5, TimeUnit.SECONDS);
                try {
                    byte[] request = echoRequest(link, size, ++sequence);
                    link.transmit(request, request.length);
                    while (!echoReply(delivered.getAndSet(null), request)) {
                        byte[] frame = tunnel.read();
                        if (frame != null) link.receive(frame);
                    }
                    System.out.println("OK local SecureNAT gateway ICMP echo, " + size + "-byte IPv4 packet");
                } finally { deadline.cancel(false); }
            }
        } catch (Exception e) { throw failure.get() == null ? e : failure.get(); }
        finally { timer.shutdownNow(); }
    }
}
