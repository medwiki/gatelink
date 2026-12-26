package net.gatelink;

import android.app.*;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.VpnService;
import android.os.*;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import net.gatelink.core.*;
import net.gatelink.core.Directory.Relay;
import javax.net.ssl.SSLHandshakeException;
import java.net.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** One VPN at a time, controlled only by this application or the Android VPN manager. */
public final class GateService extends VpnService {
    static final String CONNECT = "net.gatelink.CONNECT", STOP = "net.gatelink.STOP";
    private static final int NOTIFICATION = 21;
    private static final String CHANNEL = "vpn_status";
    private final Handler main = new Handler(Looper.getMainLooper());
    private Session current;
    // The visible dashboard installs one callback and releases it when stopped.
    // Both registration and invocation happen on the main thread.
    static Runnable onSample;
    private static void notifyDashboard() {
        if (onSample != null) onSample.run();
    }

    static final class Status {
        final String host;
        final AtomicLong sent = new AtomicLong(), received = new AtomicLong();
        volatile String stage = "Connecting", address = "", gateway = "", resolver = "", error = "";
        volatile long since;
        volatile Speed rates = Speed.ZERO;
        final boolean running;
        Status(String host) { this.host = host; running = !host.isEmpty(); }
        boolean connected() { return running && since != 0; }
    }
    static volatile Status status = new Status("");

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** One main-thread sampler and one quiet foreground notification per session. */
    final class Monitor extends BroadcastReceiver implements Runnable {
        private static final int PERIOD_MS = 1000;
        private static final String DISMISSED = "net.gatelink.NOTIFICATION_DISMISSED";
        private final Speed.Meter meter = new Speed.Meter();
        private final Status info;
        private NotificationManager notifications;
        private Notification.Builder builder;
        private Speed published;
        private boolean registered, dismissed, canUpdate;

        Monitor(Status info) { this.info = info; }

        void start() {
            Context context = GateService.this;
            notifications = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL, "VPN connection",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            channel.enableVibration(false);
            notifications.createNotificationChannel(channel);
            PendingIntent stop = PendingIntent.getService(context, 1,
                    new Intent(context, GateService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
            PendingIntent hidden = PendingIntent.getBroadcast(context, 2,
                    new Intent(DISMISSED).setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE);
            builder = new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_gate)
                    .setContentTitle("Connecting to VPN Gate").setContentText(info.host)
                    .setContentIntent(openApp()).setDeleteIntent(hidden)
                    .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true).setOnlyAlertOnce(true)
                    .setShowWhen(false).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    .addAction(new Notification.Action.Builder(null, "Disconnect", stop).build());
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(DISMISSED);
            filter.addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
            filter.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
            registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
            registered = true;
            startForeground(NOTIFICATION, builder.build());
        }

        @Override public void onReceive(Context context, Intent intent) {
            if (!registered) return;
            if (DISMISSED.equals(intent.getAction())) {
                // Android allows swiping away some ongoing notifications. Respect that choice.
                dismissed = true;
                canUpdate = false;
            } else if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                main.removeCallbacks(this);
                info.rates = Speed.ZERO;
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                if (info.connected()) resume();
            } else {
                refreshVisibility();
                published = null;
            }
        }

        private void refreshVisibility() {
            // Check channel state on visibility changes, never on the sampling path.
            NotificationChannel channel = notifications.getNotificationChannel(CHANNEL);
            canUpdate = !dismissed && notifications.areNotificationsEnabled() && channel != null
                    && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        }

        void connected() {
            if (getSystemService(PowerManager.class).isInteractive()) resume();
            else notifyDashboard();
        }

        private void resume() {
            main.removeCallbacks(this);
            refreshVisibility();
            // Do not count traffic during screen-off time as an instantaneous burst.
            meter.baseline(SystemClock.elapsedRealtime(), info.received.get(), info.sent.get());
            main.postDelayed(this, PERIOD_MS);
            display(Speed.ZERO);
        }

        @Override public void run() {
            // Schedule first so rendering and notification IPC do not extend each interval.
            main.postDelayed(this, PERIOD_MS);
            display(meter.sample(SystemClock.elapsedRealtime(), info.received.get(), info.sent.get()));
        }

        private void display(Speed speed) {
            info.rates = speed;
            notifyDashboard();
            if (!canUpdate || speed == published) return;
            builder.setContentTitle("↓ " + speed.down + " Mbps    ↑ " + speed.up + " Mbps")
                    .setSubText("VPN connected");
            try {
                // Android replaces the existing foreground entry when the ID is unchanged.
                notifications.notify(NOTIFICATION, builder.build());
                published = speed;
            } catch (SecurityException denied) {
                canUpdate = false;
            }
        }

        void stop() {
            main.removeCallbacks(this);
            if (registered) {
                registered = false;
                unregisterReceiver(this);
                stopForeground(STOP_FOREGROUND_REMOVE);
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !CONNECT.equals(intent.getAction())) {
            if (current != null) current.cancel(); else stopSelf();
            return START_NOT_STICKY;
        }
        if (current != null) return START_NOT_STICKY;
        Profile profile = new Profile(this);
        Relay server = profile.selected();
        if (server == null) {
            ConnectionLog.error("No server selected");
            stopSelf();
            return START_NOT_STICKY;
        }
        ConnectionLog.newSession();
        ConnectionLog.info("Server "+server.host+" · "+server.ip+":"+server.port);
        Session s = new Session(profile, server);
        current = s;
        status = s.info;
        notifyDashboard();
        try {
            if (VpnService.prepare(this) != null) {
                s.timer.shutdownNow();
                ConnectionLog.error("Android VPN permission was revoked");
                end(s,"VPN permission was revoked. Turn VPN on to request access.");
                return START_NOT_STICKY;
            }
            s.monitor.start();
            new Thread(s,"GateLink-session").start();
        } catch (RuntimeException e) {
            s.timer.shutdownNow();
            ConnectionLog.error("Android could not start the VPN service");
            end(s,"Android could not start the VPN. Check VPN permission and try again.");
        }
        return START_NOT_STICKY;
    }

    private void end(Session s, String error) {
        if (current != s) return;
        current = null;
        Status idle = new Status("");
        idle.error = error;
        status = idle;
        s.monitor.stop();
        notifyDashboard();
        stopSelf();
    }

    @Override public void onRevoke() {
        ConnectionLog.info("VPN permission revoked by Android");
        main.post(() -> { if (current != null) current.cancel(); else stopSelf(); });
    }
    @Override public void onDestroy() {
        if (current != null) {
            current.cancel();
            current.monitor.stop();
            current = null;
            status = new Status("");
            notifyDashboard();
        }
        super.onDestroy();
    }
    private static String describe(Exception e) {
        if (e instanceof SSLHandshakeException)
            return "TLS verification failed. Check the phone clock and relay name, or select another server.";
        if (e instanceof SocketTimeoutException) return "The relay timed out. Try refreshing the list.";
        if (e instanceof EOFException) return "The relay closed the connection.";
        if (e instanceof ConnectException) return "The relay refused the connection. Try another server.";
        if (e instanceof SecurityException) return "Android denied VPN access. Check VPN settings.";
        String message = e.getMessage();
        return message == null || message.isBlank() ? "Disconnected. Try another relay." :
                message.substring(0,Math.min(220,message.length()));
    }

    private final class Session implements Runnable, Link.IO {
        final Relay server;
        final Status info;
        final Monitor monitor;
        final String mode, endpoint, bootstrap;
        final ScheduledExecutorService timer = Executors.newScheduledThreadPool(3);
        final AtomicReference<Exception> failure = new AtomicReference<>();
        volatile Socket socket;
        volatile boolean cancelled, done;
        volatile SoftEther tunnel;
        volatile ParcelFileDescriptor tun;
        volatile DnsProxy proxy;
        volatile FileOutputStream output;
        volatile long lastRead;
        final Link link = new Link(this);
        final Object writer = new Object();

        Session(Profile profile, Relay server) {
            this.server = server;
            info = new Status(server.host);
            monitor = new Monitor(info);
            mode = profile.mode();
            endpoint = profile.endpoint(mode);
            bootstrap = profile.bootstrap(mode);
        }

        private void abort(Exception cause) {
            if (done) return;
            if (cause != null) failure.compareAndSet(null,cause);
            closeQuietly(socket); // Interrupt TLS read, connect or a blocked writer.
        }
        void cancel() {
            if (cancelled) return;
            cancelled = true;
            ConnectionLog.info("Disconnect requested");
            info.stage = "Disconnecting";
            notifyDashboard();
            new Thread(() -> abort(null),"GateLink-cancel").start();
        }
        private void check() throws IOException {
            if (cancelled || done || failure.get() != null) throw new IOException("Connection stopped");
        }
        private void stage(String s) {
            if (!cancelled) {
                info.stage = s;
                ConnectionLog.info(s);
                main.post(GateService::notifyDashboard);
            }
        }

        @Override public void run() {
            try {
                long begin = SystemClock.elapsedRealtime();
                timer.scheduleWithFixedDelay(() -> {
                    long now = SystemClock.elapsedRealtime();
                    if ((lastRead == 0 && now - begin > 35000) || (lastRead != 0 && now - lastRead > 95000))
                        abort(new SocketTimeoutException());
                },1,1,TimeUnit.SECONDS);
                socket = new Socket(Proxy.NO_PROXY);
                check();
                socket.bind(new InetSocketAddress(0));
                if (!protect(socket)) throw new IOException("Could not protect the relay socket");
                stage("Contacting relay");
                socket.connect(new InetSocketAddress(server.ip,server.port),10000);
                check();
                ConnectionLog.info("TCP connected in "+(SystemClock.elapsedRealtime()-begin)+" ms");
                tunnel = new SoftEther(socket,server.host,this::stage);
                ConnectionLog.info(tunnel.tlsVersion+" verified · SoftEther session established");
                lastRead = SystemClock.elapsedRealtime();
                stage("Requesting network address");
                link.tick(lastRead);
                timer.scheduleWithFixedDelay(() -> {
                    try { if (!cancelled && !done) link.tick(SystemClock.elapsedRealtime()); }
                    catch (Exception e) { abort(e); }
                },500,500,TimeUnit.MILLISECONDS);
                timer.scheduleWithFixedDelay(() -> {
                    try { if (!cancelled && !done) tunnel.keepAlive(); }
                    catch (Exception e) { abort(e); }
                },tunnel.keepaliveMs,tunnel.keepaliveMs,TimeUnit.MILLISECONDS);

                while (!cancelled) {
                    byte[] frame = tunnel.read();
                    lastRead = SystemClock.elapsedRealtime();
                    if (frame != null) link.receive(frame);
                    if (tun == null && link.ready()) establishTun();
                }
            } catch (Exception e) { failure.compareAndSet(null,e); }
            finally {
                done = true;
                timer.shutdownNow();
                closeQuietly(socket);
                closeQuietly(tunnel);
                closeQuietly(proxy);
                closeQuietly(tun);
                Exception reason=failure.get();
                if (!cancelled && reason!=null) {
                    // No raw messages, resolver URLs, packet data or credentials in history.
                    String detail=(reason instanceof SSLHandshakeException || reason instanceof SocketTimeoutException
                            || reason instanceof EOFException || reason instanceof ConnectException
                            || reason instanceof SecurityException) ? describe(reason) : "Network or protocol error";
                    ConnectionLog.error(info.stage+" · "+detail);
                }
                ConnectionLog.info("Disconnected · "+info.received.get()+" B received · "+info.sent.get()+" B sent");
                main.post(() -> end(this, cancelled || failure.get()==null ? "" : describe(failure.get())));
            }
        }

        private void establishTun() throws IOException {
            check();
            stage("Configuring Android VPN");
            String ip = link.address();
            String dns = link.dns();
            ConnectionLog.info("DHCP lease "+ip+"/"+link.prefix()+" · Gateway "+link.gateway());
            if (!"Automatic".equals(mode)) {
                proxy = new DnsProxy(mode,endpoint,bootstrap,ip,this::toAndroid);
                proxy.onQuestion(ConnectionLog::dnsQuestion);
                dns = DnsProxy.VIRTUAL;
            }
            ConnectionLog.info("DNS mode · "+mode);
            if (dns == null) throw new IOException("Relay supplied no DNS address. Choose a custom DNS server.");
            info.address = ip;
            info.gateway = link.gateway();
            info.resolver = proxy == null ? dns : endpoint;
            // IPv4 default route. Android blocks IPv6 because it is never allowed for this VPN.
            tun = new Builder().setSession("GateLink · " + server.host)
                    .setConfigureIntent(openApp()).setMtu(1350).setBlocking(true)
                    .addAddress(ip,link.prefix()).addRoute("0.0.0.0",0)
                    .addDnsServer(dns).establish();
            if (tun == null) throw new IOException("VPN permission was revoked");
            check();
            output = new FileOutputStream(tun.getFileDescriptor());
            info.since = SystemClock.elapsedRealtime();
            if (!cancelled) {
                info.stage = "Connected";
                ConnectionLog.info("VPN connected · IPv4 default route · MTU 1350");
            }
            new Thread(this::fromAndroid,"GateLink-tun").start();
            main.post(() -> {
                if (!done && !cancelled && current == this) monitor.connected();
            });
        }

        private void fromAndroid() {
            try {
                FileDescriptor fd = tun.getFileDescriptor();
                FileInputStream input = new FileInputStream(fd);
                StructPollfd poll = new StructPollfd();
                poll.fd = fd;
                poll.events = (short) OsConstants.POLLIN;
                StructPollfd[] targets = { poll };
                byte[] buf = new byte[2048];
                while (!done && !cancelled) {
                    if (Os.poll(targets,500) == 0) continue;
                    check();
                    int n = input.read(buf);
                    if (n < 0) throw new EOFException();
                    if (n < 20 || (buf[0] >> 4) != 4) continue;
                    // Both consumers finish with the reusable TUN buffer before the next read.
                    if (proxy != null && proxy.intercept(buf,n)) continue;
                    ConnectionLog.outgoing(buf,n);
                    link.transmit(buf,n);
                    info.sent.addAndGet(n);
                }
            } catch (Exception e) { if (!cancelled && !done) abort(e); }
        }

        @Override public void sendFrame(byte[] frame) throws IOException { tunnel.send(frame); }
        @Override public void deliver(byte[] frame, int offset, int length) throws IOException {
            int source = offset + 12;
            if (proxy != null && length >= 20 && (frame[source]&255)==192 && frame[source+1]==0
                    && frame[source+2]==2 && frame[source+3]==53)
                return; // A relay cannot impersonate the virtual resolver.
            if (output != null) {
                toAndroid(frame, offset, length);
                info.received.addAndGet(length);
            }
        }
        private void toAndroid(byte[] packet) throws IOException {
            toAndroid(packet, 0, packet.length);
        }
        private void toAndroid(byte[] packet, int offset, int length) throws IOException {
            synchronized (writer) {
                if (!done && !cancelled && output != null) output.write(packet, offset, length);
            }
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) {}
    }
}
