package net.gatelink;

import android.app.AlertDialog;
import android.database.DataSetObserver;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import net.gatelink.core.Directory.Relay;
import net.gatelink.core.RelayPing;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** Exercise the directory on the minimum supported API, using only cached fixtures. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=33, qualifiers="w360dp-h760dp-320dpi")
public class Filters {
    private static final Relay NORTH = relay("north-jp", 10, "Japan", 1);
    private static final Relay NORWAY = relay("north-no", 11, "Norway", 2);
    private static final Relay SOUTH = relay("south-jp", 12, "japan", 3);
    private static final Relay AUSTRALIA = relay("south-au", 13, "Australia", 99);

    private Profile profile;
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private BaseAdapter adapter;

    private static Relay relay(String name, int number, String country, int reported) {
        return new Relay(name + ".opengw.net", "192.0.2." + number, country, 443,
                reported, 4, 120.0, false);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private Object get(String name) throws Exception {
        return field(MainActivity.class, name).get(activity);
    }

    private void invoke(String name) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod(name);
        m.setAccessible(true);
        m.invoke(activity);
    }

    @Before public void openCachedDirectory() throws Exception {
        profile = new Profile(RuntimeEnvironment.getApplication());
        profile.data.edit().clear().commit();
        profile.cache(Arrays.asList(NORTH, NORWAY, SOUTH, AUSTRALIA));
        profile.select(NORTH);
        profile.toggle(NORWAY);
        profile.toggle(SOUTH);
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        assertEquals(false, get("loading"));
        ((ViewGroup)get("nav")).getChildAt(1).performClick();
        adapter = (BaseAdapter)get("adapter");
        expectRows(NORTH, NORWAY, SOUTH, AUSTRALIA);
    }

    @After public void closeDirectory() {
        if (controller != null) controller.pause().stop().destroy();
    }

    private void expectRows(Relay... expected) {
        assertEquals(expected.length, adapter.getCount());
        for (int i = 0; i < expected.length; i++) {
            assertTrue("Expected " + expected[i].host + " at row " + i,
                    Profile.same(expected[i], (Relay)adapter.getItem(i)));
        }
    }

    private ListView openCountries(String... expected) throws Exception {
        ((View)get("countryButton")).performClick();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);
        ListView list = dialog.getListView();
        assertEquals(expected.length, list.getCount());
        for (int i = 0; i < expected.length; i++)
            assertEquals(expected[i], list.getItemAtPosition(i).toString());
        return list;
    }

    private static void choose(ListView list, String label) {
        for (int i = 0; i < list.getCount(); i++) {
            if (label.equals(list.getItemAtPosition(i).toString())) {
                View row = list.getAdapter().getView(i, null, list);
                assertTrue(list.performItemClick(row, i, list.getItemIdAtPosition(i)));
                return;
            }
        }
        fail("Missing choice " + label);
    }

    private static EditText search(View v) {
        if (v instanceof EditText edit) return edit;
        if (v instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            EditText found = search(group.getChildAt(i));
            if (found != null) return found;
        }
        return null;
    }

    private void selectJapan() throws Exception {
        ListView list = openCountries("All countries (4)", "Australia (1)", "Japan (2)", "Norway (1)");
        choose(list, "Japan (2)");
        assertEquals("Japan", ((TextView)get("countryLabel")).getText().toString());
        assertEquals("Japan", profile.data.getString("country", null));
        expectRows(NORTH, SOUTH);
    }

    @Test public void countrySearchAndFavoritesIntersect() throws Exception {
        selectJapan();
        EditText text = search((View)get("page"));
        assertNotNull(text);
        text.setText("  NORTH  ");
        expectRows(NORTH);
        ((View)get("favoriteButton")).performClick();
        expectRows();
        assertFalse(((View)get("pingButton")).isEnabled());
        text.setText("192.0.2.12");
        expectRows(SOUTH);
        assertTrue(((View)get("pingButton")).isEnabled());
        text.setText("");
        expectRows(SOUTH);
        // Country counts represent the complete directory, independent of favorites.
        choose(openCountries("All countries (4)", "Australia (1)", "Japan (2)", "Norway (1)"),
                "All countries (4)");
        expectRows(NORWAY, SOUTH);
        ((View)get("favoriteButton")).performClick();
        expectRows(NORTH, NORWAY, SOUTH, AUSTRALIA);
        assertNull(get("ping"));
    }

    @Test public void pingStartsStopsAndOnlyTestsTheFilteredList() throws Exception {
        // TEST-NET-1 endpoints are rejected without opening a socket.
        selectJapan();
        TextView button = (TextView)get("pingButton");
        button.performClick();
        assertEquals("Stop", button.getText().toString());
        button.performClick();
        assertEquals("Ping", button.getText().toString());
        var looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
        looper.idle();
        Map<?, ?> samples = (Map<?, ?>)get("measurements");
        assertTrue(samples.isEmpty());
        button.performClick();
        for (int i=0; i<200 && get("ping")!=null; i++) {
            Thread.sleep(10);
            looper.idle();
        }
        assertNull(get("ping"));
        assertEquals("Ping", button.getText().toString());
        assertEquals(2, samples.size());
        Method key = MainActivity.class.getDeclaredMethod("endpointId", Relay.class);
        key.setAccessible(true);
        for (Relay relay : List.of(NORTH,SOUTH))
            assertEquals(-1,samples.get(key.invoke(null,relay)));
    }

    @SuppressWarnings("unchecked")
    @Test public void pingProgressUpdatesBadgesWithoutRebindingTheWholeList() throws Exception {
        ListView list = (ListView)get("servers");
        list.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY));
        list.layout(0, 0, 720, 1200);
        View first = list.getChildAt(0);
        assertNotNull(first);
        class Changes extends DataSetObserver {
            int count;
            @Override public void onChanged() { count++; }
        }
        Changes changes = new Changes();
        adapter.registerDataSetObserver(changes);
        // Keep a batch active without launching workers or opening sockets.
        field(MainActivity.class, "ping").set(activity, new RelayPing(List.of(), (r, ms) -> {}));
        Map<String, Integer> samples = (Map<String, Integer>)get("measurements");
        samples.put(Profile.id(NORTH)+"@"+NORTH.ip, 42);
        for (int i=0; i<8; i++) invoke("paintResults");
        assertEquals(0, changes.count);
        assertSame(first, list.getChildAt(0));
        assertNotNull(Minimum.find(first, "42 ms"));

        // An explicit sort and batch completion both require order updates.
        field(MainActivity.class, "sort").setInt(activity, 4);
        invoke("filter");
        assertEquals(1, changes.count);
        samples.put(Profile.id(SOUTH)+"@"+SOUTH.ip, 8);
        invoke("finishPing");
        assertEquals(2, changes.count);
        expectRows(SOUTH, NORTH, NORWAY, AUSTRALIA);
        adapter.unregisterDataSetObserver(changes);
    }

    /** Perform the result-handling part of refresh without calling Directory.fetch(). */
    private void replaceDirectory(Relay... rows) throws Exception {
        List<Relay> updated = Arrays.asList(rows);
        profile.cache(updated);
        field(MainActivity.class, "source").set(activity, updated);
        invoke("rebuildCountries");
        invoke("filter");
    }

    @Test public void refreshKeepsValidSelectionAndClearsDisappearingCountry() throws Exception {
        selectJapan();
        Relay estonia = relay("tallinn", 20, "Estonia", 18);
        replaceDirectory(estonia, NORTH);
        expectRows(NORTH);
        assertEquals("Japan", profile.data.getString("country", null));
        replaceDirectory(estonia, NORWAY);
        assertEquals("", profile.data.getString("country", null));
        assertEquals("All countries", ((TextView)get("countryLabel")).getText().toString());
        expectRows(estonia, NORWAY);
        choose(openCountries("All countries (2)", "Estonia (1)", "Norway (1)"), "Estonia (1)");
        expectRows(estonia);
    }

    @Test public void staleCountryDialogCannotHideTheNewDirectory() throws Exception {
        ListView oldChoices = openCountries("All countries (4)", "Australia (1)", "Japan (2)", "Norway (1)");
        replaceDirectory(NORWAY);
        choose(oldChoices, "Japan (2)");
        expectRows(NORWAY);
        assertEquals("All countries", ((TextView)get("countryLabel")).getText().toString());
    }

    @SuppressWarnings("unchecked")
    @Test public void measuredPingSortsBeforeMissingAndFailedSamples() throws Exception {
        // Inject results by full endpoint ID. No probes are launched.
        Method key = MainActivity.class.getDeclaredMethod("endpointId", Relay.class);
        key.setAccessible(true);
        Map<String, Integer> samples = (Map<String, Integer>)get("measurements");
        samples.put((String)key.invoke(null, NORTH), -1);
        samples.put((String)key.invoke(null, SOUTH), 83);
        samples.put((String)key.invoke(null, AUSTRALIA), 9);
        TextView sort = Minimum.find((View)get("page"), "Sort");
        assertNotNull(sort);
        sort.performClick();
        choose(ShadowAlertDialog.getLatestAlertDialog().getListView(), "Lowest device ping");
        expectRows(AUSTRALIA, SOUTH, NORWAY, NORTH);
        assertNull(get("ping"));

        // Recycled rows must hide an old measurement when the next relay is untested.
        ListView parent = (ListView)get("servers");
        View row = adapter.getView(0, null, parent);
        TextView badge = Minimum.find(row, "9 ms");
        assertNotNull(badge);
        assertEquals(View.VISIBLE, badge.getVisibility());
        row = adapter.getView(2, row, parent);
        assertEquals(View.GONE, badge.getVisibility());
        row = adapter.getView(3, row, parent);
        assertNotNull(Minimum.find(row, "Unavailable"));
        assertEquals(View.VISIBLE, badge.getVisibility());
    }
}
