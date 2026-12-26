package net.gatelink.core;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * Single-router Ethernet endpoint for a SoftEther SecureNAT hub.
 * Offers only unicast IPv4 to the TUN. Nothing on the phone is bridged at L2.
 * Call tick at least once a second, including after address acquisition.
 */
public final class Link {
    public interface IO {
        void sendFrame(byte[] frame) throws IOException;
        /** Consume only the validated IPv4 slice. Copy it if retaining after the callback. */
        void deliver(byte[] frame, int offset, int length) throws IOException;
    }

    private enum State { NEW, DISCOVER, REQUEST, BOUND, RENEW, REBIND }

    private static final int IPV4 = 0x0800, ARP = 0x0806, ETH = 14;
    private static final int DISCOVER = 1, OFFER = 2, REQUEST = 3, ACK = 5, NAK = 6;
    private static final int COOKIE = 0x63825363;
    private static final byte[] BROADCAST = {-1, -1, -1, -1, -1, -1};
    private static final byte[] ZERO = new byte[6];

    private final IO io;
    private final SecureRandom random = new SecureRandom();
    private final byte[] mac = new byte[6];

    private State state = State.NEW;
    private int xid, ipId, candidate, server, local, mask, router, resolver;
    private byte[] routerMac, serverMac;
    private Options offer;
    private long now, started, nextDhcp, renewAt, rebindAt, expires, nextArp;
    private int attempts, probes;

    public Link(IO io) {
        this.io = Objects.requireNonNull(io);
        random.nextBytes(mac);
        mac[0] = 0x02; // Per-connection, locally administered unicast address.
        ipId = random.nextInt();
    }

    public synchronized boolean ready() { return local != 0 && routerMac != null; }
    public synchronized String address() { return dotted(local); }
    public synchronized int prefix() { return Integer.bitCount(mask); }
    public synchronized String gateway() { return dotted(router); }
    public synchronized String dns() { return dotted(resolver); }

    public synchronized void tick(long nowMs) throws IOException {
        now = nowMs;
        if (state == State.NEW) {
            started = now;
            xid = random.nextInt();
            state = State.DISCOVER;
            nextDhcp = now;
        }
        if (local == 0) {
            if (now - started >= 20_000) throw new IOException("DHCP timed out on this relay");
        } else {
            if (now >= expires) throw new IOException("DHCP lease expired. Reconnect to the relay.");
            if (state == State.BOUND && now >= renewAt) {
                state = State.RENEW;
                xid = random.nextInt();
                started = nextDhcp = now;
                attempts = 0;
            }
            if (state == State.RENEW && now >= rebindAt) {
                state = State.REBIND;
                nextDhcp = now;
                attempts = 0;
            }
        }

        if (state != State.BOUND && now >= nextDhcp) sendDhcp();
        if (local != 0 && now >= nextArp) probeGateway();
    }

    private void probeGateway() throws IOException {
        if (++probes > 8) throw new IOException("Relay gateway did not answer ARP");
        nextArp = now + 1_000;
        sendArp(1, BROADCAST, ZERO, router);
    }

    /** IP packets received from Android. Only the current lease may originate traffic. */
    public synchronized void transmit(byte[] ipv4, int length) throws IOException {
        if (!ready() || ipv4 == null || length > ipv4.length || length > 1350 || ipHeader(ipv4, 0, length) == 0) return;
        int to = read32(ipv4, 16);
        if (read32(ipv4, 12) != local || !unicast(to) || to == local || to == (local | ~mask)) return;
        int size = read16(ipv4, 2);
        byte[] frame = frame(routerMac, IPV4, size);
        System.arraycopy(ipv4, 0, frame, ETH, size);
        io.sendFrame(frame);
    }

    /** One untagged Ethernet frame, without preamble or FCS. */
    public synchronized void receive(byte[] f) throws IOException {
        if (state == State.NEW || f == null || f.length < ETH || f.length > ETH + 1500) return;
        boolean mine = matches(f, 0, mac);
        if (!mine && !matches(f, 0, BROADCAST)) return;
        if ((f[6] & 1) != 0 || matches(f, 6, mac) || matches(f, 6, ZERO)) return;
        int type = read16(f, 12);
        if (type == ARP) {
            if (local != 0 && f.length >= 42) receiveArp(f, mine);
            return;
        }
        if (type != IPV4) return;
        int header = ipHeader(f, ETH, f.length);
        if (header == 0) return;
        int end = ETH + read16(f, ETH + 2);
        int udp = ETH + header;
        int src = read32(f, ETH + 12);
        int dst = read32(f, ETH + 16);
        if (!unicast(src) || src == local) return;
        if (f[ETH + 9] == 17 && udp + 8 <= end && (read16(f, ETH + 6) & 0x1fff) == 0
                && read16(f, udp) == 67 && read16(f, udp + 2) == 68) {
            if (state == State.BOUND || (read16(f, ETH + 6) & 0x2000) != 0) return;
            int length = read16(f, udp + 4);
            if (length < 8 + 240 || udp + length != end) return;
            if (read16(f, udp + 6) != 0 && udpChecksum(f, udp, length) != 0) return;
            receiveDhcp(f, udp + 8, end, dst);
            return;
        }
        if (mine && ready() && dst == local && matches(f, 6, routerMac)) {
            io.deliver(f, ETH, end - ETH);
        }
    }

    private void sendArp(int opcode, byte[] dest, byte[] target, int targetIp) throws IOException {
        byte[] f = frame(dest, ARP, 28);
        put16(f, 14, 1);
        put16(f, 16, IPV4);
        f[18] = 6;
        f[19] = 4;
        put16(f, 20, opcode);
        System.arraycopy(mac, 0, f, 22, 6);
        put32(f, 28, local);
        System.arraycopy(target, 0, f, 32, 6);
        put32(f, 38, targetIp);
        io.sendFrame(f);
    }

    private void receiveArp(byte[] f, boolean mine) throws IOException {
        if (read16(f, 14) != 1 || read16(f, 16) != IPV4 || f[18] != 6 || f[19] != 4) return;
        if (read32(f, 28) != router || read32(f, 38) != local) return;
        byte[] sender = Arrays.copyOfRange(f, 6, 12);
        if (!matches(f, 22, sender)) return;
        // Pin the gateway MAC until reconnect. SecureNAT commonly serves both roles.
        if (routerMac != null && !Arrays.equals(sender, routerMac)) return;
        if (server == router && !Arrays.equals(sender, serverMac)) return;
        int op = read16(f, 20);
        if (op == 1) {
            sendArp(2, sender, sender, router);
        } else if (op == 2 && mine && probes > 0 && matches(f, 32, mac)) {
            routerMac = sender;
            probes = 0;
            nextArp = now + 120_000;
        }
    }

    private void sendDhcp() throws IOException {
        boolean renewing = state == State.RENEW;
        boolean selecting = state == State.REQUEST;
        // Pad the BOOTP message to 300 octets, including cookie and options.
        byte[] f = frame(renewing ? serverMac : BROADCAST, IPV4, 20 + 8 + 300);
        int udp = ETH + 20, bootp = udp + 8;
        f[ETH] = 0x45;
        put16(f, ETH + 2, f.length - ETH);
        put16(f, ETH + 4, ipId++);
        f[ETH + 8] = 64;
        f[ETH + 9] = 17;
        put32(f, ETH + 12, local);
        put32(f, ETH + 16, renewing ? server : -1);
        put16(f, ETH + 10, checksum(f, ETH, 20, 0));
        put16(f, udp, 68);
        put16(f, udp + 2, 67);
        put16(f, udp + 4, f.length - udp);
        f[bootp] = 1;
        f[bootp + 1] = 1;
        f[bootp + 2] = 6;
        put32(f, bootp + 4, xid);
        put16(f, bootp + 8, (int) Math.min(65535, (now - started) / 1000));
        if (local == 0) put16(f, bootp + 10, 0x8000);
        put32(f, bootp + 12, local);
        System.arraycopy(mac, 0, f, bootp + 28, 6);
        put32(f, bootp + 236, COOKIE);
        int i = bootp + 240;
        f[i++] = 53;
        f[i++] = 1;
        f[i++] = (byte) (state == State.DISCOVER ? DISCOVER : REQUEST);
        f[i++] = 61; // Client identifier is the same temporary MAC on every retry.
        f[i++] = 7;
        f[i++] = 1;
        System.arraycopy(mac, 0, f, i, 6);
        i += 6;
        if (selecting) {
            f[i++] = 50;
            f[i++] = 4;
            put32(f, i, candidate);
            i += 4;
            f[i++] = 54;
            f[i++] = 4;
            put32(f, i, server);
            i += 4;
        }
        byte[] params = {55, 6, 1, 3, 6, 51, 58, 59, -1};
        System.arraycopy(params, 0, f, i, params.length);
        int sum = udpChecksum(f, udp, f.length - udp);
        put16(f, udp + 6, sum == 0 ? 0xffff : sum);
        nextDhcp = now + (1_000L << Math.min(attempts, local == 0 ? 2 : 5));
        attempts++;
        io.sendFrame(f);
    }

    private void receiveDhcp(byte[] f, int b, int end, int dst) throws IOException {
        if (f[b] != 2 || f[b + 1] != 1 || f[b + 2] != 6 || read32(f, b + 4) != xid
                || !matches(f, b + 28, mac) || read32(f, b + 236) != COOKIE) return;
        Options opt = Options.parse(f, b + 240, end);
        if (opt == null || !unicast(opt.server)) return;
        int assigned = read32(f, b + 16);
        if (dst != -1 && dst != assigned && dst != local) return;
        if (state == State.DISCOVER) {
            if (opt.type != OFFER || !unicast(assigned)) return;
            candidate = assigned;
            offer = opt;
            server = opt.server;
            state = State.REQUEST;
            attempts = 0;
            sendDhcp();
            return;
        }
        if (state != State.REBIND && opt.server != server) return;
        if (opt.type == NAK) throw new IOException("Relay rejected the DHCP lease");
        if (opt.type != ACK) return;
        if (assigned == 0 && local != 0) assigned = local;
        if (assigned != candidate) return;

        int subnet = opt.mask != 0 ? opt.mask : local == 0 ? offer.mask : mask;
        int gw = opt.router != 0 ? opt.router : local == 0 ? offer.router : router;
        int ns = opt.dns != 0 ? opt.dns : local == 0 ? offer.dns : resolver;
        if (subnet == 0 || ((~subnet + 1) & ~subnet) != 0 || !unicast(gw) || gw == assigned
                || (gw & subnet) != (assigned & subnet) || (assigned & ~subnet) == 0
                || (assigned | subnet) == -1 || (gw & ~subnet) == 0 || (gw | subnet) == -1) {
            throw new IOException("Relay supplied an unusable IPv4 subnet or default gateway");
        }
        if (local != 0 && (subnet != mask || gw != router || ns != resolver)) {
            throw new IOException("DHCP settings changed. Reconnect to the relay.");
        }

        boolean first = local == 0;
        server = opt.server;
        serverMac = Arrays.copyOfRange(f, 6, 12);
        local = assigned;
        mask = subnet;
        router = gw;
        resolver = unicast(ns) && ns != local ? ns : 0;
        state = State.BOUND;

        long ttl = opt.lease == 0 ? offer.lease : opt.lease;
        if (ttl == 0) ttl = 3600;
        long life = ttl * 1000;
        long t1 = opt.t1 * 1000;
        long t2 = opt.t2 * 1000;
        if (t1 == 0 || t1 >= life) t1 = life / 2;
        if (t2 <= t1 || t2 >= life) t2 = life * 7 / 8;
        if (t1 >= t2) t1 = life / 2;
        renewAt = now + t1;
        rebindAt = now + t2;
        expires = now + life;
        if (first) probeGateway();
    }

    private static final class Options {
        int type, server, mask, router, dns;
        long lease, t1, t2;

        static Options parse(byte[] f, int pos, int end) {
            Options out = new Options();
            while (pos < end) {
                int code = f[pos++] & 255;
                if (code == 255) return out;
                if (code == 0) continue;
                if (pos >= end) return null;
                int bytes = f[pos++] & 255;
                if (pos + bytes > end) return null;
                if (code == 53 && bytes == 1) out.type = f[pos] & 255;
                if (bytes >= 4 && bytes % 4 == 0) {
                    int value = read32(f, pos);
                    if (code == 3) out.router = value;
                    if (code == 6) out.dns = value;
                    if (bytes == 4) {
                        switch (code) {
                            case 1: out.mask = value; break;
                            case 51: out.lease = value & 0xffffffffL; break;
                            case 54: out.server = value; break;
                            case 58: out.t1 = value & 0xffffffffL; break;
                            case 59: out.t2 = value & 0xffffffffL; break;
                        }
                    }
                }
                pos += bytes;
            }
            return null;
        }
    }

    private byte[] frame(byte[] target, int type, int size) {
        byte[] f = new byte[ETH + Math.max(46, size)];
        System.arraycopy(target, 0, f, 0, 6);
        System.arraycopy(mac, 0, f, 6, 6);
        put16(f, 12, type);
        return f;
    }

    private static int ipHeader(byte[] p, int start, int limit) {
        if (limit < start + 20 || (p[start] & 0xf0) != 0x40) return 0;
        int hdr = (p[start] & 15) * 4;
        int total = read16(p, start + 2);
        if (hdr < 20 || hdr > total || start + total > limit) return 0;
        return checksum(p, start, hdr, 0) == 0 ? hdr : 0;
    }

    private static int udpChecksum(byte[] f, int offset, int length) {
        int pseudo = 17 + length;
        for (int i = ETH + 12; i < ETH + 20; i += 2) pseudo += read16(f, i);
        return checksum(f, offset, length, pseudo);
    }

    private static int checksum(byte[] p, int start, int length, int sum) {
        int end = start + length;
        for (; start + 1 < end; start += 2) sum += read16(p, start);
        if (start < end) sum += (p[start] & 255) << 8;
        while ((sum >>> 16) != 0) sum = (sum & 65535) + (sum >>> 16);
        return ~sum & 65535;
    }

    private static boolean matches(byte[] f, int offset, byte[] address) {
        for (int i = 0; i < 6; i++) if (f[offset + i] != address[i]) return false;
        return true;
    }

    private static boolean unicast(int ip) {
        int first = ip >>> 24;
        return first > 0 && first < 224 && first != 127;
    }

    private static String dotted(int v) {
        return v == 0 ? null : (v >>> 24) + "." + (v >>> 16 & 255) + "."
                + (v >>> 8 & 255) + "." + (v & 255);
    }

    private static int read16(byte[] b, int i) {
        return (b[i] & 255) << 8 | b[i + 1] & 255;
    }

    private static int read32(byte[] b, int i) {
        return read16(b, i) << 16 | read16(b, i + 2);
    }

    private static void put16(byte[] b, int i, int value) {
        b[i] = (byte) (value >>> 8);
        b[i + 1] = (byte) value;
    }

    private static void put32(byte[] b, int i, int value) {
        put16(b, i, value >>> 16);
        put16(b, i + 2, value);
    }
}
