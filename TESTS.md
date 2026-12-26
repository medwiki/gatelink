# GateLink 1.9 verification

## Build and automated checks

The build uses Java 17, the Gradle 8.13 wrapper, Android Gradle Plugin 8.13.2 and Android SDK 35. The generated debug APK was checked with Android Build Tools. The manifest specifies minimum API 33, target API 35 and package `net.gatelink`. The repository excludes the generated APK, local SDK paths and signing keys.

| Area | Result and scope |
| --- | --- |
| Debug and release assembly | Both built. The debug APK signature verified with `apksigner`. The release build is unsigned. |
| Android lint | No errors. Warnings concern the target and compile SDK levels. The service-specific lint exception is documented in the manifest. |
| Relay list | Passed offline fixtures including nonstandard ports, UDP-only rows, conflicting columns, malformed addresses, duplicate tables and fallback metadata. |
| Device ping | A real loopback TCP server accepted a timed connection. Injected sockets exercised timeout, cancellation, duplicate addresses and concurrency limits. Invalid destinations were rejected. |
| SoftEther protocol | Passed PACK length and type checks, HTTP framing, login parameters, redirect and downgrade rejection. |
| Ethernet | Passed DHCP discovery, lease renewal, rebinding, failures, packet filtering, ARP and expiry tests. |
| DNS | Passed packet checksums, TCP segmentation, truncation, invalid inputs, configuration validation, SERVFAIL handling and HTTP response parsing. |
| Local DNS transports | Passed UDP, DoT, DoH fixed-length and chunked replies. Both TLS transports rejected a wrong hostname and an untrusted issuer. The harness redirects endpoints to loopback with disposable certificates and ports. |
| Android 13 appearance and info | Robolectric API 33 opened Settings, switched themes, restored Auto, checked system night mode and explicit light and dark overrides, restored the relay and DoT settings, retained an unsaved DoH form across recreation, verified the build number and opened both license texts. |
| Android 13 server list | Checked country counts, search, favorites, changes during refresh, Ping and Stop, measured latency ordering and recycled rows. Eight ping redraws updated the visible badge without any full-list invalidations. Fixture addresses used in the Ping button test are deliberately non-routable. |
| Android 15 framework | Robolectric API 35 rendered the idle and connected dashboard, directory, Log (off and on), Settings and custom DoH form at 320 × 640, 390 × 844 (day and night), 760 × 360 and 1024 × 720 dp. Checked Ping placement, appearance labels, speed changes and disconnect reset. |
| Speed and notifications | Android 13 and 15 framework tests used a simulated clock. The suite checked a one-second interval, counter deltas, delayed samples, one ongoing notification with a stable ID, no progress bars, alert suppression, repeated values, stop, screen-off suspension, wake, swipe dismissal and permission changes. |
| Log | Checked all three controls off at startup, independent IP and DNS collection, malformed packets, encrypted traffic exclusions, history across disabling and recreation, 12,000 entries without rollover, unchanged preferences, save cancellation, UTF-8 export to a simulated document provider and confirmed clearing. |
| Data path | A reusable TUN buffer was tested with truncated lengths, valid packets and overwritten bytes. Inbound delivery passed frame padding and packet-length checks. |

Run these checks from a terminal in the project root. In PowerShell, use `.\gradlew.bat` in place of `./gradlew`.

```sh
./gradlew :app:assembleDebug :app:lintDebug coreCheck
./gradlew -PuiChecks :app:testDebugUnitTest
```

The optional UI suite downloads Robolectric Android framework images on first use. Its screenshots are written to `app/build/ui-renders`. The examples under `screens` use synthetic data for session duration, traffic, log entries, relay lists and measured speeds. System colors vary with the device palette.

## Optional local server integration

The included LocalServerTest checks relay hostname validation, login, DHCP, ARP and two IPv4 echo packets through a loopback SoftEther server. This optional check was not run for 1.9.

To run it yourself, start a SoftEther server on 127.0.0.1 with a VPNGATE hub, an anonymous user named `vpn`, SecureNAT and DHCP enabled. Replace `HEX` with the local server certificate’s SHA-256 fingerprint and adjust the TCP port if necessary.

```sh
./gradlew runLocalServerTest -PlabPort=5555 -PlabFingerprint=HEX
```

## Remaining phone checks

A public relay and physical Android device were not tested in this build. These checks need a phone or emulator with network and VPN access.

- Install over 1.3.0 using the same signing key. Confirm the selected relay, favorites and DNS settings are preserved. Open Settings → About GateLink and verify version 1.9, build 5.
- With the VPN disconnected, choose a country and press Ping. Check progress, Stop and sorting by device ping. Verify the Reported value stays unchanged. Change the filter and refresh to check the country counts.
- Switch between Auto, Light, Dark and System. With Auto selected, change the Android theme and wallpaper palette. Verify the status bar, bottom navigation and dialogs stay readable.
- While connected, start a known transfer. Check both Mbps readings and the single silent status entry with its Disconnect action. Pause transfers, lock and wake the screen, and confirm speed recovers without a spike. Android may throttle status updates.
- Rotate with a partially edited DNS form open. Check both one- and two-column layouts, including the keyboard and Android Back.
- Open Log before connecting. Check that recording starts off. Enable it and test each switch independently, then disconnect and disable logging. Check history after rotation, cancel an export, then save a file and inspect it. Clear the in-memory log and check the saved file remains. Finish by force-stopping the app and verifying an empty log with all controls off.

### VPN and DNS checks

1. Open Servers, refresh, and compare a host and its TCP port against the SSL-VPN column on VPN Gate. Prefer an explicit TCP entry. Verify that the list remains available after closing and reopening the app.
2. Connect, grant Android VPN consent, and check the Android key icon, connection duration, assigned address and traffic counters. A certificate error should prevent connection. Try a different relay without relaxing certificate checks.
3. Open an HTTPS page. Verify that the public IPv4 address changes and that a separate IPv6 test cannot reach the network while the VPN is active.
4. Disconnect and repeat with UDP, DoT and DoH. Use a resolver you control or its diagnostic page. For encrypted modes, a wrong bootstrap IP must fail DNS resolution without silently falling back to plaintext. Account for system Private DNS, browser secure DNS and cached records.
5. Test notification disconnect, Android VPN revocation and a Wi-Fi to mobile handoff. Confirm normal networking is restored after disconnection. Reconnect manually if the relay becomes unreachable.

