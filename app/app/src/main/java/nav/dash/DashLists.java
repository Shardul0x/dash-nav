package nav.dash;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;

import nav.dash.link.DashLink;
import nav.dash.link.DashProtocol;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The dash's own phone and message screens: favourite / received / missed / dialed contacts (5 each) and the last 5 SMS.
 * The dash asks for a list (09 01: AA + list code) and tells us which row the rider picked (09 01: row + list code);
 * we answer with encrypted names and place the call. Needs the optional permissions: contacts, call log, SMS, phone.
 */
final class DashLists {
    private final Context ctx;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final String[][] numbers = new String[4][5];          // per list: the number behind each row
    private String smsSig = "";
    private long smsCheckedAt;

    DashLists(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    private static final class Entry { final String label, number; Entry(String l, String n) { label = l; number = n; } }

    private static int index(int list) {
        switch (list) {
            case DashProtocol.LIST_FAVOURITE: return 0;
            case DashProtocol.LIST_RECEIVED: return 1;
            case DashProtocol.LIST_MISSED: return 2;
            case DashProtocol.LIST_DIALED: return 3;
            default: return -1;
        }
    }
    private static final String[] NAMES = {"favourites", "received", "missed", "dialed"};

    private boolean has(String perm) { return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }
    private static String nz(String s) { return s == null ? "" : s.trim(); }
    private static String clip(String s, int n) { return s.length() > n ? s.substring(0, n) : s; }

    /** Dash event 09 01: a == 0xAA means "send me this list", 0..4 means the rider picked that row. */
    void onDashEvent(final DashLink link, final int a, final int list) {
        final int li = index(list);
        if (li < 0 || link == null) return;
        io.execute(() -> {
            try {
                if (a == 0xAA) sendList(link, li, list);
                else if (a < 5) dial(li, a);
            } catch (Throwable t) { RideLog.add("dash list failed: " + t); }
        });
    }

    private void sendList(DashLink link, int li, int list) {
        byte[] key = link.sessionKey();
        if (key == null) return;
        List<Entry> e = load(li);
        List<byte[]> pk = new ArrayList<>();
        if (li == 2) pk.add(DashProtocol.missedCount(unreadMissed()));
        for (int i = 0; i < 5; i++) {
            numbers[li][i] = i < e.size() ? e.get(i).number : null;
            pk.add(DashProtocol.contactSlot(i, DashProtocol.encText(i < e.size() ? clip(e.get(i).label, 19) : "", key)));
        }
        pk.add(DashProtocol.listEnd(list));
        link.sendAll(pk, 10);
        RideLog.add("dash list " + NAMES[li] + ": " + e.size() + " entries" + (e.isEmpty() ? " (check contacts / call log permission)" : ""));
    }

    private void dial(int li, int row) {
        String number = numbers[li][row];
        if (number == null) return;
        if (!has(Manifest.permission.CALL_PHONE)) { RideLog.add("dial from dash: phone permission missing"); return; }
        try {
            ctx.getSystemService(TelecomManager.class).placeCall(Uri.fromParts("tel", number, null), new Bundle());
            RideLog.add("dial from dash: " + NAMES[li] + " row " + row);          // no number in the log
        } catch (Exception ex) { RideLog.add("dial from dash failed: " + ex); }
    }

    private List<Entry> load(int li) {
        switch (li) {
            case 0: return favourites();
            case 1: return calls(CallLog.Calls.INCOMING_TYPE);
            case 2: return calls(CallLog.Calls.MISSED_TYPE);
            default: return calls(CallLog.Calls.OUTGOING_TYPE);
        }
    }

    private List<Entry> calls(int type) {
        List<Entry> out = new ArrayList<>();
        if (!has(Manifest.permission.READ_CALL_LOG)) return out;
        try (Cursor c = ctx.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                new String[]{CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME}, CallLog.Calls.TYPE + "=?",
                new String[]{String.valueOf(type)}, CallLog.Calls.DATE + " DESC")) {
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            while (c != null && c.moveToNext() && out.size() < 5) {
                String num = nz(c.getString(0)), name = nz(c.getString(1));
                if (num.isEmpty() || !seen.add(num)) continue;
                out.add(new Entry(name.isEmpty() ? num : name, num));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private int unreadMissed() {
        if (!has(Manifest.permission.READ_CALL_LOG)) return 0;
        try (Cursor c = ctx.getContentResolver().query(CallLog.Calls.CONTENT_URI, new String[]{CallLog.Calls._ID},
                CallLog.Calls.TYPE + "=? AND " + CallLog.Calls.NEW + "=1", new String[]{String.valueOf(CallLog.Calls.MISSED_TYPE)}, null)) {
            return c == null ? 0 : Math.min(c.getCount(), 99);
        } catch (Exception e) { return 0; }
    }

    private List<Entry> favourites() {
        List<Entry> out = new ArrayList<>();
        if (!has(Manifest.permission.READ_CONTACTS)) return out;
        try (Cursor c = ctx.getContentResolver().query(ContactsContract.Contacts.CONTENT_URI,
                new String[]{ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME},
                ContactsContract.Contacts.STARRED + "=1 AND " + ContactsContract.Contacts.HAS_PHONE_NUMBER + "=1", null,
                ContactsContract.Contacts.DISPLAY_NAME + " COLLATE LOCALIZED ASC")) {
            while (c != null && c.moveToNext() && out.size() < 5) {
                String num = firstNumber(c.getLong(0));
                if (!num.isEmpty()) out.add(new Entry(nz(c.getString(1)), num));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String firstNumber(long contactId) {
        try (Cursor p = ctx.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER}, ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?",
                new String[]{String.valueOf(contactId)}, ContactsContract.CommonDataKinds.Phone.IS_PRIMARY + " DESC")) {
            if (p != null && p.moveToFirst()) return nz(p.getString(0));
        } catch (Exception ignored) {}
        return "";
    }

    private String nameFor(String number) {
        if (number.isEmpty() || !has(Manifest.permission.READ_CONTACTS)) return number;
        try (Cursor c = ctx.getContentResolver().query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !nz(c.getString(0)).isEmpty()) return nz(c.getString(0));
        } catch (Exception ignored) {}
        return number;
    }

    /** The dash's message screen: unread count + last 5 SMS (text up to 79 characters, sender, time). */
    void sendSms(final DashLink link) {
        if (link == null) return;
        io.execute(() -> { try { pushSms(link, true); } catch (Throwable t) { RideLog.add("dash sms failed: " + t); } });
    }

    /** Called about once a minute: resend only if the inbox changed. */
    void refreshSms(final DashLink link, long now) {
        if (link == null || now - smsCheckedAt < 60_000) return;
        smsCheckedAt = now;
        io.execute(() -> { try { pushSms(link, false); } catch (Throwable t) { RideLog.add("dash sms failed: " + t); } });
    }

    private void pushSms(DashLink link, boolean force) {
        byte[] key = link.sessionKey();
        if (key == null || !has(Manifest.permission.READ_SMS)) return;
        List<String[]> rows = new ArrayList<>();        // {number, body, date}
        int unread = 0;
        try (Cursor c = ctx.getContentResolver().query(Uri.parse("content://sms/inbox"), new String[]{"address", "body", "date", "read"},
                null, null, "date DESC")) {
            while (c != null && c.moveToNext()) {
                if (c.getInt(3) == 0) unread++;
                if (rows.size() < 5) rows.add(new String[]{nz(c.getString(0)), nz(c.getString(1)), String.valueOf(c.getLong(2))});
            }
        } catch (Exception e) { return; }
        StringBuilder sig = new StringBuilder().append(unread);
        for (String[] r : rows) sig.append('|').append(r[2]);
        if (!force && sig.toString().equals(smsSig)) return;
        smsSig = sig.toString();
        SimpleDateFormat fmt = new SimpleDateFormat("MMddhhmmss", Locale.US);      // same format as the official app
        List<byte[]> pk = new ArrayList<>();
        pk.add(DashProtocol.unreadSms(Math.min(unread, 99)));
        for (int i = 0; i < 5; i++) {
            boolean have = i < rows.size();
            String[] r = have ? rows.get(i) : new String[]{"", "", "0"};
            pk.add(DashProtocol.smsBody(i, DashProtocol.encText(clip(r[1], 79), key)));
            pk.add(DashProtocol.smsFrom(i, DashProtocol.encText(have ? clip(nameFor(r[0]), 19) : "", key)));
            pk.add(DashProtocol.smsTime(i, DashProtocol.encText(have ? fmt.format(new Date(Long.parseLong(r[2]))) : "", key)));
        }
        link.sendAll(pk, 10);
        RideLog.add("dash sms: " + rows.size() + " messages, " + unread + " unread");
    }
}
