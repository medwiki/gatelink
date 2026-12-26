package net.gatelink.core;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import javax.net.ssl.HttpsURLConnection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads only VPN Gate's public HTTPS directory. No relay is contacted during refresh. */
public final class Directory {
    private static final String SITE = "https://www.vpngate.net";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ROWS = 512;
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern HOST = Pattern.compile("(?i)(?<![.a-z0-9_-])(" + LABEL
            + "\\.opengw\\.net)(?![.a-z0-9_-])");
    private static final Pattern IPV4 = Pattern.compile("(?<![.0-9])((?:[0-9]{1,3}\\.){3}[0-9]{1,3})(?![.0-9])");
    private static final Pattern TCP = Pattern.compile("(?i)TCP\\s*:\\s*([0-9]{1,5})(?![0-9])");
    private static final Pattern SESSIONS = Pattern.compile("(?i)([0-9][0-9,]{0,10})\\s*sessions?\\b");
    private static final Pattern PING = Pattern.compile("(?i)Ping\\s*:\\s*([0-9]{1,6})\\s*ms");
    private static final Pattern SPEED = Pattern.compile("(?i)([0-9][0-9,]{0,9}(?:\\.[0-9]+)?)\\s*([kmg])bps");
    private static final Pattern TCP_PROTO = Pattern.compile("tcp[46]?(?:-client)?");

    private Directory() {}

    public static final class Relay {
        public final String host, ip, country;
        public final int port, ping, sessions;
        public final double mbps;
        public final boolean inferred;

        public Relay(String host, String ip, String country, int port, int ping,
                     int sessions, double mbps, boolean inferred) {
            this.host = host;
            this.ip = ip;
            this.country = country;
            this.port = port;
            this.ping = ping;
            this.sessions = sessions;
            this.mbps = mbps;
            this.inferred = inferred;
        }
    }

    public static List<Relay> fetch() throws IOException {
        IOException primary;
        try {
            List<Relay> rows = html(download("/en/"));
            if (!rows.isEmpty()) return rows;
            primary = new IOException("VPN Gate listed no usable SSL-VPN TCP relays");
        } catch (IOException e) {
            primary = e;
        }
        if (Thread.currentThread().isInterrupted()) throw primary;
        try {
            List<Relay> rows = csv(download("/api/iphone/"));
            if (!rows.isEmpty()) return rows;
            throw new IOException("No matching TCP endpoints in the backup list");
        } catch (IOException e) {
            primary.addSuppressed(e);
            throw primary;
        }
    }

    private static String download(String path) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(SITE + path).openConnection();
        connection.setConnectTimeout(7_000);
        connection.setReadTimeout(8_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "GateLink (Android)");
        connection.setRequestProperty("Accept-Language", "en");
        long started = System.nanoTime();
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("VPN Gate directory returned HTTP " + status);
            if (connection.getContentLengthLong() > MAX_BYTES) throw new IOException("Directory too large");
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    if (System.nanoTime() - started > 18_000_000_000L)
                        throw new SocketTimeoutException("VPN Gate directory timed out");
                    if (out.size() + n > MAX_BYTES) throw new IOException("Directory too large");
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    static List<Relay> html(String body) {
        Map<String, Relay> rows = new LinkedHashMap<>();
        Document doc = Jsoup.parse(body);
        // VPN Gate reuses the same table ID for activity, ranking and relay tables.
        // Inspect direct cells of each row instead of stopping at the first ID.
        for (Element tr : doc.getElementsByTag("tr")) {
            Elements cells = tr.children();
            if (cells.size() < 5 || !cells.get(1).normalName().equals("td")) continue;
            if (cells.get(1).selectFirst("table") != null) continue;
            String identity = cells.get(1).text();
            Matcher hostMatch = HOST.matcher(identity), address = IPV4.matcher(identity);
            if (!hostMatch.find() || !address.find()) continue;
            String host = hostMatch.group(1).toLowerCase(Locale.ROOT);
            String ip = address.group(1);
            if (!publicIp(ip)) continue;

            // Country, DDNS/IP, sessions, line quality, SSL-VPN. A TCP number in
            // another column (or in a volunteer's message) is never a native port.
            Element ssl = cells.get(4);
            String protocol = ssl.text();
            if (!protocol.toUpperCase(Locale.ROOT).contains("SSL-VPN")
                    && ssl.selectFirst("a[href*=howto_softether]") == null) continue;
            int port = capture(TCP, protocol);
            if (port < 1 || port > 65535) continue;
            String quality = cells.get(3).text();
            double mbps = 0;
            Matcher speed = SPEED.matcher(quality);
            if (speed.find()) {
                mbps = Double.parseDouble(speed.group(1).replace(",", ""));
                char unit = Character.toLowerCase(speed.group(2).charAt(0));
                if (unit == 'g') mbps *= 1000;
                if (unit == 'k') mbps /= 1000;
            }
            Relay relay = new Relay(host, ip, country(cells.get(0).text()), port,
                    capture(PING, quality), capture(SESSIONS, cells.get(2).text()), mbps, false);
            rows.putIfAbsent(ip + ":" + port, relay);
            if (rows.size() >= MAX_ROWS) break;
        }
        return new ArrayList<>(rows.values());
    }

    static List<Relay> csv(String body) {
        Map<String, Relay> rows = new LinkedHashMap<>();
        for (String line : body.split("\\r?\\n")) {
            if (line.isEmpty() || line.startsWith("*") || line.startsWith("#") || line.length() > 131072)
                continue;
            // Fixed leading columns and trailing metadata. Operator and message
            // fields in the middle are untrusted free text and may contain commas.
            String[] columns = line.split(",", 15);
            if (columns.length < 15) continue;
            String host = field(columns[0]).toLowerCase(Locale.ROOT);
            if (!host.contains(".")) host += ".opengw.net";
            String ip = field(columns[1]);
            if (!HOST.matcher(host).matches() || !publicIp(ip)) continue;
            String encoded = field(line.substring(line.lastIndexOf(',') + 1));
            int port = tcpHint(encoded, host, ip);
            if (port < 1 || port > 65535) continue;
            long bps;
            try { bps = Long.parseLong(field(columns[4])); }
            catch (NumberFormatException e) { bps = 0; }
            Relay relay = new Relay(host, ip, country(field(columns[5])), port,
                    integer(field(columns[3])), integer(field(columns[7])), Math.max(0, bps) / 1e6, true);
            rows.putIfAbsent(ip + ":" + port, relay);
            if (rows.size() >= MAX_ROWS) break;
        }
        return new ArrayList<>(rows.values());
    }

    // The CSV lacks a native SSL-VPN port. Some relays advertise a shared TCP
    // listener in their profile. Read only transport and port for the *same*
    // directory endpoint, never import a profile, follow a redirect or run it.
    private static int tcpHint(String encoded, String host, String ip) {
        if (encoded.isEmpty()) return -1;
        String text;
        try { text = new String(Base64.getDecoder().decode(encoded), StandardCharsets.US_ASCII); }
        catch (IllegalArgumentException e) { return -1; }
        boolean tcp = false;
        int candidate = -1;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim().toLowerCase(Locale.ROOT);
            if (line.startsWith("<")) break; // Ignore inline certificates, keys and other blocks.
            if (!line.startsWith("proto ") && !line.startsWith("remote ")
                    && !line.startsWith("proto\t") && !line.startsWith("remote\t")) continue;
            String[] words = line.split("\\s+", 5);
            if (words.length >= 2 && words[0].equals("proto")) {
                tcp = TCP_PROTO.matcher(words[1]).matches();
            } else if (words.length >= 3 && words[0].equals("remote")
                    && (ip.equals(words[1]) || host.equals(words[1]))) {
                int port = integer(words[2]);
                if (port < 1 || port > 65535) continue;
                if (words.length < 4 || words[3].startsWith("#") || words[3].startsWith(";"))
                    candidate = port;
                else if (TCP_PROTO.matcher(words[3]).matches()) return port;
            }
        }
        return tcp ? candidate : -1;
    }

    private static String field(String value) {
        String trimmed = value.trim();
        return trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")
                ? trimmed.substring(1, trimmed.length() - 1) : trimmed;
    }

    private static String country(String value) {
        String label = value.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        return label.isEmpty() || label.length() > 96 ? "Unknown" : label;
    }

    private static int capture(Pattern pattern, String text) {
        Matcher match = pattern.matcher(text);
        return match.find() ? integer(match.group(1).replace(",", "")) : -1;
    }

    private static int integer(String text) {
        if (text.isEmpty() || text.length() > 9) return -1;
        int value = 0;
        for (int i = 0; i < text.length(); i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
        }
        return value;
    }

    /** Canonical dotted decimal only, excluding local, private and special-use networks. */
    public static boolean publicIp(String ip) {
        if (!IPV4.matcher(ip).matches()) return false;
        String[] parts = ip.split("\\.");
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            octets[i] = integer(parts[i]);
            if (octets[i] > 255 || (parts[i].length() > 1 && parts[i].startsWith("0"))) return false;
        }
        int a = octets[0], b = octets[1], c = octets[2];
        if (a == 0 || a == 10 || a == 127 || a >= 224) return false;
        if (a == 100 && b >= 64 && b < 128) return false;
        if (a == 169 && b == 254 || a == 172 && b >= 16 && b <= 31) return false;
        if (a == 192 && (b == 168 || b == 0 && (c == 0 || c == 2) || b == 88 && c == 99)) return false;
        if (a == 198 && (b == 18 || b == 19 || b == 51 && c == 100)) return false;
        return !(a == 203 && b == 0 && c == 113);
    }
}
