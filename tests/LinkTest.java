package net.gatelink.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Deterministic hub replies to the real randomized DHCP transaction. Run via main(). */
public final class LinkTest implements Link.IO {
    private static final int CLIENT = 0xc0a81e2a; // 192.168.30.42
    private static final int ROUTER = 0xc0a81e01;
    private static final int DNS = 0x01010101;
    private static final byte[] HUB = {2, 15, 4, 3, 2, 1};
    private final ArrayDeque<byte[]> sent = new ArrayDeque<>();
    private final ArrayDeque<byte[]> delivered = new ArrayDeque<>();
    private final Link link = new Link(this);
    private byte[] mac;

    public static void main(String[] args) throws IOException {
        new LinkTest().roundTrip();
        new LinkTest().timeout();
        new LinkTest().nak();
        System.out.println("LinkTest OK");
    }

    @Override public void sendFrame(byte[] frame) { sent.add(frame); }
    @Override public void deliver(byte[] frame, int offset, int length) {
        check(offset == 14 && length <= frame.length - offset, "IPv4 slice bounds");
        delivered.add(Arrays.copyOfRange(frame, offset, offset + length));
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    private static int sum(byte[] data, int offset, int length, int seed) {
        for (int i = 0; i < length; i++) {
            seed += (data[offset + i] & 255) << (i % 2 == 0 ? 8 : 0);
            seed = (seed & 65535) + (seed >>> 16);
        }
        return seed;
    }

    private static int udpSum(byte[] data) {
        return sum(data, 34, data.length - 34, sum(data, 26, 8, 17 + data.length - 34));
    }

    private static void fillIp(ByteBuffer b, int source, int destination, int protocol) {
        b.put((byte) 0x45).put((byte) 0).putShort((short) (b.capacity() - 14));
        b.putInt(0).put((byte) 64).put((byte) protocol).putShort((short) 0).putInt(source).putInt(destination);
        b.putShort(24, (short) ~sum(b.array(), 14, 20, 0));
    }

    private byte[] dhcp(byte[] request, int type) {
        // Odd UDP length exercises the final-octet checksum case.
        ByteBuffer b = ByteBuffer.allocate(343);
        b.put(mac).put(HUB).putShort((short) 0x0800);
        fillIp(b, ROUTER, request[26] == 0 ? -1 : CLIENT, 17);
        b.putShort((short) 67).putShort((short) 68).putShort((short) (b.capacity() - 34)).putShort((short) 0);
        b.putInt(0x02010600).put(request, 46, 4);
        b.position(58).putInt(type == 6 ? 0 : CLIENT).putInt(ROUTER);
        b.position(70).put(mac);
        b.position(278).putInt(0x63825363).putShort((short) 0x3501).put((byte) type);
        b.putShort((short) 0x3604).putInt(ROUTER);
        b.putShort((short) 0x0104).putInt(0xffffff00);
        b.putShort((short) 0x0304).putInt(ROUTER);
        b.putShort((short) 0x0604).putInt(DNS);
        b.putShort((short) 0x3304).putInt(80);
        b.put((byte) -1);
        b.putShort(40, (short) ~udpSum(b.array()));
        return b.array();
    }

    private byte[] arp(int opcode, int from) {
        ByteBuffer b = ByteBuffer.allocate(42);
        b.put(mac).put(HUB).putShort((short) 0x806);
        b.putInt(0x00010800).putShort((short) 0x0604).putShort((short) opcode);
        b.put(HUB).putInt(from).put(mac).putInt(CLIENT);
        return b.array();
    }

    private byte[] payload(int source, int destination) {
        ByteBuffer b = ByteBuffer.allocate(14 + 28);
        b.put(mac).put(HUB).putShort((short) 0x0800);
        fillIp(b, source, destination, 1);
        b.putLong(0x0800f7ff00000000L); // ICMP echo
        return b.array();
    }

    private static boolean dhcpClient(byte[] f, int type) {
        return f.length == 342 && (f[284] & 255) == type && sum(f, 14, 20, 0) == 65535
                && udpSum(f) == 65535 && ByteBuffer.wrap(f).getInt(278) == 0x63825363;
    }

    private byte[] start() throws IOException {
        check(!link.ready() && link.address() == null && link.dns() == null, "initial state");
        link.tick(0);
        byte[] discover = sent.remove();
        mac = Arrays.copyOfRange(discover, 6, 12);
        check(dhcpClient(discover, 1) && (mac[0] & 3) == 2, "DHCP DISCOVER");
        link.tick(1_000);
        byte[] retry = sent.remove();
        check(dhcpClient(retry, 1) && ByteBuffer.wrap(discover).getInt(46)
                == ByteBuffer.wrap(retry).getInt(46), "retransmission");
        byte[] response = dhcp(retry, 2);
        for (int i = 0; i < response.length; i++) link.receive(Arrays.copyOf(response, i));
        byte[] wrong = response.clone();
        wrong[46] ^= 1;
        wrong[40] = wrong[41] = 0; // UDP checksums are optional for IPv4.
        link.receive(wrong);
        wrong[46] ^= 1;
        wrong[70] ^= 1;
        link.receive(wrong);
        wrong[70] ^= 1;
        wrong[286] = (byte) 254; // Option runs past packet end.
        link.receive(wrong);
        wrong = response.clone();
        wrong[310] ^= 1;
        link.receive(wrong);
        check(sent.isEmpty(), "truncation, xid, MAC, options and checksum checks");
        link.receive(response);
        byte[] request = sent.remove();
        check(dhcpClient(request, 3) && !link.ready(), "DHCP REQUEST");
        return request;
    }

    private void roundTrip() throws IOException {
        byte[] request = start();
        link.receive(dhcp(request, 5));
        check(link.prefix() == 24 && "192.168.30.42".equals(link.address())
                && "192.168.30.1".equals(link.gateway()) && "1.1.1.1".equals(link.dns()), "lease");
        byte[] query = sent.remove();
        check(query[21] == 1 && ByteBuffer.wrap(query).getInt(38) == ROUTER, "gateway resolution");
        link.receive(arp(2, DNS));
        byte[] impostor = arp(2, ROUTER);
        impostor[11] = impostor[27] = 99;
        link.receive(impostor);
        check(!link.ready(), "rejected unrelated ARP");
        link.tick(2_000);
        check(sent.remove()[21] == 1, "ARP retry");
        link.receive(arp(2, ROUTER));
        check(link.ready(), "lease and MAC known");
        link.receive(arp(1, ROUTER));
        check(sent.remove()[21] == 2, "ARP reply");

        byte[] outbound = Arrays.copyOfRange(payload(CLIENT, DNS), 14, 42);
        byte[] scratch = Arrays.copyOf(outbound, 2048);
        link.transmit(scratch, outbound.length - 1);
        check(sent.isEmpty(), "TUN must not use stale bytes beyond the current read");
        link.transmit(scratch, outbound.length);
        Arrays.fill(scratch, (byte) 0);
        byte[] wrapped = sent.remove();
        check(Arrays.equals(HUB, Arrays.copyOf(wrapped, 6)) && Arrays.equals(mac,
                Arrays.copyOfRange(wrapped, 6, 12)) && Arrays.equals(outbound,
                Arrays.copyOfRange(wrapped, 14, 42)), "TUN to Ethernet");
        link.transmit(Arrays.copyOfRange(payload(ROUTER, DNS), 14, 42), 28);
        check(sent.isEmpty(), "blocked source spoof");
        byte[] inbound = payload(DNS, CLIENT);
        link.receive(payload(DNS, ROUTER));
        byte[] corrupt = inbound.clone();
        corrupt[22] ^= 1;
        link.receive(corrupt);
        corrupt = inbound.clone();
        corrupt[11] ^= 1;
        link.receive(corrupt);
        check(delivered.isEmpty(), "inbound filtering");
        link.receive(Arrays.copyOf(inbound, 60));
        check(Arrays.equals(Arrays.copyOfRange(inbound, 14, 42), delivered.remove()), "Ethernet to TUN");

        link.tick(41_000);
        byte[] renewal = sent.remove();
        check(dhcpClient(renewal, 3) && ByteBuffer.wrap(renewal).getInt(54) == CLIENT
                && ByteBuffer.wrap(renewal).getInt(30) == ROUTER, "T1 unicast renewal");
        link.tick(71_000);
        byte[] rebind = sent.remove();
        check(dhcpClient(rebind, 3) && ByteBuffer.wrap(rebind).getInt(30) == -1, "T2 broadcast rebind");
        link.receive(dhcp(rebind, 5));
        link.tick(82_000);
        check(link.ready() && sent.isEmpty(), "extended beyond original expiry");
        try {
            link.tick(152_000);
            throw new AssertionError("expiry not reported");
        } catch (IOException expected) {
            check(expected.getMessage().contains("expired"), "expiry");
        }
    }

    private void timeout() throws IOException {
        link.tick(0);
        try {
            link.tick(20_000);
            throw new AssertionError("timeout not reported");
        } catch (IOException expected) {
            check(expected.getMessage().contains("timed out"), "timeout");
        }
    }

    private void nak() throws IOException {
        byte[] request = start();
        try {
            link.receive(dhcp(request, 6));
            throw new AssertionError("NAK not reported");
        } catch (IOException expected) {
            check(expected.getMessage().contains("rejected"), "NAK");
        }
    }
}
