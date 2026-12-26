package net.gatelink;

import android.Manifest;
import android.app.*;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.window.OnBackInvokedDispatcher;
import net.gatelink.core.*;
import net.gatelink.core.Directory.Relay;
import java.util.*;
import java.util.concurrent.*;

import static android.view.ViewGroup.LayoutParams.*;

public final class MainActivity extends Screen {
    private static final int VPN_REQUEST=41, NOTIFY_REQUEST=42;
    private static final String[] TABS = {"VPN","Servers","Log","Settings"};
    private static final int[] ICONS = {R.drawable.ic_gate,R.drawable.ic_globe,R.drawable.ic_log,R.drawable.ic_settings};
    private static final String[] SORT = {"VPN Gate ranking","Highest throughput","Lowest reported ping","Fewest sessions","Lowest device ping"};
    private static final String[] THEMES = {"System","Light","Dark","Auto"};
    private static final int[] THEME_ICONS = {R.drawable.ic_system,R.drawable.ic_sun,R.drawable.ic_moon,R.drawable.ic_auto};
    private static final String[] DNS_TITLES = {"Automatic","Standard DNS","DNS over TLS","DNS over HTTPS"};
    private static final String[] DNS_DESC = {"Use the relay’s DHCP settings","UDP  ·  Port 53","DoT  ·  Port 853","DoH  ·  HTTPS POST"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final int LOG=2, SETTINGS=3, DNS=4;
    private LogPage logPage;
    private boolean visible;
    private final Runnable sample = this::handleSample;
    private void handleSample() {
        if (tab==0) updateStatus();
        else if (tab==DNS && dnsReadOnly!=GateService.status.running) {
            rememberDns();
            show(DNS);
        }
    }
    private boolean dnsReadOnly;
    private SpeedPanel meters;
    private long lastSecond, lastRx, lastTx;
    private GateService.Status lastSession;
    private Speed lastRates;
    private Relay shownRelay;
    private LinearLayout page, bar, nav;
    private Relay selected;
    private List<Relay> source;
    private final ArrayList<Relay> filtered = new ArrayList<>();
    private int tab, sort;
    private String country="";
    private final Map<String,Integer> measurements=new HashMap<>();
    private final TreeMap<String,Integer> countries=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private RelayPing ping;
    private int batchId, completed, total;
    private TextView pingButton, countryLabel;
    private LinearLayout countryButton;
    private ListView servers;
    private ImageView favoriteButton;
    private final Runnable redrawPing = () -> { if (tab==1) paintResults(); };
    private boolean loading, favorites, waiting;
    private String issue = "", query = "";
    private TextView status, problem, duration, down, up, details, selectTitle, selectSummary, count;
    private View sessionDivider;
    private ImageView lock;
    private Switch toggle;
    private BaseAdapter adapter;
    private LinearLayout dnsFields;
    private RadioGroup modes;
    private EditText endpoint, bootstrap;
    private int dnsMode;
    private String[] drafts, addresses;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        selected = profile.selected();
        source = profile.cached();
        country = profile.data.getString("country","");
        rebuildCountries();
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = col();
        root.setBackgroundColor(background);
        View top = new View(this), bottom = new View(this);
        top.setBackgroundColor(background);
        bottom.setBackgroundColor(navColor);
        root.addView(top,size(MATCH_PARENT,0));
        bar = row();
        bar.setBackgroundColor(background);
        root.addView(bar,size(MATCH_PARENT,compactHeight?52:64));
        page = col();
        grow(root,page);
        line(root);
        nav = row();
        nav.setBackgroundColor(navColor);
        root.addView(nav,size(MATCH_PARENT,WRAP_CONTENT));
        root.addView(bottom,size(MATCH_PARENT,0));
        root.setOnApplyWindowInsetsListener((v,insets)->{
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            top.getLayoutParams().height = i.top;
            bottom.getLayoutParams().height = i.bottom;
            root.setPadding(i.left,0,i.right,0);
            int margin = Math.max(0,(dp(widthDp)-i.left-i.right-dp(wide?1120:680))/2);
            bar.setPadding(margin,0,margin,0);
            page.setPadding(margin,0,margin,0);
            nav.setPadding(margin,0,margin,0);
            nav.setVisibility(insets.isVisible(WindowInsets.Type.ime()) ? View.GONE : View.VISIBLE);
            root.requestLayout();
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        int appearance=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(dark?0:appearance,appearance);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                () -> { if (tab==0) moveTaskToBack(true); else show(tab==DNS?SETTINGS:0); });
        if (state!=null) {
            sort=state.getInt("sort");
            query=state.getString("query","");
            favorites=state.getBoolean("favorites");
            Bundle samples=state.getBundle("samples");
            if (samples!=null) for (String key:samples.keySet()) measurements.put(key,samples.getInt(key));
            if (state.getStringArray("drafts")!=null) {
                drafts=state.getStringArray("drafts");
                addresses=state.getStringArray("addresses");
                dnsMode=state.getInt("dnsMode",0);
            }
        }
        show(state==null?0:state.getInt("page"));
        if (source.isEmpty() || System.currentTimeMillis()-profile.data.getLong("fetched",0)>900000) refresh();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putInt("page",tab);
        out.putInt("sort",sort);
        out.putString("query",query);
        out.putBoolean("favorites",favorites);
        Bundle samples=new Bundle();
        for (Map.Entry<String,Integer> sample:measurements.entrySet()) samples.putInt(sample.getKey(),sample.getValue());
        out.putBundle("samples",samples);
        if (tab==DNS && drafts!=null) {
            rememberDns();
            out.putStringArray("drafts",drafts);
            out.putStringArray("addresses",addresses);
            out.putInt("dnsMode",dnsMode);
        }
        super.onSaveInstanceState(out);
    }
    @Override protected void onStart() {
        super.onStart();
        visible=true;
        if (logPage!=null) logPage.start();
        GateService.onSample=sample;
        sample.run();
    }
    @Override protected void onStop() {
        visible=false;
        if (logPage!=null) logPage.stop();
        if (GateService.onSample==sample) GateService.onSample=null;
        stopPing();
        super.onStop();
    }
    @Override protected void onDestroy() {
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void show(int pageId) {
        if (getCurrentFocus()!=null)
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getCurrentFocus().getWindowToken(),0);
        if (tab==1) {
            stopPing();
            adapter=null;
            servers=null;
            count=pingButton=countryLabel=null;
            countryButton=null;
            favoriteButton=null;
        } else if (tab==0) {
            meters=null;
            lock=null;
            toggle=null;
            sessionDivider=null;
            status=problem=duration=down=up=details=selectTitle=selectSummary=null;
        } else if (tab==DNS) {
            endpoint=bootstrap=null;
            modes=null;
            dnsFields=null;
            if (pageId!=DNS) { drafts=null; addresses=null; }
        }
        if (logPage!=null) {
            logPage.stop();
            logPage=null;
        }
        tab=pageId;
        setRecentsScreenshotEnabled(tab!=LOG);
        page.removeAllViews();
        page.setOrientation(LinearLayout.VERTICAL);
        bar.removeAllViews();
        nav.removeAllViews();
        if (tab==DNS) {
            gap(bar,6);
            bar.addView(action(R.drawable.ic_back,ink,"Back to settings",()->show(SETTINGS)));
        } else {
            gap(bar,wide?24:18);
            if (tab==0) {
                bar.addView(icon(R.drawable.ic_gate,primary,32));
                gap(bar,11);
            }
        }
        TextView title=text(tab==0?"GateLink":tab==1?"VPN servers":tab==LOG?"Connection log":tab==DNS?"DNS settings":"Settings",24,ink,true);
        singleLine(title);
        title.setAutoSizeTextTypeUniformWithConfiguration(16,expressive?26:22,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        grow(bar,title);
        if (tab==1) {
            ImageView add=action(R.drawable.ic_add,ink,"Enter relay manually",this::manual);
            ImageView refresh=action(R.drawable.ic_refresh,ink,"Refresh servers",this::refresh);
            add.setBackground(shape(surface,24,false));
            refresh.setBackground(shape(surface,24,false));
            bar.addView(add);
            gap(bar,8);
            bar.addView(refresh);
        }
        gap(bar,wide?24:16);
        for (int i=0;i<TABS.length;i++) {
            int target=i;
            boolean active=i==Math.min(tab,SETTINGS);
            boolean horizontal=wide||compactHeight;
            LinearLayout v=pad(horizontal?row():col(),0,compactHeight?5:9);
            v.setGravity(Gravity.CENTER);
            ImageView symbol=pad(icon(ICONS[i],active?onContainer:muted,24),0,5);
            if (active) symbol.setBackground(shape(container,18,false));
            v.addView(symbol,size(horizontal?54:66,34));
            gap(v,horizontal?8:4);
            TextView label=text(TABS[i],horizontal?14:12,active?ink:muted,active);
            label.setGravity(Gravity.CENTER);
            v.addView(label);
            v.setSelected(active);
            tap(v,()->{ if (tab!=target) show(target); });
            grow(nav,v);
        }
        if (tab==0) dashboard();
        else if (tab==1) directory();
        else if (tab==LOG) {
            logPage=new LogPage(this,page);
            if (visible) logPage.start();
        } else if (tab==SETTINGS) settings();
        else dns();
    }

    private void dashboard() {
        LinearLayout[] panes=sections(page);
        LinearLayout c=panes[0];
        LinearLayout state=card(c);
        state.setBackground(shape(surface,22,false));
        int inset=18;
        LinearLayout head=pad(row(),inset,20);
        lock=pad(icon(R.drawable.ic_unlock,primary,48),12,12);
        head.addView(lock);
        gap(head,12);
        LinearLayout desc=col();
        desc.addView(text("VPN",22,ink,true));
        gap(desc,4);
        status=text("",13,muted,false);
        status.setMaxLines(2);
        desc.addView(status);
        grow(head,desc);
        gap(head,6);
        toggle=new Switch(this);
        toggle.setContentDescription("VPN connection");
        toggle.setSwitchMinWidth(dp(50));
        toggle.setMinHeight(dp(48));
        int[][] states={{android.R.attr.state_checked},{}};
        GradientDrawable track=shape(primary,15,false);
        track.setSize(dp(50),dp(28));
        track.setPadding(dp(3),dp(3),dp(3),dp(3));
        GradientDrawable knob=shape(onPrimary,11,false);
        knob.setSize(dp(22),dp(22));
        toggle.setSplitTrack(false);
        toggle.setTrackDrawable(track);
        toggle.setThumbDrawable(new android.graphics.drawable.InsetDrawable(knob,0,dp(3),0,dp(3)));
        toggle.setShowText(false);
        toggle.setThumbTintList(new ColorStateList(states,new int[]{onPrimary,surface}));
        toggle.setTrackTintList(new ColorStateList(states,new int[]{primary,muted}));
        toggle.setOnClickListener(v -> {
            if (GateService.status.running) disconnect(); else connect();
        });
        head.addView(toggle);
        state.addView(head);
        line(state);
        LinearLayout pick=pad(row(),inset,16);
        LinearLayout text=col();
        text.addView(caption("Server"));
        gap(text,5);
        selectTitle=text("",17,ink,true);
        text.addView(selectTitle);
        gap(text,4);
        selectSummary=caption("");
        text.addView(selectSummary);
        grow(pick,text);
        gap(pick,5);
        pick.addView(icon(R.drawable.ic_arrow,primary,20));
        tap(pick,()->show(1));
        state.addView(pick);
        problem=pad(text("",14,errorColor,false),3,10);
        c.addView(problem);
        if (!wide) gap(c,16);
        heading(panes[1],"Transfer speed");
        meters=new SpeedPanel(this,panes[1]);
        gap(c,16);
        heading(c,"Session");
        LinearLayout session=card(c);
        LinearLayout metrics=pad(row(),4,17);
        duration=stat(metrics,R.drawable.ic_time,"Duration");
        down=stat(metrics,R.drawable.ic_down,"Received");
        up=stat(metrics,R.drawable.ic_up,"Sent");
        session.addView(metrics);
        sessionDivider=new View(this);
        sessionDivider.setBackgroundColor(lineColor);
        session.addView(sessionDivider,new LinearLayout.LayoutParams(MATCH_PARENT,1));
        details=pad(text("",13,muted,false),15,13);
        details.setLineSpacing(dp(3),1f);
        session.addView(details);
        lastSession=null;
        lastRates=null;
        shownRelay=null;
        lastSecond=lastRx=lastTx=-1;
        updateStatus();
    }

    private void settings() {
        LinearLayout[] panes=sections(page);
        LinearLayout c=panes[0];
        heading(c,"Appearance");
        LinearLayout appearance=pad(card(c),12,14);
        LinearLayout group=row();
        int current=profile.appearance();
        // Keep the saved identifiers of the original three modes.
        for (int choice:new int[]{3,0,1,2}) {
            boolean active=choice==current;
            int color=active?onPrimary:muted;
            LinearLayout option=pad(col(),1,12);
            option.setGravity(Gravity.CENTER);
            option.setSelected(active);
            option.setBackground(shape(active?primary:soft,active?26:14,false));
            option.addView(icon(THEME_ICONS[choice],color,23));
            gap(option,7);
            TextView caption=text(THEMES[choice],13,color,active);
            caption.setGravity(Gravity.CENTER);
            caption.setMaxLines(1);
            caption.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            option.addView(caption,size(MATCH_PARENT,20));
            option.setContentDescription(THEMES[choice]+" theme");
            tap(option,()->{
                if (choice!=profile.appearance()) {
                    profile.setAppearance(choice);
                    recreate();
                }
            });
            if (group.getChildCount()>0) gap(group,5);
            grow(group,option);
        }
        appearance.addView(group);
        gap(appearance,16);
        String summary=current==1?"Always use light colors.":current==2?"Always use dark colors.":
                "Follows your device’s light or dark theme.";
        appearance.addView(pad(pair(expressive?"Material 3 Expressive":"Material You",summary),6,3));
        if (!wide) gap(c,18);
        c=panes[1];
        heading(c,"Network");
        LinearLayout network=card(c);
        String mode=profile.mode();
        item(network,R.drawable.ic_dns,"DNS settings",mode.equals("Automatic")?"Automatic · Relay DNS":
                mode+" · "+profile.endpoint(mode),()->show(DNS));
        gap(c,18);
        heading(c,"About");
        item(card(c),R.drawable.ic_info,"About GateLink","Version "+BuildConfig.VERSION_NAME+" · Open-source licenses",this::about);
    }

    private TextView stat(LinearLayout box,int icon,String label) {
        LinearLayout v=col();
        v.setGravity(Gravity.CENTER);
        v.addView(icon(icon,primary,19));
        gap(v,7);
        TextView value=text("—",15,ink,true);
        value.setGravity(Gravity.CENTER);
        v.addView(value);
        gap(v,4);
        TextView caption=text(label,12,muted,false);
        caption.setGravity(Gravity.CENTER);
        v.addView(caption);
        grow(box,v);
        return value;
    }
    private static final String[] UNITS={"B","KB","MB","GB","TB"};
    private static String bytes(long n) {
        if (n<1024) return n+" B";
        int i=0;
        double value=n;
        while (value>=1024 && i<UNITS.length-1) { i++; value/=1024; }
        long tenths=Math.round(value*10);
        return (value<100?tenths/10+"."+tenths%10:Long.toString(Math.round(value)))+" "+UNITS[i];
    }

    private static void change(TextView t,String value) {
        if (!value.contentEquals(t.getText())) t.setText(value);
    }

    private void updateStatus() {
        GateService.Status s=GateService.status;
        boolean online=s.connected();
        if (selected==null || shownRelay!=selected) {
            shownRelay=selected;
            change(selectTitle,selected==null?(loading?"Loading servers…":"Select a server"):selected.country);
            change(selectSummary,selected==null?"Browse VPN Gate relays":getString(R.string.endpoint_details,
                    selected.host,selected.port,selected.inferred?getString(R.string.inferred):""));
        }
        change(status,s.running?s.stage:waiting?"Starting…":"Disconnected");
        if (lastSession!=s || online!=(details.getVisibility()==View.VISIBLE)) {
            lastSession=s;
            status.setTextColor(online?success:muted);
            lock.setImageResource(online?R.drawable.ic_lock:R.drawable.ic_unlock);
            lock.setColorFilter(online?success:primary);
            lock.setBackground(shape(online?successFill:container,24,false));
            int visible=online?View.VISIBLE:View.GONE;
            details.setVisibility(visible);
            sessionDivider.setVisibility(visible);
            if (online) details.setText(getString(R.string.network_details,s.address,s.gateway,s.resolver));
        }
        if (toggle.isChecked()!=(s.running || waiting)) toggle.setChecked(s.running || waiting);
        toggle.setEnabled(!waiting && !"Disconnecting".equals(s.stage));
        String error=s.error.isEmpty()?(selected==null?issue:""):s.error;
        change(problem,error);
        problem.setVisibility(error.isEmpty()?View.GONE:View.VISIBLE);
        long seconds=online?Math.max(0,SystemClock.elapsedRealtime()-s.since)/1000:0;
        if (lastSecond!=seconds) {
            lastSecond=seconds;
            duration.setText(getString(R.string.elapsed,seconds/3600,seconds/60%60,seconds%60));
        }
        long rx=s.received.get(), tx=s.sent.get();
        if (lastRx!=rx) { lastRx=rx; change(down,bytes(rx)); }
        if (lastTx!=tx) { lastTx=tx; change(up,bytes(tx)); }
        Speed rates=online?s.rates:Speed.ZERO;
        if (rates!=lastRates) { lastRates=rates; meters.set(rates); }
    }

    private boolean editable() {
        if (!waiting && !GateService.status.running) return true;
        toast("Disconnect before changing connection settings.");
        return false;
    }
    private void connect() {
        toggle.setChecked(false);
        if (selected==null) { show(1); return; }
        if (!profile.data.getBoolean("notice",false)) {
            new AlertDialog.Builder(this).setTitle("Use a public VPN relay?")
                    .setMessage("GateLink sends device IPv4 traffic through the selected VPN Gate volunteer. The operator can see destinations and unencrypted data. VPN Gate keeps connection logs. IPv6 is blocked while connected. If the VPN stops, normal networking resumes.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Continue",(d,w)->{
                        profile.data.edit().putBoolean("notice",true).apply();
                        requestVpn();
                    }).show();
        } else requestVpn();
    }
    private void requestVpn() {
        ConnectionLog.info("Connection requested");
        Intent ask=VpnService.prepare(this);
        if (ask!=null) {
            ConnectionLog.info("Waiting for Android VPN permission");
            startActivityForResult(ask,VPN_REQUEST);
        } else notificationPermission();
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request==LogPage.SAVE) {
            if (result==RESULT_OK && data!=null && data.getData()!=null)
                LogPage.export(getApplicationContext(),data.getData());
            return;
        }
        if (request==VPN_REQUEST) {
            if (result==RESULT_OK) notificationPermission(); else {
                ConnectionLog.error("VPN permission declined");
                toast("VPN permission was declined.");
            }
        }
    }
    private void notificationPermission() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
                !profile.data.getBoolean("asked",false)) {
            profile.data.edit().putBoolean("asked",true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFY_REQUEST);
        } else startVpn();
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code==NOTIFY_REQUEST) startVpn();
    }
    private void startVpn() {
        if (selected==null || GateService.status.running) return;
        try {
            startForegroundService(new Intent(this,GateService.class).setAction(GateService.CONNECT));
            waiting=true;
            main.postDelayed(()->{waiting=false; if (tab==0) updateStatus();},700);
        } catch (RuntimeException e) {
            ConnectionLog.error("Android could not start the VPN service");
            toast("Unable to start the Android VPN service.");
        }
        if (tab==0) updateStatus();
    }
    private void disconnect() {
        startService(new Intent(this,GateService.class).setAction(GateService.STOP));
    }

    private void refresh() {
        if (loading) return;
        stopPing();
        loading=true;
        issue="";
        if (tab==1) filter(); else if (tab==0) updateStatus();
        io.execute(()->{
            try {
                List<Relay> rows=Directory.fetch();
                main.post(()->{
                    if (isDestroyed()) return;
                    profile.cache(rows);
                    source=rows;
                    measurements.clear();
                    rebuildCountries();
                    if (!GateService.status.running && !waiting) {
                        if (selected==null) {
                            selected=rows.get(0);
                            profile.select(selected);
                        } else {
                            for (Relay r : rows) if (Profile.same(r,selected)) {
                                selected=r; profile.select(r); break;
                            }
                        }
                    }
                    loading=false;
                    if (tab==1) filter(); else if (tab==0) updateStatus();
                });
            } catch (Exception e) {
                main.post(()->{
                    if (isDestroyed()) return;
                    loading=false;
                    issue=source.isEmpty() ? "Can’t load VPN Gate. Refresh or use + to enter a relay." :
                            "Refresh failed. Showing the saved list.";
                    if (tab==1) filter(); else if (tab==0) updateStatus();
                });
            }
        });
    }

    private void directory() {
        LinearLayout controls=pad(col(),16,9);
        LinearLayout search=row();
        EditText find=field("Country, hostname or IP",query,false);
        glyph(find,R.drawable.ic_search,muted,21);
        find.setBackground(shape(surface,28,false));
        find.setSelection(query.length());
        find.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        grow(search,find);
        gap(search,6);
        favoriteButton=action(R.drawable.ic_star,muted,"Show favorites",()->{
            stopPing();
            favorites=!favorites;
            filter();
            servers.setSelection(0);
        });
        search.addView(favoriteButton);
        controls.addView(search);
        gap(controls,8);
        LinearLayout filters=row();
        countryButton=pad(row(),14,0);
        countryButton.setMinimumHeight(dp(46));
        countryLabel=text("",14,ink,true);
        singleLine(countryLabel);
        glyph(countryLabel,R.drawable.ic_globe,primary,19);
        grow(countryButton,countryLabel);
        gap(countryButton,6);
        countryButton.addView(icon(R.drawable.ic_expand,muted,18));
        tap(countryButton,this::chooseCountry);
        grow(filters,countryButton);
        gap(filters,10);
        TextView sortButton=pad(text("Sort",14,ink,true),16,0);
        sortButton.setGravity(Gravity.CENTER);
        sortButton.setBackground(shape(surface,24,false));
        glyph(sortButton,R.drawable.ic_sort,primary,20);
        tap(sortButton,()->new AlertDialog.Builder(this)
                .setTitle("Sort servers").setSingleChoiceItems(SORT,sort,(d,i)->{
                    d.dismiss();
                    sort=i;
                    filter();
                    servers.setSelection(0);
                }).show());
        filters.addView(sortButton,size(WRAP_CONTENT,46));
        controls.addView(filters);
        gap(controls,wide?18:8);
        LinearLayout results=row();
        count=pad(caption(""),4,0);
        grow(results,count);
        gap(results,8);
        pingButton=pad(text("",14,onPrimary,true),12,0);
        pingButton.setGravity(Gravity.CENTER);
        pingButton.setAutoSizeTextTypeUniformWithConfiguration(11,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        pingButton.setMaxLines(1);
        tap(pingButton,this::togglePing);
        results.addView(pingButton,size(96,48));
        controls.addView(results);
        if (wide) {
            page.setOrientation(LinearLayout.HORIZONTAL);
            ScrollView sidebar=new ScrollView(this);
            sidebar.addView(controls);
            page.addView(sidebar,size(Math.min(408,Math.max(288,widthDp*2/5)),MATCH_PARENT));
        } else page.addView(controls);

        servers=new ListView(this);
        servers.setBackgroundColor(background);
        servers.setDivider(new android.graphics.drawable.ColorDrawable(background));
        servers.setDividerHeight(dp(7));
        servers.setPadding(dp(14),dp(4),dp(14),dp(12));
        servers.setClipToPadding(false);
        servers.setItemsCanFocus(false);
        adapter=new BaseAdapter() {
            public int getCount(){ return filtered.size(); }
            public Relay getItem(int i){ return filtered.get(i); }
            public long getItemId(int i){ return i; }
            public View getView(int i,View old,ViewGroup parent) {
                RelayRow holder=old==null ? new RelayRow() : (RelayRow)old.getTag();
                holder.bind(getItem(i));
                return holder.outer;
            }
        };
        servers.setAdapter(adapter);
        servers.setOnItemClickListener((p,v,i,id)->choose(filtered.get(i)));
        if (wide) page.addView(servers,new LinearLayout.LayoutParams(0,MATCH_PARENT,1f));
        else grow(page,servers);
        find.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int n,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int n){}
            public void afterTextChanged(Editable s){
                stopPing();
                query=s.toString();
                filter();
                servers.setSelection(0);
            }
        });
        filter();
    }

    // Relays are immutable. Cache search keys and format a row only when first visible.
    private static final class RelayText {
        final String key, search;
        String address, metrics;
        RelayText(Relay r) {
            key=endpointId(r);
            search=(r.country+" "+r.host+" "+r.ip).toLowerCase(Locale.ROOT);
        }
    }
    private final Map<Relay,RelayText> rowLabels=new IdentityHashMap<>();
    private RelayText labelsFor(Relay r) {
        return rowLabels.computeIfAbsent(r,RelayText::new);
    }

    private final class RelayRow {
        final LinearLayout outer=row(), body=col();
        final TextView name=text("",17,ink,true), host=text("",14,ink,false), address=caption("");
        final TextView metrics=text("",12,muted,false), measured=pad(text("",12,primary,true),8,4);
        final ImageView check=icon(R.drawable.ic_check,primary,20);
        final ImageView star=action(R.drawable.ic_star,muted,"Favorite",this::favorite);
        final GradientDrawable cardFill=shape(surface,22,false), badgeFill=shape(successFill,16,false);
        Relay relay;
        Integer lastPing;
        RelayRow() {
            outer.setTag(this);
            outer.setBackground(cardFill);
            outer.setPadding(dp(15),dp(13),dp(5),dp(13));
            LinearLayout first=row();
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            grow(first,name);
            first.addView(check);
            gap(first,5);
            measured.setBackground(badgeFill);
            measured.setVisibility(View.GONE);
            glyph(measured,R.drawable.ic_ping,success,15);
            first.addView(measured);
            body.addView(first);
            gap(body,4);
            body.addView(host);
            gap(body,3);
            body.addView(address);
            gap(body,7);
            body.addView(metrics);
            grow(outer,body);
            star.setFocusable(false);
            outer.addView(star);
            tap(body,()->choose(relay));
        }
        void favorite() {
            if (favorites) stopPing();
            profile.toggle(relay);
            if (favorites) filter();
            else adapter.notifyDataSetChanged();
        }
        void bind(Relay r) {
            relay=r;
            boolean active=Profile.same(selected,r);
            boolean saved=favorites || profile.favorite(r);
            cardFill.setColor(active?container:surface);
            outer.setActivated(active);
            name.setText(r.country);
            name.setTextColor(active?onContainer:ink);
            check.setVisibility(active?View.VISIBLE:View.GONE);
            host.setText(r.host);
            host.setTextColor(active?onContainer:ink);
            RelayText text=labelsFor(r);
            if (text.address==null) {
                text.address=getString(R.string.endpoint_details,r.ip,r.port,r.inferred?getString(R.string.inferred):"");
                text.metrics=(r.mbps>0?String.format(Locale.US,"%.1f Mbps",r.mbps):"— Mbps")+
                        "  ·  "+(r.sessions>=0?r.sessions:"—")+" sessions"+
                        (r.ping>=0?"  ·  Reported "+r.ping+" ms":"");
            }
            address.setText(text.address);
            metrics.setText(text.metrics);
            updatePing();
            star.setImageResource(saved?R.drawable.ic_saved:R.drawable.ic_star);
            star.setColorFilter(saved?primary:muted);
            String description=(saved?"Unfavorite ":"Favorite ")+r.host;
            star.setContentDescription(description);
            star.setTooltipText(description);
        }
        void updatePing() {
            Integer ms=measurements.get(labelsFor(relay).key);
            if (Objects.equals(ms,lastPing)) return;
            lastPing=ms;
            measured.setVisibility(ms==null?View.GONE:View.VISIBLE);
            if (ms==null) return;
            String value=ms<0?"Unavailable":ms+" ms";
            measured.setText(value);
            measured.setContentDescription("Device TCP ping, "+value);
            int color=ms<0?errorColor:success;
            measured.setTextColor(color);
            measured.setCompoundDrawableTintList(ColorStateList.valueOf(color));
            badgeFill.setColor(ms<0?mix(surface,errorColor,.08f):successFill);
        }
    }

    private void choose(Relay relay) {
        if (!editable()) return;
        selected=relay;
        profile.select(relay);
        GateService.status.error="";
        show(0);
    }

    private void rebuildCountries() {
        rowLabels.clear();
        countries.clear();
        for (Relay r:source) if (!r.country.isBlank()) countries.merge(r.country,1,Integer::sum);
        if (!source.isEmpty() && !country.isEmpty() && !countries.containsKey(country)) setCountry("");
    }
    private void setCountry(String value) {
        country=value;
        profile.data.edit().putString("country",value).apply();
    }
    private void chooseCountry() {
        List<String> keys=new ArrayList<>(countries.keySet());
        String[] labels=new String[keys.size()+1];
        labels[0]="All countries ("+source.size()+")";
        int checked=0;
        for (int i=0;i<keys.size();i++) {
            String name=keys.get(i);
            labels[i+1]=name+" ("+countries.get(name)+")";
            if (country.equalsIgnoreCase(name)) checked=i+1;
        }
        new AlertDialog.Builder(this).setTitle("Country")
                .setSingleChoiceItems(labels,checked,(dialog,index)->{
                    dialog.dismiss();
                    stopPing();
                    // A refresh can finish while this dialog is open.
                    String choice=index==0?"":keys.get(index-1);
                    setCountry(countries.containsKey(choice)?choice:"");
                    filter();
                    servers.setSelection(0);
                }).setNegativeButton("Cancel",null).show();
    }

    private static String endpointId(Relay r) { return Profile.id(r)+"@"+r.ip; }
    private int pingOrder(Relay r) {
        Integer ms=measurements.get(labelsFor(r).key);
        return ms==null?Integer.MAX_VALUE-1:ms<0?Integer.MAX_VALUE:ms;
    }
    private void filter() {
        filtered.clear();
        String q=query.toLowerCase(Locale.ROOT).trim();
        for (Relay r:source) {
            if (!country.isEmpty() && !country.equalsIgnoreCase(r.country)) continue;
            if (!q.isEmpty() && !labelsFor(r).search.contains(q)) continue;
            if (favorites && !profile.favorite(r)) continue;
            filtered.add(r);
        }
        if (sort==1) filtered.sort(Comparator.comparingDouble((Relay r)->r.mbps).reversed());
        if (sort==2) filtered.sort(Comparator.comparingInt(r->r.ping<0?Integer.MAX_VALUE:r.ping));
        if (sort==3) filtered.sort(Comparator.comparingInt(r->r.sessions<0?Integer.MAX_VALUE:r.sessions));
        if (sort==4) filtered.sort(Comparator.comparingInt(this::pingOrder));
        if (!country.equals(countryButton.getTag())) {
            countryButton.setTag(country);
            countryLabel.setText(country.isEmpty()?"All countries":country);
            countryLabel.setTextColor(country.isEmpty()?ink:onContainer);
            countryButton.setBackground(shape(country.isEmpty()?surface:container,24,false));
            countryButton.setContentDescription("Filter by country, "+countryLabel.getText());
        }
        if (!Boolean.valueOf(favorites).equals(favoriteButton.getTag())) {
            favoriteButton.setTag(favorites);
            favoriteButton.setSelected(favorites);
            favoriteButton.setImageResource(favorites?R.drawable.ic_saved:R.drawable.ic_star);
            favoriteButton.setColorFilter(favorites?onContainer:muted);
            favoriteButton.setBackground(shape(favorites?container:surface,24,false));
            favoriteButton.setContentDescription(favorites?"Show all servers":"Show favorites");
            favoriteButton.setTooltipText(favoriteButton.getContentDescription());
        }
        adapter.notifyDataSetChanged();
        paintResults();
    }

    private void paintResults() {
        boolean busy=ping!=null;
        boolean enabled=busy || (!loading && !filtered.isEmpty());
        if (!Boolean.valueOf(busy).equals(pingButton.getTag())) {
            pingButton.setTag(busy);
            pingButton.setText(busy?"Stop":"Ping");
            pingButton.setContentDescription(busy?"Stop ping":"Ping filtered servers");
            pingButton.setTooltipText(busy?"Stop ping":"Test TCP latency from this device");
            pingButton.setTextColor(busy?errorColor:onPrimary);
            pingButton.setBackground(shape(busy?mix(surface,errorColor,.12f):primary,busy?14:24,false));
            glyph(pingButton,busy?R.drawable.ic_stop:R.drawable.ic_ping,busy?errorColor:onPrimary,18);
        }
        pingButton.setEnabled(enabled);
        pingButton.setAlpha(enabled?1f:.45f);
        String title;
        if (loading) title="Refreshing VPN Gate…";
        else if (busy) title="Testing servers   "+completed+" / "+total;
        else if (!issue.isEmpty()) title=issue;
        else if (filtered.isEmpty()) title=favorites?"No favorites match these filters.":"No matching servers";
        else {
            title=filtered.size()+(favorites?" saved":"")+(filtered.size()==1?" server":" servers")+"  ·  "+SORT[sort];
            if (sort==4 && filtered.stream().noneMatch(r->measurements.containsKey(labelsFor(r).key)))
                title+="\nTap Ping to measure from this device.";
            if (filtered.get(0).inferred) title+="\nBackup list · TCP ports are inferred.";
        }
        count.setText(title);
        count.setTextColor(issue.isEmpty()||busy?muted:errorColor);
        // A progress tick changes badges only. filter() handles list membership and order.
        if (busy) for (int i=0;i<servers.getChildCount();i++) {
            if (servers.getChildAt(i).getTag() instanceof RelayRow row) row.updatePing();
        }
    }

    private void togglePing() {
        if (ping!=null) { stopPing(); return; }
        if (loading || filtered.isEmpty()) return;
        List<Relay> batch=new ArrayList<>(filtered);
        for (Relay r:batch) measurements.remove(labelsFor(r).key);
        completed=0;
        total=batch.size();
        int id=++batchId;
        ping=new RelayPing(batch,(r,ms)->main.post(()->acceptPing(id,r,ms)));
        paintResults();
        ping.start();
    }
    private void acceptPing(int id,Relay relay,int ms) {
        if (id!=batchId || ping==null || isDestroyed()) return;
        measurements.put(labelsFor(relay).key,ms);
        if (++completed>=total) {
            finishPing();
        } else if (!main.hasCallbacks(redrawPing)) {
            main.postDelayed(redrawPing,120);
        }
    }
    private void finishPing() {
        ++batchId;
        ping.close();
        ping=null;
        main.removeCallbacks(redrawPing);
        if (tab==1) {
            filter();
            if (sort==4) servers.setSelection(0);
        }
    }
    private void stopPing() {
        if (ping!=null) finishPing();
    }

    private void manual() {
        if (!editable()) return;
        LinearLayout box=pad(col(),21,12);
        box.addView(caption("Copy the DDNS name, IPv4 address and SSL-VPN TCP port from the VPN Gate directory."));
        gap(box,14);
        EditText host=field("DDNS hostname","",false),ip=field("Public IPv4 address","",false),
                port=field("TCP port","443",true);
        box.addView(host);gap(box,10);box.addView(ip);gap(box,10);box.addView(port);
        ScrollView pane=new ScrollView(this);
        pane.addView(box);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Enter VPN Gate relay").setView(pane)
                .setPositiveButton("Select",null).setNegativeButton("Cancel",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String name=host.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (!name.matches("[a-z0-9][a-z0-9-]{0,62}\\.opengw\\.net")) {
                host.setError("Use a full .opengw.net name"); return;
            }
            String address=ip.getText().toString().trim();
            if (!Directory.publicIp(address)) { ip.setError("Enter a public IPv4 address");return; }
            int p;
            try { p=Integer.parseInt(port.getText().toString()); } catch (NumberFormatException e) { p=0; }
            if (p<=0 || p>65535) { port.setError("Use a port from 1 to 65535");return; }
            dialog.dismiss();
            choose(new Relay(name,address,"Manual relay",p,-1,-1,0,false));
        });
    }

    private void dns() {
        dnsReadOnly=GateService.status.running;
        LinearLayout[] panes=sections(page);
        LinearLayout options=card(panes[0]);
        LinearLayout content=panes[1];
        if (drafts==null) {
            drafts=new String[4]; addresses=new String[4];
            for (int i=0;i<4;i++) {
                drafts[i]=profile.endpoint(Profile.MODES[i]);
                addresses[i]=profile.bootstrap(Profile.MODES[i]);
            }
            dnsMode=Math.max(0,Arrays.asList(Profile.MODES).indexOf(profile.mode()));
        }
        modes=new RadioGroup(this);
        for (int i=0;i<4;i++) {
            RadioButton rb=new RadioButton(this);
            rb.setId(View.generateViewId());
            rb.setText(String.format(Locale.ROOT, "%s%n%s", DNS_TITLES[i], DNS_DESC[i]));
            rb.setLineSpacing(dp(3),1);
            rb.setTextSize(15);
            rb.setButtonTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked},{}},
                    new int[]{primary,muted}));
            rb.setTextColor(ink);
            rb.setMinHeight(dp(67));
            rb.setPadding(dp(10),dp(10),dp(8),dp(10));
            rb.setEnabled(!GateService.status.running);
            modes.addView(rb,new RadioGroup.LayoutParams(MATCH_PARENT,WRAP_CONTENT));
        }
        options.addView(pad(modes,12,3));
        dnsFields=col();
        content.addView(dnsFields);
        modes.check(modes.getChildAt(dnsMode).getId());
        modes.setOnCheckedChangeListener((group,id)->{
            if (id==View.NO_ID) return;
            rememberDns();
            dnsMode=group.indexOfChild(group.findViewById(id));
            drawDns();
        });
        drawDns();
        gap(content,20);
        if (GateService.status.running) {
            content.addView(text("Disconnect to edit DNS settings.",15,primary,true));
        } else {
            content.addView(button("Save DNS settings",()->{
                if (!editable()) return;
                rememberDns();
                String mode=Profile.MODES[dnsMode];
                if (dnsMode!=0) {
                    try { DnsProxy.validate(mode,drafts[dnsMode],addresses[dnsMode]); }
                    catch (IllegalArgumentException bad) { toast(bad.getMessage());return; }
                }
                profile.setDns(mode,drafts[dnsMode],addresses[dnsMode]);
                show(SETTINGS);
                toast("DNS settings saved");
            }),size(MATCH_PARENT,WRAP_CONTENT));
        }
        gap(content,16);
        TextView hint=caption("Custom DNS queries travel through the VPN. Android’s strict Private DNS setting and apps with their own resolver can override this choice.");
        hint.setLineSpacing(dp(3),1);
        content.addView(hint);
    }

    private void rememberDns() {
        if (endpoint!=null) drafts[dnsMode]=endpoint.getText().toString().trim();
        if (bootstrap!=null) addresses[dnsMode]=bootstrap.getText().toString().trim();
    }
    private void drawDns() {
        dnsFields.removeAllViews();
        endpoint=null;bootstrap=null;
        if (dnsMode==0) return;
        String label=dnsMode==1?"Resolver IPv4 address":dnsMode==2?"TLS hostname":"HTTPS endpoint";
        label(dnsFields,label.toUpperCase(Locale.ROOT));
        endpoint=field(label,drafts[dnsMode],false);
        dnsFields.addView(endpoint);
        endpoint.setEnabled(!GateService.status.running);
        if (dnsMode>1) {
            label(dnsFields,"BOOTSTRAP IPv4 ADDRESS");
            bootstrap=field("Resolver IPv4 address",addresses[dnsMode],false);
            bootstrap.setEnabled(!GateService.status.running);
            dnsFields.addView(bootstrap);
            gap(dnsFields,9);
            dnsFields.addView(caption("Enter an IP belonging to the same resolver. GateLink verifies the hostname over TLS and never retries in plaintext."));
        }
    }
    private void about() {
        LinearLayout box=col();
        box.setPadding(dp(8),dp(4),dp(8),dp(2));
        LinearLayout product=pad(row(),15,16);
        ImageView mark=pad(icon(R.drawable.ic_gate,onContainer,52),10,10);
        mark.setBackground(shape(container,18,false));
        product.addView(mark);
        gap(product,14);
        grow(product,pair("GateLink","Version "+BuildConfig.VERSION_NAME+"  ·  Build "+BuildConfig.VERSION_CODE));
        box.addView(product);
        TextView heading=pad(text("Open-source licenses",15,primary,true),15,8);
        box.addView(heading);
        item(box,R.drawable.ic_book,"SoftEther VPN","Apache License 2.0",()->license("SoftEther VPN","softether.txt"));
        line(box);
        item(box,R.drawable.ic_book,"jsoup "+getString(R.string.jsoup_version),"MIT License",()->license("jsoup","jsoup.txt"));
        ScrollView pane=new ScrollView(this);
        pane.addView(box);
        new AlertDialog.Builder(this).setView(pane).setPositiveButton("Close",null).show();
    }

    private void license(String title,String asset) {
        try (java.io.InputStream stream=getAssets().open(asset);
             java.io.BufferedReader in=new java.io.BufferedReader(
                     new java.io.InputStreamReader(stream,java.nio.charset.StandardCharsets.UTF_8))) {
            StringBuilder body=new StringBuilder();
            for (String line;(line=in.readLine())!=null;) body.append(line).append('\n');
            ScrollView scroll=new ScrollView(this);
            TextView terms=pad(text(body.toString(),14,ink,false),22,14);
            terms.setTextIsSelectable(true);
            terms.setLineSpacing(dp(2),1f);
            scroll.addView(terms);
            new AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton("Close",null).show();
        } catch (java.io.IOException e) { toast("Unable to open the license text."); }
    }
}
