package net.gatelink.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class WireTest {
    interface Case { void run() throws Exception; }
    static void reject(Case test) throws Exception {
        try { test.run(); throw new AssertionError("bad input accepted"); }
        catch (IOException expected) {}
    }
    static void check(boolean flag) { if (!flag) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        byte[] wire = new Pack().put("a", 7).encode();
        check(Arrays.equals(wire,new byte[]{0,0,0,1,0,0,0,2,97,0,0,0,0,0,0,0,1,0,0,0,7}));
        check(Pack.decode(wire).number("A")==7);
        for (int n=0;n<wire.length;n++) {
            byte[] bad=Arrays.copyOf(wire,n);
            reject(()->Pack.decode(bad));
        }
        reject(()->Pack.decode(new byte[]{127,-1,-1,-1}));
        Pack req=Pack.decode(SoftEther.login().encode());
        check(req.string("hubname").equals("VPNGATE") && req.number("use_encrypt")==1);
        check(req.dataLength("unique_id")==20 && req.number("max_connection")==1);
        Pack welcome=new Pack().put("use_encrypt",1).put("session_key",new byte[20]);
        SoftEther.checkWelcome(welcome);
        for (String field : new String[]{"use_fast_rc4","use_compress","half_connection","redirect","qos",
                "use_udp_acceleration","error"}) {
            reject(()->SoftEther.checkWelcome(welcome.put(field,1)));
            welcome.put(field,0);
        }
        reject(()->SoftEther.checkWelcome(welcome.put("use_encrypt",0)));
        byte[] response=welcome.put("use_encrypt",1).encode();
        ByteArrayOutputStream stream=new ByteArrayOutputStream();
        stream.write(("HTTP/1.1 200 OK\r\nContent-Length: "+response.length+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        stream.write(response);stream.write(47);
        DataInputStream input=new DataInputStream(new ByteArrayInputStream(stream.toByteArray()));
        SoftEther.checkWelcome(SoftEther.readResponse(input));
        check(input.readUnsignedByte()==47);
        for (String raw : new String[]{"HTTP/1.1 302 Redirect\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 89999999\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nContent-Length: 4\r\n\r\n"}) {
            reject(()->SoftEther.readResponse(new DataInputStream(new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)))));
        }
        System.out.println("WireTest OK");
    }
}
