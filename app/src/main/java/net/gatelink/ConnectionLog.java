package net.gatelink;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;

/** Shared by the activity and service, and intentionally scoped to the process. */
final class ConnectionLog {
    private ConnectionLog() {}
    enum Kind { VPN, IP, DNS, ERROR }
    static final class Entry {
        final long time=System.currentTimeMillis();
        final Kind kind;
        final String text;
        Entry(Kind kind,String text) { this.kind=kind; this.text=text; }
    }

    private static final ArrayList<Entry> history=new ArrayList<>();
    private static volatile boolean enabled, ips, domains;
    private static volatile AccessLog access;
    private static Runnable listener;
    static boolean enabled() { return enabled; }
    static boolean ips() { return ips; }
    static boolean domains() { return domains; }
    static synchronized int size() { return history.size(); }
    static synchronized Entry get(int index) { return history.get(index); }
    static synchronized void watch(Runnable cb) { listener=cb; }
    static synchronized void unwatch(Runnable cb) { if (listener==cb) listener=null; }
    private static void changed() { if (listener!=null) listener.run(); }

    // Changing consent or clearing invalidates any in-flight metadata parsers.
    static synchronized void newSession() {
        access=enabled && (ips || domains) ? new AccessLog(ips,domains) : null;
    }
    static synchronized void enable(boolean on) {
        if (enabled==on) return;
        enabled=on;
        newSession();
        changed();
    }
    static synchronized void options(boolean recordIps,boolean recordDomains) {
        ips=recordIps;
        domains=recordDomains;
        newSession();
        changed();
    }
    static synchronized void clear() {
        history.clear();
        history.trimToSize();
        newSession();
        changed();
    }
    static void info(String message) { add(Kind.VPN,message); }
    static void error(String message) { add(Kind.ERROR,message); }
    private static synchronized void add(Kind kind,String message) {
        if (!enabled) return;
        history.add(new Entry(kind,message));
        changed();
    }
    static synchronized void record(AccessLog source,Kind kind,String text) {
        if (source!=null && source==access) add(kind,text);
    }
    static void outgoing(byte[] packet,int length) {
        AccessLog a=access;
        if (a!=null) a.outgoing(packet,length);
    }
    static void dnsQuestion(byte[] message) {
        AccessLog a=access;
        if (a!=null && a.domains) a.question(message,0,message.length);
    }

    /** Only the explicit export action supplies a stream. No lock held during I/O. */
    static synchronized Entry[] snapshot() { return history.toArray(new Entry[0]); }
    static void write(OutputStream stream,Entry[] entries) throws IOException {
        DateTimeFormatter fmt=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX",Locale.ROOT)
                .withZone(ZoneId.systemDefault());
        BufferedWriter out=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8));
        out.write("GateLink "+BuildConfig.VERSION_NAME+" connection log\n");
        for (Entry item:entries) {
            out.write(fmt.format(Instant.ofEpochMilli(item.time)));
            out.write("  ");
            out.write(item.kind.name());
            out.write("  ");
            out.write(item.text);
            out.write('\n');
        }
        out.flush();
    }
}
