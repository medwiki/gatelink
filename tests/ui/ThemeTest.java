package net.gatelink;

import android.app.AlertDialog;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import net.gatelink.core.Directory.Relay;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import java.util.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33, qualifiers="w360dp-h760dp-notnight-320dpi")
public class ThemeTest {
    private Profile profile;
    @Before public void setup() {
        profile=new Profile(RuntimeEnvironment.getApplication());
        Relay r=new Relay("public-vpn-85.opengw.net","219.100.37.81","Japan",443,11,166,434.23,false);
        profile.cache(Collections.singletonList(r));
        profile.select(r);
        profile.setDns("DoT","dns.google","8.8.8.8");
    }
    @Test public void switchPersistsAndInfoLicensesOpen() throws Exception {
        var c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a=c.get();
        Assert.assertFalse(a.dark);
        View decor=a.getWindow().getDecorView();
        Assert.assertEquals(View.GONE, ((View)Minimum.field(a,"details")).getVisibility());
        Assert.assertNull(Minimum.find(decor,"SoftEther SSL-VPN   ·   TCP   ·   IPv4"));
        Assert.assertTrue(a.expressive);
        Assert.assertNull(Minimum.find(decor,"DNS settings"));
        Assert.assertNull(Minimum.find(decor,"Server certificate"));
        Assert.assertNull(Minimum.find(decor,"Appearance"));
        Minimum.settingsTab(a);
        Assert.assertNotNull(Minimum.find(decor,"Material 3 Expressive"));
        Minimum.chooseItem(a,"Dark");
        Assert.assertEquals(2,profile.appearance());
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        a=c.get();
        Assert.assertTrue(a.dark);
        Assert.assertTrue(Color.luminance(a.background)<.15);
        Assert.assertTrue(Color.luminance(a.ink)>.5);
        Assert.assertFalse(a.expressive);
        Assert.assertNotNull(Minimum.find(a.getWindow().getDecorView(),"DoT · dns.google"));
        Minimum.chooseItem(a,"About GateLink");
        AlertDialog about=ShadowAlertDialog.getLatestAlertDialog();
        View root=about.getWindow().getDecorView();
        Assert.assertNotNull(Minimum.find(root,"Version "+BuildConfig.VERSION_NAME+"  ·  Build "+BuildConfig.VERSION_CODE));
        for (String name : new String[]{"SoftEther VPN","jsoup "+a.getString(R.string.jsoup_version)}) {
            TextView row=Minimum.find(root,name);
            Assert.assertNotNull(row);
            ((View)row.getParent().getParent()).performClick();
            AlertDialog terms=ShadowAlertDialog.getLatestAlertDialog();
            Assert.assertNotSame(about,terms);
            Assert.assertTrue(contains(terms.getWindow().getDecorView(),name.startsWith("jsoup")?"MIT License":"Apache License"));
            terms.dismiss();
        }
        about.dismiss();
        Minimum.chooseItem(a,"Auto");
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        Assert.assertTrue(c.get().expressive);
        ((LinearLayout)Minimum.field(c.get(),"nav")).getChildAt(0).performClick();
        Assert.assertNotNull(Minimum.find(c.get().getWindow().getDecorView(),"Japan"));
        c.pause().stop().destroy();
    }

    static boolean contains(View v,String text) {
        if (v instanceof TextView t && t.getText().toString().contains(text)) return true;
        if (v instanceof ViewGroup g) for (int i=0;i<g.getChildCount();i++)
            if (contains(g.getChildAt(i),text)) return true;
        return false;
    }

    @Test @Config(qualifiers="w360dp-h760dp-night-320dpi")
    public void followSystemAndForceLight() {
        profile.setAppearance(0);
        var c=Robolectric.buildActivity(MainActivity.class).setup();
        Assert.assertEquals(Configuration.UI_MODE_NIGHT_YES,
                c.get().getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK);
        Assert.assertTrue(c.get().dark);
        c.pause().stop().destroy();
        profile.setAppearance(1);
        c=Robolectric.buildActivity(MainActivity.class).setup();
        Assert.assertFalse(c.get().dark);
        Assert.assertTrue(Color.luminance(c.get().background)>.8);
        c.pause().stop().destroy();
    }
}
