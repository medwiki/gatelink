# GateLink

GateLink is an independent [VPN Gate](https://www.vpngate.net/en/) client for Android 13 and newer. It connects directly to volunteer relays using SoftEther SSL-VPN over TCP. You can pick a server and connect without downloading an OpenVPN profile or installing a second app.

<p>
  <img src="screens/connected.png" width="245" alt="VPN status, transfer speeds and session totals">
  <img src="screens/servers.png" width="245" alt="Relay list with country filter and ping results">
  <img src="screens/log-dark.png" width="245" alt="Connection log in dark mode">
</p>

## Picking a server

Open **Servers**, choose a country and tap **Ping**. Then sort by **Lowest device ping**. The ping shown in the directory can differ quite a bit from what you measure on your own network.

GateLink measures how long it takes to open a TCP connection to each relay in the filtered list. Run this check before connecting. Otherwise, the test goes through the active VPN. A relay can answer quickly and still have a slow internet connection.

Tap a server to return to the VPN screen, turn on the switch and approve Android's VPN request. You can disconnect from the same screen or from the notification. The Mbps figures show how much traffic is passing through the tunnel, so zero is normal when the connection is idle.

## DNS

Disconnect before changing **Settings → DNS settings**. Automatic uses the DNS server supplied by the relay. You can also enter a resolver of your own.

| Mode | Example | Resolver IPv4 address |
| --- | --- | --- |
| Standard DNS (UDP) | `1.1.1.1` | Already supplied |
| DNS over TLS | `one.one.one.one` | `1.1.1.1` |
| DNS over HTTPS | `https://cloudflare-dns.com/dns-query` | `1.1.1.1` |

For encrypted DNS, GateLink connects to the IP address and checks the certificate against the hostname. If Android shows `192.0.2.53` as the DNS server, that's GateLink's internal forwarder. Apps that handle DNS themselves may use a different resolver.

## Privacy and troubleshooting

VPN Gate relays are run by volunteers. A relay operator can see where you connect and can read unencrypted traffic. Use HTTPS and read [VPN Gate's logging policy](https://www.vpngate.net/en/about_abuse.aspx) before connecting.

GateLink routes IPv4 through the tunnel and blocks IPv6 while connected. There's no kill switch. If the VPN drops, Android resumes normal networking. If you see a certificate error, refresh the server list and choose another relay.

To diagnose a failed connection, open **Log**, enable logging and try again. Logging is off by default. Destination IPs and DNS domains each have a separate switch. Cached lookups and queries encrypted by another app may be missing.

Entries stay in memory across disconnects. **Clear log** removes them, and Android discards them when the app process ends. Only **Save log** writes a file. Check that file for private network details before sharing it.

## Building GateLink 1.9

Open the repository root in Android Studio. Install Android SDK Platform 35 and Build Tools 35.0.0, then sync using the included Gradle 8.13 wrapper and JDK 17 or 21. If Android Studio selects Java 25, change **Gradle JDK** under **Settings → Build, Execution, Deployment → Build Tools → Gradle**.

To build a debug APK from the command line, run the following from the project root.

```sh
./gradlew :app:assembleDebug
```

On Windows, run `.\gradlew.bat :app:assembleDebug` in PowerShell. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. To update an existing installation, sign the APK with the same key you used before.

See [TESTS.md](TESTS.md) for the protocol checks, Android UI tests and device checklist.

## About the code

The [Java implementation](app/src/main/java/net/gatelink/core) follows the [SoftEther VPN protocol source](https://github.com/SoftEtherVPN/SoftEtherVPN_Stable/tree/ed17437af9719ac66acab30faa29e375d613c35f). It uses Android's `VpnService` for the tunnel and jsoup to read the relay directory. Third-party notices are in [licenses](licenses/).
