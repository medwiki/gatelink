package net.gatelink.core;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.function.Consumer;
import javax.net.ssl.*;

/**
 * A single, full-duplex SoftEther SSL-VPN TCP connection. See the source map in README.
 * The caller protects and connects the raw socket and owns cancellation by closing it.
 */
public final class SoftEther implements Closeable {
    private final SSLSocket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final String host;
    private final byte[] keepaliveBuffer = new byte[512];
    private int pending;
    public final int keepaliveMs;
    public final String tlsVersion;

    public SoftEther(Socket connected, String server, Consumer<String> progress) throws IOException {
        if (!server.matches("(?i)[a-z0-9.-]{1,253}")) throw new IOException("Invalid server name");
        host = server;
        connected.setTcpNoDelay(true);
        connected.setSoTimeout(15000);
        progress.accept("Verifying TLS certificate");
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) factory.createSocket(connected, server, connected.getPort(), true);
        SSLParameters parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        parameters.setProtocols(new String[]{"TLSv1.3","TLSv1.2"});
        if (!host.matches("[0-9.]+")) parameters.setServerNames(Collections.singletonList(new SNIHostName(host)));
        socket.setSSLParameters(parameters);
        socket.setSoTimeout(15000);
        socket.startHandshake();
        tlsVersion = socket.getSession().getProtocol();

        progress.accept("Opening SoftEther session");
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 32768));
        out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 16384));
        post("connect", "image/jpeg", "VPNCONNECT".getBytes(StandardCharsets.US_ASCII));
        Pack hello = response();
        if (hello.dataLength("random") != 20 || hello.string("hello").isEmpty())
            throw new IOException("This port did not return a SoftEther hello");
        progress.accept("Joining VPNGATE");
        post("vpn", "application/octet-stream", login().encode());
        Pack welcome = response();
        checkWelcome(welcome);
        int timeout = welcome.number("timeout");
        if (timeout <= 0) timeout = 20000;
        keepaliveMs = Math.max(500, Math.min(5000, timeout/3));
        socket.setSoTimeout(Math.max(20000, Math.min(90000, timeout)));
    }

    static Pack login() {
        byte[] id = new byte[20];
        new SecureRandom().nextBytes(id);
        String agent = "GateLink Android VPN Client";
        // SoftEther wire compatibility version. Authtype 2 sends the public password inside TLS.
        return new Pack().put("method","login").put("hubname","VPNGATE").put("username","vpn")
                .put("authtype",2).put("plain_password","vpn")
                .put("client_str",agent).put("client_ver",444).put("client_build",9807)
                .put("hello",agent).put("version",444).put("build",9807).put("client_id",0)
                .put("protocol",0).put("max_connection",1).put("use_encrypt",1)
                .put("use_fast_rc4",0).put("use_compress",0).put("half_connection",0)
                .put("require_bridge_routing_mode",0).put("require_monitor_mode",0)
                .put("qos",0).put("use_udp_acceleration",0).put("unique_id",id);
    }

    static void checkWelcome(Pack p) throws IOException {
        int code = p.number("error");
        if (code != 0) {
            String reason = switch (code) {
                case 7,9,12 -> "Public VPN Gate login rejected";
                case 8,10 -> "VPNGATE hub unavailable";
                case 13 -> "Relay timed out";
                case 15,16,20,63 -> "Relay is full";
                case 87,127 -> "Client rejected by relay policy";
                default -> "SoftEther session rejected";
            };
            throw new IOException(reason + " (error " + code + ")");
        }
        if (p.number("redirect") != 0) throw new IOException("Relay requested a redirect. Choose another relay.");
        if (p.number("use_encrypt") != 1 || p.number("use_fast_rc4") != 0 ||
                p.number("use_compress") != 0 || p.number("half_connection") != 0 ||
                p.number("use_udp_acceleration") != 0 || p.number("qos") != 0 ||
                p.dataLength("session_key") != 20) throw new IOException("Unsupported or insecure SoftEther session");
    }

    private void post(String target, String mime, byte[] data) throws IOException {
        out.writeBytes("POST /vpnsvc/" + target + ".cgi HTTP/1.1\r\nHost: " + host +
                "\r\nContent-Type: " + mime + "\r\nConnection: Keep-Alive\r\nContent-Length: " +
                data.length + "\r\n\r\n");
        out.write(data);
        out.flush();
    }

    private Pack response() throws IOException {
        for (int i=0; i<31; i++) {
            Pack result = readResponse(in);
            if (result.number("noop") != 2) return result;
        }
        throw new IOException("Too many SoftEther interim responses");
    }

    static Pack readResponse(DataInputStream input) throws IOException {
        StringBuilder header = new StringBuilder();
        while (true) {
            if (header.length() >= 16384) throw new IOException("Oversized SoftEther header");
            int c = input.readUnsignedByte();
            header.append((char)c);
            if (c == '\n' && header.length() >= 4 && header.substring(header.length()-4).equals("\r\n\r\n")) break;
        }
        String[] lines = header.toString().split("\r\n");
        if (!lines[0].matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException("Relay did not accept SSL-VPN");
        int length = -1;
        for (String line : lines) {
            int i = line.indexOf(':');
            if (i < 0) continue;
            String key = line.substring(0,i).trim();
            if (key.equalsIgnoreCase("Transfer-Encoding")) throw new IOException("Unexpected HTTP encoding");
            if (!key.equalsIgnoreCase("Content-Length")) continue;
            String value = line.substring(i+1).trim();
            if (length != -1 || !value.matches("[0-9]{1,8}")) throw new IOException("Invalid HTTP length");
            length = Integer.parseInt(value);
        }
        if (length < 4 || length > 1048576) throw new IOException("Invalid SoftEther response size");
        byte[] body = new byte[length];
        input.readFully(body);
        return Pack.decode(body);
    }

    public synchronized void send(byte[] frame) throws IOException {
        if (frame.length < 14 || frame.length > 1518) throw new IOException("Invalid Ethernet size");
        out.writeInt(1);
        out.writeInt(frame.length);
        out.write(frame);
        out.flush();
    }

    public synchronized void keepAlive() throws IOException {
        out.writeInt(-1);
        out.writeInt(4);
        out.writeInt(0);
        out.flush();
    }

    /** Read one Ethernet frame or a keepalive (null). One reader only. */
    public byte[] read() throws IOException {
        if (pending == 0) {
            int count = in.readInt();
            if (count == -1) {
                int n = in.readInt();
                if (n < 0 || n > keepaliveBuffer.length) throw new IOException("Invalid keepalive");
                in.readFully(keepaliveBuffer, 0, n);
                return null;
            }
            if (count < 0 || count > 65536) throw new IOException("Invalid Ethernet batch size");
            if (count == 0) return null;
            pending = count;
        }
        pending--;
        int len = in.readInt();
        if (len < 0 || len > 16384) throw new IOException("Invalid Ethernet block");
        byte[] frame = new byte[len];
        in.readFully(frame);
        return frame;
    }
    @Override public void close() throws IOException { socket.close(); }
}
