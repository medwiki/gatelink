package net.gatelink.core;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/** Offline fixtures mirroring the public English table and iphone CSV layout. */
public final class DirectoryTest {
    private static final String IP = "219.100.37.81";
    private static final String HOST = "public-vpn-85.opengw.net";

    public static void main(String[] args) {
        String advertised = row(IP, "TCP:&nbsp;<b>1919</b><br>UDP: Supported");
        String table = "<table id='vg_hosts_table_id'><tr><td>Activity</td></tr></table>"
                + "<table id='vg_hosts_table_id'><tr><th>Country</th><th>DDNS</th></tr>"
                + advertised + advertised + row("47.158.154.33", "UDP: Supported")
                + row("178.207.237.228", "TCP: 65536")
                + row("178.207.237.227", "TCP: 0")
                + row("178.207.237.226", "TCP: 2000000")
                + row("178.207.237.225", "TCP: 2000").replace("SSL-VPN", "Other")
                    .replace("howto_softether.aspx", "other.aspx")
                + "</table>";
        List<Directory.Relay> list = Directory.html(table);
        require(list.size() == 1, "Do not import UDP-only, unrelated or duplicate entries");
        Directory.Relay relay = list.get(0);
        require(relay.host.equals(HOST) && relay.ip.equals(IP), "DDNS and IP");
        require(relay.country.equals("Japan") && relay.port == 1919 && !relay.inferred, "SSL-VPN column");
        require(relay.sessions == 1234 && relay.ping == 11 && relay.mbps == 434.23, "HTML quality fields");

        list = Directory.html("<table>" + advertised.replace("11 ms", "-")
                .replace("434.23 Mbps", "1.2 Gbps") + "</table>");
        require(list.size() == 1 && list.get(0).ping == -1 && list.get(0).mbps == 1200, "Missing ping");
        require(Directory.html("<html>Request unavailable</html>").isEmpty(), "Captive portal");

        String csv = "*vpn_servers\r\n#HostName,IP,Score,...\r\n"
                + csvRow("public-vpn-85", IP, "# comment\r\nproto tcp\r\nremote " + IP + " 443\r\n<ca>\r\n...")
                + csvRow(HOST, IP, "proto tcp-client\nremote " + HOST + " 443")
                + csvRow("vpn123", "47.158.154.33", "remote vpn123.opengw.net 1663 tcp-client")
                + csvRow("vpn456", "178.207.237.228", "proto udp\nremote 178.207.237.228 1195")
                + csvRow(HOST, IP, "proto tcp\nremote " + IP + " 456 udp")
                + csvRow(HOST, IP, "proto tcp\nremote other.opengw.net 456")
                + csvRow(HOST, IP, "proto tcp\nremote " + IP + " 65536")
                + csvRow(HOST, IP, "proto tcp\nremote 127.0.0.1 1234")
                + csvRow("bad.invalid", IP, "proto tcp\nremote " + IP + " 1234")
                + csvRow(HOST, IP, "proto udp\n<ca>\nremote " + IP + " 1234 tcp")
                + csvRow(HOST, IP, "").trim() + "!bad-base64\r\n*\r\n";
        list = Directory.csv(csv);
        require(list.size() == 2 && list.get(0).inferred && list.get(1).inferred, "Inferred TCP only");
        relay = list.get(0);
        require(relay.host.equals(HOST) && relay.ip.equals(IP) && relay.port == 443, "CSV hostname");
        require(relay.country.equals("Japan") && relay.ping == 8 && relay.sessions == 136
                && relay.mbps == 221.729353, "CSV quality fields");
        require(list.get(1).host.equals("vpn123.opengw.net") && list.get(1).port == 1663, "Inline protocol");

        for (String bad : new String[]{"127.0.0.1", "192.168.1.1", "172.31.0.2", "10.0.0.4",
                "0.0.0.0", "255.255.255.255", "224.0.0.1", "169.254.169.254", "192.0.2.1",
                "203.0.113.1", "100.65.1.133", "01.2.3.4", "256.1.1.1", "127.1", "localhost"}) {
            require(Directory.html("<table>" + row(bad, "TCP: 443") + "</table>").isEmpty(), bad);
            require(Directory.csv(csvRow(HOST, bad, "proto tcp\nremote " + bad + " 443")).isEmpty(), bad);
        }
        System.out.println("DirectoryTest passed");
    }

    private static String row(String address, String ssl) {
        return "<tr><td><img src='flag.png'><br>Japan</td>"
                + "<td><span>Public-VPN-85.opengw.net</span><br>" + address + "<br>(isp.example)</td>"
                + "<td>1,234 sessions<br>60 days<br>Total 14,035,516 users</td>"
                + "<td>434.23 Mbps<br>Ping: 11 ms<br>845,845.76 GB<br>Logging policy: 2 Weeks</td>"
                + "<td><a href='/en/howto_softether.aspx'>SSL-VPN<br>Connect guide</a><br>" + ssl + "</td>"
                + "<td>L2TP</td><td>OpenVPN<br>TCP: 995</td><td>MS-SSTP</td>"
                + "<td>By a volunteer. SSL-VPN TCP: 1234</td></tr>";
    }

    private static String csvRow(String name, String ip, String profile) {
        return name + "," + ip + ",2986872,8,221729353,Japan,JP,136,5220940693,3117460,"
                + "254023875821117,2weeks,Volunteer,\"Hello, world\","
                + Base64.getEncoder().encodeToString(profile.getBytes(StandardCharsets.US_ASCII)) + "\r\n";
    }

    private static void require(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }
}
