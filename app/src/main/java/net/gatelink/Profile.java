package net.gatelink;

import android.content.Context;
import android.content.SharedPreferences;
import net.gatelink.core.Directory.Relay;
import org.json.*;
import java.util.*;

final class Profile {
    final SharedPreferences data;
    static final String[] MODES = {"Automatic", "UDP", "DoT", "DoH"};
    static final String[] DEFAULTS = {"", "1.1.1.1", "one.one.one.one", "https://cloudflare-dns.com/dns-query"};

    Profile(Context context) { data = context.getSharedPreferences("gatelink", Context.MODE_PRIVATE); }
    int appearance() { return data.getInt("appearance",3); }
    void setAppearance(int value) { data.edit().putInt("appearance",value).apply(); }
    String mode() { return data.getString("mode", MODES[0]); }
    String endpoint(String mode) {
        int i = Arrays.asList(MODES).indexOf(mode);
        return data.getString(mode+".endpoint", DEFAULTS[Math.max(i,0)]);
    }
    String bootstrap(String mode) { return data.getString(mode+".ip","1.1.1.1"); }
    void setDns(String mode, String endpoint, String bootstrap) {
        data.edit().putString("mode",mode).putString(mode+".endpoint",endpoint)
                .putString(mode+".ip",bootstrap).apply();
    }
    static String id(Relay r) { return r.host + ":" + r.port; }
    static boolean same(Relay a, Relay b) { return a != null && b != null && a.port == b.port && a.host.equals(b.host) && a.ip.equals(b.ip); }
    boolean favorite(Relay r) { return data.getBoolean("fav."+id(r),false); }
    void toggle(Relay r) { data.edit().putBoolean("fav."+id(r),!favorite(r)).apply(); }
    private static JSONArray json(Relay r) throws JSONException {
        return new JSONArray().put(r.host).put(r.ip).put(r.country).put(r.port)
                .put(r.ping).put(r.sessions).put(r.mbps).put(r.inferred);
    }
    private static Relay relay(JSONArray a) throws JSONException {
        return new Relay(a.getString(0),a.getString(1),a.getString(2),a.getInt(3),a.getInt(4),a.getInt(5),
                a.getDouble(6),a.getBoolean(7));
    }
    Relay selected() {
        try { return relay(new JSONArray(data.getString("selected","[]"))); }
        catch (JSONException e) { return null; }
    }
    void select(Relay r) {
        try { data.edit().putString("selected",json(r).toString()).apply(); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    ArrayList<Relay> cached() {
        ArrayList<Relay> list = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(data.getString("list","[]"));
            for (int i=0;i<a.length();i++) list.add(relay(a.getJSONArray(i)));
        } catch (JSONException ignored) { list.clear(); }
        return list;
    }
    void cache(List<Relay> rows) {
        JSONArray a = new JSONArray();
        try { for (Relay r : rows) a.put(json(r)); }
        catch (JSONException invalid) { return; }
        data.edit().putString("list",a.toString()).putLong("fetched",System.currentTimeMillis()).apply();
    }
}
