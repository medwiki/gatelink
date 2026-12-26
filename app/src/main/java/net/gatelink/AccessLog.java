package net.gatelink;

import java.util.Locale;

/** Optional destination metadata. The TUN reader owns the buffer. Never retain it. */
final class AccessLog {
    private final boolean ips;
    final boolean domains;
    private final long[] endpoints,seen;
    AccessLog(boolean ips,boolean domains) {
        this.ips=ips;
        this.domains=domains;
        endpoints=ips?new long[256]:null;
        seen=ips?new long[256]:null;
    }
    private static int u16(byte[] b,int p) { return ((b[p]&255)<<8) | (b[p+1]&255); }

    void outgoing(byte[] b,int available) {
        if (available<20 || available>b.length || (b[0]&0xf0)!=0x40) return;
        int h=(b[0]&15)*4, end=u16(b,2);
        if (h<20 || h>end || end>available || (u16(b,6)&0x3fff)!=0) return;
        int proto=b[9]&255;
        if (proto==6) {
            if (h+20>end) return;
            int body=h+((b[h+12]&0xf0)>>>2);
            if (body<h+20 || body>end) return;
            int port=u16(b,h+2);
            if (ips && (b[h+13]&0x12)==2) destination(b,"TCP",port);
            if (domains && port==53) {
                // Direct TCP DNS messages must be whole. GateLink's resolver separately
                // reports its reassembled queries through the onQuestion callback.
                while (body+2<=end) {
                    int length=u16(b,body);
                    body+=2;
                    if (length<12 || body+length>end) return;
                    question(b,body,body+length);
                    body+=length;
                }
            }
        } else if (proto==17) {
            if (h+8>end || u16(b,h+4)!=end-h) return;
            int port=u16(b,h+2);
            if (ips && fresh(b,proto,port)) destination(b,"UDP",port);
            if (domains && port==53) question(b,h+8,end);
        } else if (ips && proto==1 && h+8<=end && b[h]==8 && fresh(b,proto,0)) {
            destination(b,"ICMP",0);
        }
    }

    // Suppress repeated datagrams to a single destination during a burst.
    private boolean fresh(byte[] b,int proto,int port) {
        long k=((long)proto<<48)|((long)u16(b,16)<<32)|((long)u16(b,18)<<16)|port;
        int slot=(int)((k*0x9E3779B97F4A7C15L)>>>56);
        long now=System.nanoTime();
        boolean fresh=endpoints[slot]!=k || now-seen[slot]>=30_000_000_000L;
        endpoints[slot]=k;
        seen[slot]=now;
        return fresh;
    }
    private void destination(byte[] b,String protocol,int port) {
        String target=(b[16]&255)+"."+(b[17]&255)+"."+(b[18]&255)+"."+(b[19]&255);
        ConnectionLog.record(this,ConnectionLog.Kind.IP,protocol+"  "+target+(port==0?"":":"+port));
    }

    /** Parse only the first uncompressed IN question of a standard DNS query. */
    void question(byte[] b,int start,int end) {
        if (!domains || start<0 || end>b.length || end-start<17 || (u16(b,start+2)&0xf800)!=0 ||
                u16(b,start+4)!=1) return;
        int pos=start+12;
        StringBuilder name=new StringBuilder(48);
        while (pos<end) {
            int size=b[pos++]&255;
            if (size==0) {
                if (name.length()==0 || pos+4>end || u16(b,pos+2)!=1) return;
                int type=u16(b,pos);
                String rr=switch (type) {
                    case 1 -> "A";
                    case 28 -> "AAAA";
                    case 65 -> "HTTPS";
                    case 64 -> "SVCB";
                    case 12 -> "PTR";
                    case 16 -> "TXT";
                    case 33 -> "SRV";
                    default -> "TYPE"+type;
                };
                ConnectionLog.record(this,ConnectionLog.Kind.DNS,rr+"  "+name.toString().toLowerCase(Locale.ROOT));
                return;
            }
            if (size>63 || size>end-pos || pos+size-start-12>254) return;
            if (name.length()>0) name.append('.');
            for (int j=0;j<size;j++) {
                int c=b[pos++]&255;
                if (!(c>='a' && c<='z' || c>='A' && c<='Z' || c>='0' && c<='9' || c=='-' || c=='_')) return;
                name.append((char)c);
            }
        }
    }
}
