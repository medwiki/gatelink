package net.gatelink;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import android.widget.*;
import android.view.*;
import android.graphics.*;
import java.io.*;
import java.util.*;
import net.gatelink.core.Directory.Relay;
import java.lang.reflect.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, qualifiers="w390dp-h844dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class Smoke {
    @After public void resetTestProcess() {
        ConnectionLog.enable(false);
        ConnectionLog.options(false,false);
        ConnectionLog.clear();
    }
    MainActivity a;
    static Object field(Object o,String n) throws Exception {
        Field f=o.getClass().getDeclaredField(n); f.setAccessible(true);return f.get(o);
    }
    void show(int n) throws Exception {
        Method m=MainActivity.class.getDeclaredMethod("show",int.class);m.setAccessible(true);m.invoke(a,n);
    }
    void capture(String name) throws Exception {
        View v=a.getWindow().getDecorView();
        android.content.res.Configuration conf=a.getResources().getConfiguration();
        int w=a.dp(conf.screenWidthDp),h=a.dp(conf.screenHeightDp);
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
        v.layout(0,0,w,h);Bitmap b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        new File(System.getProperty("shots")).mkdirs();
        try(FileOutputStream out = new FileOutputStream(System.getProperty("shots")+"/"+name+".png")){
            b.compress(Bitmap.CompressFormat.PNG,100,out);
        }
    }
    @Test public void checkApp() throws Exception { render(""); }
    @Test @Config(qualifiers="w390dp-h844dp-night-420dpi")
    public void checkDark() throws Exception { render("-dark"); }
    @Test @Config(qualifiers="w1024dp-h720dp-land-240dpi")
    public void checkTablet() throws Exception { render("-tablet"); }
    @Test @Config(qualifiers="w320dp-h640dp-320dpi")
    public void checkSmallPhone() throws Exception { render("-small"); }
    @Test @Config(qualifiers="w760dp-h360dp-land-320dpi")
    public void checkLandscape() throws Exception { render("-land"); }

    @SuppressWarnings("unchecked")
    private void render(String suffix) throws Exception {
        Profile p=new Profile(RuntimeEnvironment.getApplication());
        p.setAppearance(3);
        List<Relay> rows=Arrays.asList(
                new Relay("public-vpn-85.opengw.net","219.100.37.81","Japan",443,11,166,434.23,false),
                new Relay("vpn799794865.opengw.net","135.180.93.53","United States",1919,3,97,408.81,false),
                new Relay("public-vpn-121.opengw.net","219.100.37.88","Japan",443,31,122,164.1,false),
                new Relay("vpn413578.opengw.net","192.0.2.30","Korea Republic of",443,26,71,312.4,false),
                new Relay("vpn72391.opengw.net","192.0.2.40","Germany",443,6,89,286.4,false));
        p.cache(rows);
        p.select(rows.get(0));
        p.toggle(rows.get(1));
        var c=Robolectric.buildActivity(MainActivity.class).setup();
        a=c.get();
        Assert.assertEquals(suffix.equals("-dark"),a.dark);
        Assert.assertEquals(suffix.equals("-tablet")||suffix.equals("-land"),a.wide);
        Assert.assertTrue(a.expressive);
        Assert.assertNotNull(GateService.onSample);
        var icon=(android.graphics.drawable.AdaptiveIconDrawable)a.getDrawable(R.drawable.ic_launcher);
        Assert.assertNotNull(icon.getMonochrome());
        Assert.assertNotNull(icon.getForeground());
        capture("home"+suffix);
        View decor=a.getWindow().getDecorView();
        Assert.assertNotNull(Minimum.find(decor,"Server"));
        Assert.assertNull(Minimum.find(decor,"Connection"));
        GateService.Status sample=new GateService.Status(rows.get(0).host);
        sample.stage="Connected";
        sample.address="192.168.30.10";
        sample.gateway="192.168.30.1";
        sample.resolver="192.168.30.1";
        sample.since=android.os.SystemClock.elapsedRealtime()-2852000;
        sample.received.set(796572672);
        sample.sent.set(23868928);
        sample.rates=Speed.of(74.52,16.38);
        GateService.status=sample;
        GateService.onSample.run();
        ((Switch)field(a,"toggle")).jumpDrawablesToCurrentState();
        capture("connected"+suffix);
        Assert.assertNotNull(Minimum.find(a.getWindow().getDecorView(),"74.52"));
        Assert.assertNotNull(Minimum.find(a.getWindow().getDecorView(),"16.38"));
        GateService.status=new GateService.Status("");
        GateService.onSample.run();
        Assert.assertNull(Minimum.find(a.getWindow().getDecorView(),"74.52"));
        // Fixture values for checking layout. No sockets are opened by UI screenshots.
        Map<String,Integer> results=(Map<String,Integer>)field(a,"measurements");
        int[] times={17,106,29,42,-1};
        for (int i=0;i<rows.size();i++) {
            Relay row=rows.get(i); results.put(Profile.id(row)+"@"+row.ip,times[i]);
        }
        show(1);
        capture("servers"+suffix);
        Assert.assertEquals(rows.size(),((BaseAdapter)field(a,"adapter")).getCount());
        TextView button=(TextView)field(a,"pingButton");
        int[] xy=new int[2]; button.getLocationInWindow(xy);
        View bar=(View)field(a,"bar");
        Assert.assertTrue(xy[1]>=bar.getBottom());
        Assert.assertTrue(button.getWidth()>=a.dp(88));
        Assert.assertTrue(button.getLineCount()>0);
        show(2);
        capture("log-off"+suffix);
        Minimum.chooseItem(a,"Enable logging");
        Switch ips=(Switch)Minimum.find(decor,"Destination IPs");
        Switch domains=(Switch)Minimum.find(decor,"DNS domains");
        ips.performClick(); domains.performClick();
        ips.jumpDrawablesToCurrentState(); domains.jumpDrawablesToCurrentState();
        for (String stage:List.of("Connection requested","TCP connected in 17 ms",
                "Verifying TLS certificate","Opening SoftEther session","Joining VPNGATE",
                "TLSv1.3 verified · SoftEther session established","Requesting network address",
                "DHCP lease 192.168.30.10/24 · Gateway 192.168.30.1","DNS mode · DoH",
                "VPN connected · IPv4 default route · MTU 1350"))
            ConnectionLog.info(stage);
        ConnectionLog.dnsQuestion(LogTest.QUERY);
        LogTest.send(LogTest.packet(6,443,new byte[0]));
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(300,java.util.concurrent.TimeUnit.MILLISECONDS);
        capture("log"+suffix);
        Assert.assertEquals(12,ConnectionLog.size());
        Assert.assertNotNull(Minimum.find(decor,"TCP  203.0.113.7:443"));
        Assert.assertNotNull(Minimum.find(decor,"A  www.example.org"));
        show(3);
        capture("settings"+suffix);
        for (String label: List.of("Auto","System","Light","Dark")) {
            TextView t=Minimum.find(a.getWindow().getDecorView(),label);
            Assert.assertTrue(label,t.getLineCount()==1 && t.getTextSize()>0);
        }
        Minimum.chooseItem(a,"DNS settings");
        RadioGroup group=(RadioGroup)field(a,"modes");
        group.check(group.getChildAt(3).getId());
        Assert.assertTrue(((RadioButton)group.getChildAt(3)).isChecked());
        group.jumpDrawablesToCurrentState();
        capture("dns"+suffix);
        Assert.assertEquals("https://cloudflare-dns.com/dns-query",((EditText)field(a,"endpoint")).getText().toString());
        Assert.assertEquals("1.1.1.1",((EditText)field(a,"bootstrap")).getText().toString());
        c.pause().stop().destroy();
        Assert.assertNull(GateService.onSample);
    }
}
