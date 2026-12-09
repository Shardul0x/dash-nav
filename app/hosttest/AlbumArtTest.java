package nav.dash.link;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Album-art packets must match the sender in the official Royal Enfield app (port of its chunking). */
public class AlbumArtTest {
    static int n = 0, fail = 0;
    static void eq(String what, Object got, Object want) {
        n++;
        if (!String.valueOf(got).equals(String.valueOf(want))) { fail++; System.out.println("FAIL " + what + ": got " + got + " want " + want); }
    }

    // ---- port of the official sender (m0d.a / m0d.e / m0d.c), with the seq byte left 0 ----
    static byte[] d(int i) { return new byte[]{(byte) (i >> 8), (byte) i}; }
    static byte[] head(int totalLen, int tlvLen) {
        byte[] b = new byte[totalLen];
        byte[] t = d(totalLen);
        b[0] = t[0]; b[1] = t[1]; b[3] = 2; b[8] = 2; b[9] = 1; b[11] = 5; b[12] = 75; b[13] = 49; b[14] = 71; b[15] = 32; b[17] = 5; b[18] = 64;
        byte[] l = d(tlvLen); b[19] = l[0]; b[20] = l[1];
        return b;
    }
    static byte[] offFirst(int i, int i2, byte[] data) {
        if (i <= 0) i = i2;
        byte[] b = head(i + 24, i + 3);
        b[21] = 0;
        byte[] t = d(data.length); b[22] = t[0]; b[23] = t[1];
        for (int k = 0; k < i; k++) b[k + 24] = data[k];
        return b;
    }
    static byte[] offChunk(int idx, int len, int size, byte[] data, boolean last) {
        byte[] b = head(len + 22, len + 1);
        b[21] = last ? (byte) 0xFF : (byte) idx;
        for (int k = 0; k < len; k++) b[k + 22] = data[idx * size + k];
        return b;
    }
    static List<byte[]> official(byte[] data) {
        List<byte[]> out = new ArrayList<>();
        int length = data.length / 1000, rem = data.length % 1000;
        if (rem > 0) length++;
        if (length == 1) { out.add(offFirst(rem, 1000, data)); out.add(offChunk(1, 0, 1000, data, true)); return out; }
        out.add(offFirst(1000, 1000, data));
        for (int i = 1; i < length - 1; i++) out.add(offChunk(i, 1000, 1000, data, false));
        out.add(offChunk(length - 1, rem, 1000, data, true));
        return out;
    }

    static byte[] sample(int len) { byte[] b = new byte[len]; for (int i = 0; i < len; i++) b[i] = (byte) (i * 31 + 7); return b; }

    public static void main(String[] a) {
        for (int len : new int[]{1, 999, 1001, 1500, 2500, 3999, 4096}) {          // sizes where the official sender is exact
            byte[] img = sample(len);
            List<byte[]> want = official(img), got = DashProtocol.albumArt(img);
            eq("packet count " + len, got.size(), want.size());
            for (int i = 0; i < want.size() && i < got.size(); i++)
                eq("packet " + i + " of " + len, Arrays.equals(got.get(i), want.get(i)), true);
        }
        // exact multiples of 1000: the official sender drops the last chunk; we must send every byte
        for (int len : new int[]{1000, 2000, 3000}) {
            byte[] img = sample(len);
            List<byte[]> got = DashProtocol.albumArt(img);
            int total = got.get(0).length - 24;                                    // first packet: header + index + 2-byte total length
            for (int i = 1; i < got.size(); i++) total += got.get(i).length - 22;  // others: header + index byte
            eq("all bytes sent for " + len, total, len);
            eq("last packet is the end marker for " + len, got.get(got.size() - 1)[21] & 0xFF, 0xFF);
        }
        System.out.println(n - fail + "/" + n + " passed");
        if (fail > 0) System.exit(1);
    }
}
