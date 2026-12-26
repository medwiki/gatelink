package net.gatelink.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** SoftEther PACK wire format. See Mayaqua/Pack.c and Memory.c in the Stable tree. */
final class Pack {
    private final Map<String,Object> fields = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    Pack put(String key, Object value) { fields.put(key, value); return this; }
    int number(String key) { return fields.get(key) instanceof Integer i ? i : 0; }
    int dataLength(String key) { return fields.get(key) instanceof byte[] a ? a.length : -1; }
    String string(String key) { return fields.get(key) instanceof String s ? s : ""; }

    byte[] encode() throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(raw);
        out.writeInt(fields.size());
        for (Map.Entry<String,Object> entry : fields.entrySet()) {
            byte[] key = entry.getKey().getBytes(StandardCharsets.US_ASCII);
            // WriteBufStr counts the trailing NUL without actually sending it.
            out.writeInt(key.length + 1);
            out.write(key);
            Object value = entry.getValue();
            out.writeInt(value instanceof Integer ? 0 : value instanceof byte[] ? 1 : 2);
            out.writeInt(1);
            if (value instanceof Integer n) out.writeInt(n);
            else {
                byte[] data = value instanceof byte[] a ? a : ((String)value).getBytes(StandardCharsets.UTF_8);
                out.writeInt(data.length);
                out.write(data);
            }
        }
        return raw.toByteArray();
    }

    private static byte[] take(DataInputStream in, int length) throws IOException {
        if (length < 0 || length > in.available()) throw new IOException("Invalid PACK length");
        byte[] b = new byte[length];
        in.readFully(b);
        return b;
    }

    static Pack decode(byte[] raw) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        int count = in.readInt();
        if (count < 0 || count > 2048) throw new IOException("Invalid PACK count");
        Pack result = new Pack();
        int remaining = 16384;
        for (int i=0; i<count; i++) {
            int len = in.readInt();
            if (len < 2 || len > 256) throw new IOException("Invalid PACK key");
            String key = new String(take(in, len - 1), StandardCharsets.US_ASCII);
            int type = in.readInt(), n = in.readInt();
            if (n < 1 || n > remaining || result.fields.containsKey(key)) throw new IOException("Invalid PACK fields");
            remaining -= n;
            for (int j=0; j<n; j++) {
                Object val = switch (type) {
                    case 0 -> in.readInt();
                    case 1 -> take(in, in.readInt());
                    case 2, 3 -> new String(take(in, in.readInt()), StandardCharsets.UTF_8);
                    case 4 -> in.readLong();
                    default -> throw new IOException("Unknown PACK type");
                };
                if (j == 0) result.put(key, val);
            }
        }
        if (in.available() != 0) throw new IOException("Trailing PACK data");
        return result;
    }
}
