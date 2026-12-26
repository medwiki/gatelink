package net.gatelink;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.*;

final class LogPage {
    static final int SAVE=43;
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm:ss",Locale.ROOT);
    private final Screen s;
    private final ListView list;
    private final TextView state, toggle, clear, save, count, empty;
    private final Switch ips, domains;
    private int size;
    private boolean started;
    private Boolean previousEnabled;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable repaint=this::refresh;
    // Batch bursts into at most four list updates per second while the page is visible.
    private final Runnable changed=()->{
        if (!main.hasCallbacks(repaint)) main.postDelayed(repaint,250);
    };

    LogPage(Screen screen,LinearLayout page) {
        s=screen;
        int margin=s.widthDp<360?12:s.wide?24:18;
        LinearLayout controls=s.pad(s.col(),margin,8);
        LinearLayout options=s.card(controls);
        LinearLayout top=s.pad(s.row(),14,10);
        state=s.text("",16,s.ink,true);
        s.grow(top,state);
        s.gap(top,5);
        toggle=s.pad(s.text("",14,s.onPrimary,true),16,0);
        toggle.setGravity(Gravity.CENTER);
        toggle.setMinimumHeight(s.dp(48));
        s.tap(toggle,()->{
            ConnectionLog.enable(!ConnectionLog.enabled());
            if (ConnectionLog.enabled() && GateService.status.connected())
                ConnectionLog.info("VPN already connected · "+GateService.status.host);
            refresh();
        });
        top.addView(toggle);
        options.addView(top);
        s.line(options);
        ips=option(options,"Destination IPs",ConnectionLog.ips());
        domains=option(options,"DNS domains",ConnectionLog.domains());
        ips.setOnCheckedChangeListener((v,on)->ConnectionLog.options(on,domains.isChecked()));
        domains.setOnCheckedChangeListener((v,on)->ConnectionLog.options(ips.isChecked(),on));
        s.gap(controls,12);
        LinearLayout actions=s.row();
        clear=action("Clear log",R.drawable.ic_clear,s.errorColor,s.surface,this::confirmClear);
        save=action("Save log",R.drawable.ic_save,s.onContainer,s.container,this::chooseFile);
        s.grow(actions,clear);
        s.gap(actions,10);
        s.grow(actions,save);
        controls.addView(actions);
        TextView help=s.caption("Entries stay in memory until you clear them or the app process ends.");
        help.setPadding(s.dp(4),s.dp(12),s.dp(4),0);
        help.setLineSpacing(s.dp(2),1f);
        controls.addView(help);
        if (s.wide) {
            page.setOrientation(LinearLayout.HORIZONTAL);
            ScrollView side=new ScrollView(s);
            side.addView(controls);
            page.addView(side,s.size(Math.min(420,Math.max(304,s.widthDp*2/5)),MATCH_PARENT));
        } else if (s.compactHeight || s.getResources().getConfiguration().fontScale>1.3f) {
            ScrollView topScroll=new ScrollView(s);
            topScroll.addView(controls);
            page.addView(topScroll,new LinearLayout.LayoutParams(MATCH_PARENT,0,1.3f));
        } else page.addView(controls);
        LinearLayout body=s.col();
        body.setPadding(s.dp(s.wide?0:margin),0,s.dp(margin),s.dp(10));
        if (s.wide) page.addView(body,new LinearLayout.LayoutParams(0,MATCH_PARENT,1));
        else s.grow(page,body);
        count=s.pad(s.text("",14,s.primary,true),4,10);
        body.addView(count);
        FrameLayout panel=new FrameLayout(s);
        panel.setBackground(s.shape(s.surface,22,false));
        panel.setClipToOutline(true);
        panel.setSaveFromParentEnabled(false);
        list=new ListView(s);
        list.setAdapter(adapter);
        list.setSaveEnabled(false);
        list.setDivider(new ColorDrawable(s.lineColor));
        list.setDividerHeight(1);
        list.setSelector(new ColorDrawable(0));
        list.setTranscriptMode(AbsListView.TRANSCRIPT_MODE_NORMAL);
        panel.addView(list);
        empty=s.pad(s.text("",15,s.muted,false),20,18);
        empty.setGravity(Gravity.CENTER);
        panel.addView(empty);
        s.grow(body,panel);
        refresh();
    }

    private Switch option(LinearLayout parent,String label,boolean checked) {
        Switch value=s.pad(new Switch(s),15,5);
        value.setText(label);
        value.setTextColor(s.ink);
        value.setTextSize(15);
        value.setChecked(checked);
        value.setMinHeight(s.dp(50));
        value.setSwitchMinWidth(s.dp(48));
        value.setSaveEnabled(false);
        parent.addView(value,s.size(MATCH_PARENT,WRAP_CONTENT));
        return value;
    }
    private TextView action(String label,int icon,int color,int fill,Runnable click) {
        TextView v=s.pad(s.text(label,14,color,true),10,0);
        v.setGravity(Gravity.CENTER);
        v.setMinimumHeight(s.dp(48));
        v.setBackground(s.shape(fill,24,false));
        s.glyph(v,icon,color,19);
        s.tap(v,click);
        return v;
    }

    void start() {
        if (started) return;
        started=true;
        ConnectionLog.watch(changed);
        refresh();
        if (size>0) list.setSelection(size-1);
    }
    void stop() {
        started=false;
        ConnectionLog.unwatch(changed);
        main.removeCallbacks(repaint);
    }
    private void refresh() {
        boolean on=ConnectionLog.enabled();
        if (previousEnabled==null || on!=previousEnabled) {
            previousEnabled=on;
            state.setText(on?"Logging on":"Logging off");
            state.setTextColor(on?s.success:s.muted);
            toggle.setText(on?"Disable logging":"Enable logging");
            toggle.setTextColor(on?s.onContainer:s.onPrimary);
            toggle.setBackground(s.shape(on?s.container:s.primary,24,false));
            for (Switch field:new Switch[]{ips,domains}) {
                field.setEnabled(on);
                field.setAlpha(on?1f:.55f);
            }
            empty.setText(on?"Waiting for connection events":"Enable logging to see connection events");
        }
        int n=ConnectionLog.size();
        if (size!=n || count.length()==0) {
            boolean firstEntries=size==0 && n>0;
            size=n;
            count.setText(s.getResources().getQuantityString(R.plurals.event_count,n,n));
            for (TextView button:new TextView[]{save,clear}) {
                button.setEnabled(n>0);
                button.setAlpha(n>0?1f:.48f);
            }
            empty.setVisibility(n==0?View.VISIBLE:View.GONE);
            adapter.notifyDataSetChanged();
            if (firstEntries) list.setSelection(n-1);
        }
    }

    private final BaseAdapter adapter=new BaseAdapter() {
        @Override public int getCount() { return size; }
        @Override public boolean isEnabled(int i) { return false; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public ConnectionLog.Entry getItem(int i) { return ConnectionLog.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i,View old,ViewGroup parent) {
            Row row=old==null?new Row():(Row)old.getTag();
            row.bind(getItem(i));
            return row.line;
        }
    };

    private final class Row {
        final LinearLayout line=s.pad(s.row(),14,10);
        final TextView clock=s.text("",11,s.muted,false);
        final TextView type=s.text("",11,s.primary,true);
        final TextView detail=s.text("",14,s.ink,false);
        Row() {
            line.setTag(this);
            LinearLayout meta=s.col();
            meta.setGravity(Gravity.CENTER);
            clock.setTypeface(Typeface.MONOSPACE);
            clock.setSingleLine();
            clock.setGravity(Gravity.CENTER);
            type.setGravity(Gravity.CENTER);
            meta.addView(clock,s.size(MATCH_PARENT,WRAP_CONTENT));
            s.gap(meta,4);
            meta.addView(type,s.size(MATCH_PARENT,WRAP_CONTENT));
            int width=(int)Math.ceil(clock.getPaint().measureText("00:00:00"))+s.dp(3);
            line.addView(meta,new LinearLayout.LayoutParams(width,WRAP_CONTENT));
            s.gap(line,14);
            detail.setLineSpacing(s.dp(2),1);
            line.setMinimumHeight(s.dp(56));
            s.grow(line,detail);
        }
        void bind(ConnectionLog.Entry entry) {
            clock.setText(CLOCK.format(Instant.ofEpochMilli(entry.time).atZone(ZoneId.systemDefault())));
            type.setText(entry.kind.name());
            type.setTextColor(switch (entry.kind) {
                case ERROR -> s.errorColor;
                case IP -> s.tertiary;
                case DNS -> s.success;
                case VPN -> s.primary;
            });
            detail.setText(entry.text);
        }
    }

    private void confirmClear() {
        new AlertDialog.Builder(s).setTitle("Clear log?")
                .setMessage("Remove all entries from memory? Previously saved files will be kept.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Clear log",(dialog,button)->{
                    ConnectionLog.clear();
                    refresh();
                }).show();
    }
    private void chooseFile() {
        String stamp=LocalDateTime.now().format(DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss",Locale.ROOT));
        Intent request=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE,"GateLink-"+stamp+".log");
        try { s.startActivityForResult(request,SAVE); }
        catch (ActivityNotFoundException e) { s.toast("No document picker is available."); }
    }
    static void export(Context app,Uri destination) {
        ConnectionLog.Entry[] snapshot=ConnectionLog.snapshot();
        if (snapshot.length==0) {
            Toast.makeText(app,"No entries to save",Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(()->{
            boolean success;
            try (OutputStream out=app.getContentResolver().openOutputStream(destination,"wt")) {
                if (out==null) throw new IOException("Missing output stream");
                ConnectionLog.write(out,snapshot);
                success=true;
            } catch (IOException | RuntimeException e) { success=false; }
            String result=success?"Log saved":"Unable to save log";
            new Handler(Looper.getMainLooper()).post(()->Toast.makeText(app,result,Toast.LENGTH_SHORT).show());
        },"GateLink-export").start();
    }
}
