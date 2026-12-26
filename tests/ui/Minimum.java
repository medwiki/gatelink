package net.gatelink;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import android.widget.*;
import android.view.*;
import java.util.*;
import net.gatelink.core.Directory.Relay;
import java.lang.reflect.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33, qualifiers="w360dp-h760dp-320dpi")
public class Minimum {
    static Object field(Object o,String n) throws Exception {
        Field f=o.getClass().getDeclaredField(n); f.setAccessible(true);return f.get(o);
    }
    static TextView find(View v,String text) {
        if(v instanceof TextView t && text.equals(t.getText().toString())) return t;
        if(v instanceof ViewGroup g) for(int i=0;i<g.getChildCount();i++) {
            TextView found=find(g.getChildAt(i),text);
            if(found!=null) return found;
        }
        return null;
    }
    static void settingsTab(MainActivity a) throws Exception {
        LinearLayout nav=(LinearLayout)field(a,"nav");
        Assert.assertEquals(4,nav.getChildCount());
        Assert.assertNotNull(find(nav.getChildAt(3),"Settings"));
        nav.getChildAt(3).performClick();
    }
    static void chooseItem(MainActivity a,String label) {
        View row=find(a.getWindow().getDecorView(),label);
        Assert.assertNotNull(label,row);
        while (!row.isClickable()) row=(View)row.getParent();
        row.performClick();
    }
    @Test public void unsavedDnsSurvivesRecreationAndBackReturnsToSettings() throws Exception {
        Profile p=new Profile(RuntimeEnvironment.getApplication());
        Relay relay=new Relay("relay.opengw.net","192.0.2.14","Japan",443,9,1,20,false);
        p.cache(List.of(relay));
        p.select(relay);
        var c=Robolectric.buildActivity(MainActivity.class).setup();
        settingsTab(c.get());
        chooseItem(c.get(),"DNS settings");
        ((RadioGroup)field(c.get(),"modes")).getChildAt(3).performClick();
        ((EditText)field(c.get(),"endpoint")).setText("https://resolver.example/dns-query");
        ((EditText)field(c.get(),"bootstrap")).setText("192.0.2.77");
        c.recreate();
        MainActivity a=c.get();
        Assert.assertEquals("https://resolver.example/dns-query",((EditText)field(a,"endpoint")).getText().toString());
        Assert.assertEquals("192.0.2.77",((EditText)field(a,"bootstrap")).getText().toString());
        LinearLayout bar=(LinearLayout)field(a,"bar");
        bar.getChildAt(1).performClick();
        Assert.assertNotNull(find(a.getWindow().getDecorView(),"Appearance"));
        Assert.assertEquals("Automatic",p.mode());
        c.pause().stop().destroy();
    }
    @Test public void settings() throws Exception {
        Profile p=new Profile(RuntimeEnvironment.getApplication());
        Relay r=new Relay("public-vpn-85.opengw.net","219.100.37.81","Japan",443,11,166,434.23,false);
        p.cache(Arrays.asList(r,new Relay("vpn799794865.opengw.net","135.180.93.53","United States",1919,3,97,408.81,false)));
        p.select(r);
        var c=Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a=c.get();
        LinearLayout nav=(LinearLayout)field(a,"nav");
        nav.getChildAt(1).performClick();
        BaseAdapter adapter=(BaseAdapter)field(a,"adapter");
        Assert.assertEquals(2,adapter.getCount());
        ViewGroup row=(ViewGroup)adapter.getView(1,null,new ListView(a));
        row.getChildAt(0).performClick();
        Assert.assertEquals(1919,p.selected().port);
        settingsTab(a);
        chooseItem(a,"DNS settings");
        RadioGroup group=(RadioGroup)field(a,"modes");
        group.getChildAt(2).performClick();
        ((EditText)field(a,"endpoint")).setText("dns.google");
        ((EditText)field(a,"bootstrap")).setText("8.8.8.8");
        find(a.getWindow().getDecorView(),"Save DNS settings").performClick();
        Assert.assertEquals("DoT",p.mode());
        Assert.assertEquals("dns.google",p.endpoint("DoT"));
        c.pause().stop().destroy();
        var d=Robolectric.buildActivity(MainActivity.class).setup();

        Assert.assertNotNull(find(d.get().getWindow().getDecorView(),"United States"));
        settingsTab(d.get());
        Assert.assertNotNull(find(d.get().getWindow().getDecorView(),"DoT · dns.google"));
        d.pause().stop().destroy();
    }
}
