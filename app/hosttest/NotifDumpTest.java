package nav.dash;

import java.nio.file.*;

/** Host test for NotifDump against a real captured `dumpsys notification --noredact` Maps record. */
public class NotifDumpTest {
    static int fail = 0, n = 0;
    static void eq(String what, Object got, Object want) { n++; if (!String.valueOf(got).equals(String.valueOf(want))) { fail++; System.out.println("FAIL " + what + ": got '" + got + "' want '" + want + "'"); } }
    public static void main(String[] a) throws Exception {
        String maps = new String(Files.readAllBytes(Paths.get("fixtures/maps-nav.txt")));
        NotifDump.Result r = NotifDump.parse("Current Notification Manager state:\n  Notification List:\n" + maps + "\n  Snoozed notifications:\n    android.title=String (should be ignored)\n");
        eq("nav found", r.nav, true);
        eq("title", r.title, "Head toward Main Rd");
        eq("subText (no-break space normalised)", r.sub, "Arrive 10:52 am");
        eq("text null -> empty", r.text, "");
        eq("progress", r.progress, 0);
        eq("max", r.max, 18807);
        eq("no caller", r.caller, "");
        // parentheses inside the value, a call record, and a non-nav Maps notification
        String turn = maps.replace("android.title=SpannableString (Head toward Main Rd)",
                "android.title=SpannableString (700 m · Turn right after City Travels (on the right) onto Mill Rd)");
        String call = "    NotificationRecord(0x1: pkg=com.google.android.dialer user=UserHandle{0} id=7 tag=null importance=5 key=x: Notification(channel=phone_incoming_call category=call flags=ONGOING_EVENT|FOREGROUND_SERVICE vis=PUBLIC))\n"
                + "          extras={\n                android.title=String (Alex)\n                android.text=String (Incoming call)\n          }\n";
        String other = "    NotificationRecord(0x2: pkg=com.google.android.apps.maps user=UserHandle{0} id=9 tag=null importance=2 key=y: Notification(channel=promo category=recommendation vis=PUBLIC))\n"
                + "                android.title=String (Rate this place)\n";
        NotifDump.Result r2 = NotifDump.parse("  Notification List:\n" + other + call + turn);
        eq("title with nested parens", r2.title, "700 m · Turn right after City Travels (on the right) onto Mill Rd");
        eq("caller", r2.caller, "Alex");
        eq("promo Maps notification ignored", r2.nav && !r2.title.startsWith("Rate"), true);
        NotifDump.Result r3 = NotifDump.parse("  Notification List:\n" + other);
        eq("no nav when Maps isn't navigating", r3.nav, false);
        eq("empty dump", NotifDump.parse("").nav, false);
        eq("caller in title", NotifDump.callerName("Alex", "Incoming call"), "Alex");
        eq("caller in text (Samsung style)", NotifDump.callerName("Incoming call", "Alex"), "Alex");
        eq("number only", NotifDump.callerName("Incoming voice call", "+1 555 0100"), "+1 555 0100");
        eq("WhatsApp", NotifDump.callerName("Rahul", "Incoming voice call"), "Rahul");
        eq("ongoing", NotifDump.callerName("Ongoing call", "Mom"), "Mom");
        eq("both generic", NotifDump.callerName("Incoming call", "Calling…"), "");
        eq("wifi call", NotifDump.callerName("Wi-Fi call", "Office"), "Office");
        String samsung = "    NotificationRecord(0x3: pkg=com.samsung.android.incallui user=UserHandle{0} id=1 tag=null importance=5 key=z: Notification(channel=incoming category=call flags=ONGOING_EVENT vis=PUBLIC))\n"
                + "                android.title=String (Incoming call)\n                android.text=String (Corner Office)\n";
        eq("samsung record", NotifDump.parse("  Notification List:\n" + samsung).caller, "Corner Office");
        // chat messages (no notification access): WhatsApp / category=msg shown, noise skipped
        String wa = "    NotificationRecord(0x4: pkg=com.whatsapp user=UserHandle{0} id=5 tag=null importance=4 key=a: Notification(channel=messages category=msg flags=AUTO_CANCEL vis=PRIVATE))\n"
                + "                android.title=String (Shambhavi)\n                android.text=SpannableString (Where are you?)\n";
        String waWeb = "    NotificationRecord(0x5: pkg=com.whatsapp user=UserHandle{0} id=6 tag=null importance=2 key=b: Notification(channel=silent flags=ONGOING_EVENT|FOREGROUND_SERVICE vis=PRIVATE))\n"
                + "                android.title=String (WhatsApp Web)\n                android.text=String (Web is active)\n";
        String summary = "    NotificationRecord(0x6: pkg=com.whatsapp user=UserHandle{0} id=7 tag=null importance=4 key=c: Notification(channel=messages category=msg flags=GROUP_SUMMARY vis=PRIVATE))\n"
                + "                android.title=String (WhatsApp)\n                android.text=String (3 new messages)\n";
        String sms = "    NotificationRecord(0x7: pkg=com.google.android.apps.messaging user=UserHandle{0} id=8 tag=null importance=4 key=d: Notification(channel=c category=msg vis=PRIVATE))\n"
                + "                android.title=String (HDFC)\n                android.text=String (Rs 500 debited)\n";
        String own = "    NotificationRecord(0x8: pkg=nav.dash user=UserHandle{0} id=1 tag=null importance=2 key=e: Notification(channel=dash category=msg vis=PRIVATE))\n"
                + "                android.title=String (Dash Nav 2)\n                android.text=String (Waiting)\n";
        NotifDump.Result rm = NotifDump.parse("  Notification List:\n" + wa + waWeb + summary + sms + own + call + turn);
        eq("message count (web/summary/own skipped)", rm.msgs.size(), 2);
        eq("whatsapp pkg", rm.msgs.get(0)[0], "com.whatsapp");
        eq("whatsapp title", rm.msgs.get(0)[1], "Shambhavi");
        eq("whatsapp text", rm.msgs.get(0)[2], "Where are you?");
        eq("sms title", rm.msgs.get(1)[1], "HDFC");
        eq("call still found next to messages", rm.caller, "Alex");
        eq("nav still found next to messages", rm.nav, true);
        eq("no messages in a quiet tray", NotifDump.parse("  Notification List:\n" + other).msgs.size(), 0);
        // WhatsApp shapes: "2 new messages" under a sender is a chat; the app-level summary is not; bigText is a fallback
        String waMulti = "    NotificationRecord(0x9: pkg=com.whatsapp user=UserHandle{0} id=9 tag=null importance=4 key=f: Notification(channel=messages category=msg vis=PRIVATE))\n"
                + "                android.title=String (Shambhavi)\n                android.text=String (2 new messages)\n";
        String waApp = "    NotificationRecord(0xa: pkg=com.whatsapp user=UserHandle{0} id=10 tag=null importance=4 key=g: Notification(channel=messages category=msg vis=PRIVATE))\n"
                + "                android.title=String (WhatsApp)\n                android.text=String (5 new messages)\n";
        String waFrom = "    NotificationRecord(0xb: pkg=com.whatsapp user=UserHandle{0} id=11 tag=null importance=4 key=h: Notification(channel=messages category=msg vis=PRIVATE))\n"
                + "                android.title=String (Group)\n                android.text=String (3 new messages from 2 chats)\n";
        String waBig = "    NotificationRecord(0xc: pkg=com.whatsapp user=UserHandle{0} id=12 tag=null importance=4 key=i: Notification(channel=messages category=msg vis=PRIVATE))\n"
                + "                android.title=String (Dad)\n                android.text=null\n                android.bigText=SpannableString (Call me back)\n";
        NotifDump.Result rw = NotifDump.parse("  Notification List:\n" + waMulti + waApp + waFrom + waBig);
        eq("whatsapp: sender + count kept, app/from summaries dropped", rw.msgs.size(), 2);
        eq("whatsapp count text", rw.msgs.get(0)[2], "2 new messages");
        eq("bigText fallback", rw.msgs.get(1)[2], "Call me back");
        eq("diag mentions the package", rw.diag.get(0).startsWith("com.whatsapp cat=msg title="), true);
        eq("diag never holds message text", rw.diag.toString().contains("Call me back"), false);
        System.out.println(n - fail + "/" + n + " passed");
        System.exit(fail == 0 ? 0 : 1);
    }
}
