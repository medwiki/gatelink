package net.gatelink;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** No network or VPN permission required. Run the real monitor against simulated Android time. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=33)
public class SpeedTest {
    private ServiceController<GateService> controller;
    private GateService service;
    private GateService.Status status;
    private GateService.Monitor monitor;
    private NotificationManager manager;
    private int ticks;

    @Before public void setup() {
        controller = Robolectric.buildService(GateService.class).create();
        service = controller.get();
        status = new GateService.Status("test.opengw.net");
        manager = service.getSystemService(NotificationManager.class);
        shadowOf(manager).setNotificationsEnabled(true);
        shadowOf(service.getSystemService(PowerManager.class)).turnScreenOn(true);
        GateService.onSample = () -> {
            assertSame(Looper.getMainLooper(), Looper.myLooper());
            ticks++;
        };
        monitor = service.new Monitor(status);
        monitor.start();
    }

    @After public void cleanup() {
        GateService.onSample = null;
        monitor.stop();
        controller.destroy();
    }

    private void connect() {
        status.since = Math.max(1, SystemClock.elapsedRealtime());
        monitor.connected();
    }

    private void advance(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    private StatusBarNotification onlyEntry() {
        StatusBarNotification[] entries = manager.getActiveNotifications();
        assertEquals(1, entries.length);
        return entries[0];
    }

    @Test public void oneSecondTicksReplaceOneQuietEntryAndSkipUnchangedRates() {
        int id = onlyEntry().getId();
        connect();
        assertEquals(1, ticks);
        status.received.addAndGet(1_250_000);
        status.sent.addAndGet(250_000);
        advance(999);
        assertEquals(1, ticks);
        advance(1);
        assertEquals(2, ticks);
        assertEquals("10.00", status.rates.down);
        assertEquals("2.00", status.rates.up);
        StatusBarNotification first = onlyEntry();
        Notification n = first.getNotification();
        assertEquals(id, first.getId());
        assertEquals("↓ 10.00 Mbps    ↑ 2.00 Mbps", n.extras.getString(Notification.EXTRA_TITLE));
        assertEquals(0, n.extras.getInt(Notification.EXTRA_PROGRESS));
        assertEquals(0, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX));
        assertTrue((n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertTrue((n.flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertEquals(1, n.actions.length);
        assertEquals("Disconnect", n.actions[0].title.toString());
        assertNull(manager.getNotificationChannel(n.getChannelId()).getSound());
        assertFalse(manager.getNotificationChannel(n.getChannelId()).shouldVibrate());

        Speed previous = status.rates;
        status.received.addAndGet(1_250_000);
        status.sent.addAndGet(250_000);
        advance(1000);
        assertEquals(3, ticks);
        assertSame(previous, status.rates);
        assertEquals(first.getPostTime(), onlyEntry().getPostTime());
        advance(1000);
        assertSame(Speed.ZERO, status.rates);
        assertEquals(id, onlyEntry().getId());
        assertEquals(0, onlyEntry().getNotification().extras.getInt(Notification.EXTRA_PROGRESS));
        long idle = onlyEntry().getPostTime();
        advance(3000);
        assertEquals(idle, onlyEntry().getPostTime());
        assertEquals(7, ticks);
        monitor.stop();
        advance(1000);
        assertEquals(7, ticks);
        assertEquals(0, manager.getActiveNotifications().length);
    }

    @Test public void screenOffSuspendsSamplingAndDiscardsSleepingTraffic() {
        connect();
        shadowOf(service.getSystemService(PowerManager.class)).turnScreenOn(false);
        shadowOf(Looper.getMainLooper()).idle();
        status.received.set(50_000_000);
        advance(5000);
        assertEquals(1, ticks);
        shadowOf(service.getSystemService(PowerManager.class)).turnScreenOn(true);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, ticks);
        status.sent.set(125_000);
        advance(1000);
        assertEquals(3, ticks);
        assertEquals("0.00", status.rates.down);
        assertEquals("1.00", status.rates.up);
    }

    @Test @Config(sdk=35)
    public void dismissalStopsRepostingWithoutDisablingDashboard() throws Exception {
        connect();
        StatusBarNotification item = onlyEntry();
        manager.cancel(item.getId());
        item.getNotification().deleteIntent.send();
        shadowOf(Looper.getMainLooper()).idle();
        status.sent.addAndGet(250_000);
        advance(1000);
        assertEquals("2.00", status.rates.up);
        assertEquals(0, manager.getActiveNotifications().length);
    }

    @Test public void notificationPermissionDoesNotGateDashboard() {
        shadowOf(manager).setNotificationsEnabled(false);
        long posted = onlyEntry().getPostTime();
        connect();
        status.received.set(250_000);
        advance(1000);
        assertEquals("2.00", status.rates.down);
        assertEquals(posted, onlyEntry().getPostTime());
        shadowOf(manager).setNotificationsEnabled(true);
        monitor.onReceive(service, new Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED));
        status.received.addAndGet(250_000);
        advance(1000);
        assertTrue(onlyEntry().getPostTime() > posted);
        assertEquals("2.00", status.rates.down);
    }

    @Test public void delayedTicksUseActualElapsedTimeAndLargeCounters() {
        Speed.Meter meter = new Speed.Meter();
        long start = 1L << 35;
        meter.baseline(1000, start, start);
        Speed sample = meter.sample(1800, start + 123_000, start + 246_000);
        assertEquals("1.23", sample.down);
        assertEquals("2.46", sample.up);
        assertSame(Speed.ZERO, meter.sample(1800, start, start));
        assertSame(Speed.ZERO, meter.sample(2200, 0, 0));
    }
}
