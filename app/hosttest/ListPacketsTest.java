package nav.dash.link;

import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Contact-list and SMS packets: same layout as the official app (type/sub, length, IV + AES-CBC text + 0 byte). */
public class ListPacketsTest {
    static int n = 0, fail = 0;
    static void eq(String what, Object got, Object want) {
        n++;
        if (!String.valueOf(got).equals(String.valueOf(want))) { fail++; System.out.println("FAIL " + what + ": got " + got + " want " + want); }
    }
    static byte[] key = new byte[32];
    static byte[] decrypt(byte[] enc) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(Arrays.copyOfRange(enc, 0, 16)));
        return c.doFinal(enc, 16, enc.length - 16);
    }
    static byte[] value(byte[] pkt) { int len = ((pkt[19] & 0xFF) << 8) | (pkt[20] & 0xFF); return Arrays.copyOfRange(pkt, 21, 21 + len); }

    public static void main(String[] a) throws Exception {
        for (int i = 0; i < 32; i++) key[i] = (byte) (i * 7 + 1);
        byte[] enc = DashProtocol.encText("Rutuja", key);
        eq("IV + one padded block", enc.length, 32);
        eq("text then a 0 byte", Arrays.toString(decrypt(enc)), Arrays.toString(new byte[]{'R', 'u', 't', 'u', 'j', 'a', 0}));
        eq("empty text is just the 0 byte", Arrays.toString(decrypt(DashProtocol.encText("", key))), "[0]");
        eq("characters above 254 become 0xFF", Arrays.toString(decrypt(DashProtocol.encText("a\u0928", key))), Arrays.toString(new byte[]{'a', (byte) 0xFF, 0}));
        eq("random IV each time", Arrays.equals(enc, DashProtocol.encText("Rutuja", key)), false);

        for (int slot = 0; slot < 5; slot++) {
            byte[] p = DashProtocol.contactSlot(slot, enc);
            eq("slot type " + slot, (p[17] & 0xFF) + "/" + (p[18] & 0xFF), "5/" + (0x1C + slot));
            eq("slot value " + slot, Arrays.equals(value(p), enc), true);
        }
        byte[] end = DashProtocol.listEnd(DashProtocol.LIST_DIALED);
        eq("list end type", (end[17] & 0xFF) + "/" + (end[18] & 0xFF), "5/35");
        eq("list end value", Arrays.toString(value(end)), "[-52]");
        byte[] un = DashProtocol.unreadSms(3);
        eq("unread sms type", (un[17] & 0xFF) + "/" + (un[18] & 0xFF), "6/9");
        eq("unread sms value", Arrays.toString(value(un)), "[0, 3]");
        eq("missed count type", (DashProtocol.missedCount(2)[18] & 0xFF), 10);
        int[] body = {0x24, 0x25, 0x26, 0x4E, 0x4F}, from = {0x27, 0x28, 0x29, 0x50, 0x51}, time = {0x2A, 0x2B, 0x2C, 0x52, 0x53};
        for (int i = 0; i < 5; i++) {
            eq("sms body sub " + i, DashProtocol.smsBody(i, enc)[18] & 0xFF, body[i]);
            eq("sms from sub " + i, DashProtocol.smsFrom(i, enc)[18] & 0xFF, from[i]);
            eq("sms time sub " + i, DashProtocol.smsTime(i, enc)[18] & 0xFF, time[i]);
        }
        System.out.println(n - fail + "/" + n + " passed");
        if (fail > 0) System.exit(1);
    }
}
