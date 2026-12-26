package net.gatelink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Switch;
import net.gatelink.core.Directory.Relay;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,qualifiers="w360dp-h740dp-320dpi")
public class LogTest {
    @After public void resetTestProcess() {
        ConnectionLog.enable(false);
        ConnectionLog.options(false,false);
        ConnectionLog.clear();
    }
    static final byte[] QUERY={1,2,1,0,0,1,0,0,0,0,0,0,3,'W','W','W',7,'e','x','a','m','p','l','e',3,'o','r','g',0,0,1,0,1};
    private static void put(byte[] p,int pos,int n) {
        p[pos]=(byte)(n>>>8);
        p[pos+1]=(byte)n;
    }
    static byte[] packet(int proto,int port,byte[] body) {
        int h=proto==6?40:28;
        byte[] p=new byte[h+body.length];
        p[0]=0x45;
        put(p,2,p.length);
        p[9]=(byte)proto;
        p[16]=(byte)203;
        p[18]=113;
        p[19]=7;
        put(p,22,port);
        if (proto==6) {
            p[32]=0x50;
            p[33]=2;
        } else put(p,24,p.length-20);
        System.arraycopy(body,0,p,h,body.length);
        return p;
    }
    static void send(byte[] p) { ConnectionLog.outgoing(p,p.length); }
    @Test public void defaultOffAndIndependentOptions() throws Exception {
        assertFalse(ConnectionLog.enabled());
        assertFalse(ConnectionLog.ips());
        assertFalse(ConnectionLog.domains());
        byte[] udp=packet(17,53,QUERY);
        ConnectionLog.info("first");
        ConnectionLog.error("before opt-in");
        send(udp);
        ConnectionLog.dnsQuestion(QUERY);
        assertEquals(0,ConnectionLog.size());
        ConnectionLog.enable(true);
        ConnectionLog.info("Verifying TLS certificate");
        send(udp);
        assertEquals(1,ConnectionLog.size());
        ConnectionLog.options(true,false);
        send(udp);
        send(udp);
        assertEquals(2,ConnectionLog.size());
        assertEquals("UDP  203.0.113.7:53",ConnectionLog.get(1).text);
        byte[] tcp=packet(6,443,"sensitive content".getBytes(StandardCharsets.UTF_8));
        send(tcp);
        tcp[33]=16;
        send(tcp);
        assertEquals(3,ConnectionLog.size());
        assertEquals("TCP  203.0.113.7:443",ConnectionLog.get(2).text);
        ConnectionLog.options(false,true);
        send(udp);
        assertEquals(4,ConnectionLog.size());
        assertEquals("A  www.example.org",ConnectionLog.get(3).text);
        byte[] dnsTcp=new byte[2+QUERY.length];
        put(dnsTcp,0,QUERY.length);
        System.arraycopy(QUERY,0,dnsTcp,2,QUERY.length);
        send(packet(6,53,dnsTcp));
        ConnectionLog.dnsQuestion(QUERY);
        assertEquals(6,ConnectionLog.size());
        ConnectionLog.enable(false);
        send(udp);
        ConnectionLog.error("disabled log");
        ConnectionLog.dnsQuestion(QUERY);
        ConnectionLog.newSession();
        assertEquals(6,ConnectionLog.size());
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        ConnectionLog.write(out,ConnectionLog.snapshot());
        String text=out.toString("UTF-8");
        assertTrue(text.contains("TCP  203.0.113.7:443"));
        assertTrue(text.contains("www.example.org"));
        assertFalse(text.contains("sensitive"));
        assertFalse(text.contains("disabled log"));
        assertFalse(text.contains("before opt-in"));
        ConnectionLog.enable(true);
        ConnectionLog.clear();
        assertTrue(ConnectionLog.enabled());
        assertEquals(0,ConnectionLog.size());
        send(udp);
        assertEquals(1,ConnectionLog.size());
    }

    @Test public void ignoreMalformedOrEncryptedTraffic() {
        ConnectionLog.enable(true);
        ConnectionLog.options(false,true);
        byte[] udp=packet(17,53,QUERY);
        for(int i=0;i<udp.length;i++) ConnectionLog.outgoing(udp,i);
        byte[] bad=udp.clone(); bad[40]=(byte)0xc0; send(bad);
        bad=udp.clone(); bad[30]=(byte)0x80; send(bad);
        bad=udp.clone(); bad[45]=10; send(bad);
        bad=udp.clone(); bad[6]=0x20; send(bad);
        send(packet(6,853,QUERY));
        send(packet(17,443,QUERY));
        send(packet(6,443,QUERY));
        Random rng=new Random(7);
        for (int i=0;i<3000;i++) {
            byte[] p=new byte[rng.nextInt(190)];
            rng.nextBytes(p);
            if (p.length>12) {
                p[2]=1; p[3]=0; p[4]=0; p[5]=1;
            }
            ConnectionLog.dnsQuestion(p);
            send(packet(i%2==0?17:6,53,p));
        }
        assertEquals(0,ConnectionLog.size());
    }

    @Test public void noRolloverOrSavedSettings() {
        Profile p=new Profile(RuntimeEnvironment.getApplication());
        var before=p.data.getAll();
        ConnectionLog.enable(true);
        ConnectionLog.options(true,true);
        for(int i=0;i<12000;i++) ConnectionLog.info("event "+i);
        ConnectionLog.newSession();
        ConnectionLog.enable(false);
        assertEquals(12000,ConnectionLog.size());
        assertEquals("event 0",ConnectionLog.get(0).text);
        assertEquals("event 11999",ConnectionLog.get(11999).text);
        assertEquals(before,p.data.getAll());
    }

    @Test public void tabRecreationExplicitExportAndManualClear() throws Exception {
        Profile p=new Profile(RuntimeEnvironment.getApplication());
        Relay r=new Relay("test.opengw.net","192.0.2.1","Japan",443,1,1,2,false);
        p.cache(List.of(r));
        p.select(r);
        var controller=Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a=controller.get();
        LinearLayout nav=(LinearLayout)Minimum.field(a,"nav");
        assertNotNull(Minimum.find(nav.getChildAt(2),"Log"));
        nav.getChildAt(2).performClick();
        View decor=a.getWindow().getDecorView();
        assertFalse(Minimum.find(decor,"Clear log").isEnabled());
        assertFalse(Minimum.find(decor,"Save log").isEnabled());
        Minimum.chooseItem(a,"Enable logging");
        ((Switch)Minimum.find(decor,"Destination IPs")).performClick();
        ((Switch)Minimum.find(decor,"DNS domains")).performClick();
        assertTrue(ConnectionLog.ips());
        assertTrue(ConnectionLog.domains());
        ConnectionLog.info("Check 1");
        send(packet(17,53,QUERY));
        assertEquals(3,ConnectionLog.size());
        Minimum.chooseItem(a,"Disable logging");
        nav.getChildAt(0).performClick();
        nav.getChildAt(2).performClick();
        controller.recreate();
        a=controller.get();
        assertFalse(ConnectionLog.enabled());
        assertEquals(3,ConnectionLog.size());
        Minimum.chooseItem(a,"Save log");
        Intent create=shadowOf(a).getNextStartedActivity();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT,create.getAction());
        assertTrue(create.getStringExtra(Intent.EXTRA_TITLE).endsWith(".log"));
        a.onActivityResult(LogPage.SAVE,Activity.RESULT_CANCELED,null);
        assertEquals(3,ConnectionLog.size());
        Uri uri=Uri.parse("content://test.local/selected.log");
        CountDownLatch finished=new CountDownLatch(1);
        ByteArrayOutputStream out=new ByteArrayOutputStream() {
            public void close() { finished.countDown(); }
        };
        shadowOf(a.getContentResolver()).registerOutputStreamSupplier(uri,()->out);
        Minimum.chooseItem(a,"Save log");
        a.onActivityResult(LogPage.SAVE,Activity.RESULT_OK,new Intent().setData(uri));
        assertTrue(finished.await(5,TimeUnit.SECONDS));
        assertTrue(out.toString("UTF-8").contains("www.example.org"));
        assertEquals(3,ConnectionLog.size());
        Minimum.chooseItem(a,"Clear log");
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(3,ConnectionLog.size());
        Minimum.chooseItem(a,"Clear log");
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(0,ConnectionLog.size());
        controller.pause().stop().destroy();
    }
}
