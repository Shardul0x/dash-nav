package nav.dash;

import android.app.Notification;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.regex.Pattern;

/**
 * Reads chat notifications (WhatsApp, Telegram, Instagram, SMS...) with their full text and hands them to the dash popup.
 * The helper's `dumpsys notification` cannot see MessagingStyle text (WhatsApp shows up with an empty title and text), so this
 * needs notification access: Settings > Notifications > Device & app notifications > Dash Nav. It only acts while a ride is running.
 */
public class DashNotifListener extends NotificationListenerService {
    private static final Pattern CHAT_PKG = Pattern.compile("(?i)whatsapp|telegram|messaging|\\.mms|\\.sms|thoughtcrime|orca|messenger|instagram|signal");
    private static final Pattern COUNT = Pattern.compile("(?i)^\\d+\\s+(new\\s+)?messages?\\b.*");

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        try { handle(sbn); } catch (Throwable ignored) {}
    }

    private void handle(StatusBarNotification sbn) {
        if (!DashService.active) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        if (Notification.CATEGORY_CALL.equals(n.category) && n.extras != null) {          // incoming / ongoing call: who is it
            CharSequence who = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            if (who != null) DashService.noteCaller(who.toString().trim());
            return;
        }
        int skip = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_FOREGROUND_SERVICE;
        if ((n.flags & skip) != 0) return;
        String pkg = sbn.getPackageName();
        if (pkg.equals(getPackageName()) || pkg.equals(NavState.MAPS) || pkg.startsWith("com.android.systemui")) return;
        if (!Notification.CATEGORY_MESSAGE.equals(n.category) && !CHAT_PKG.matcher(pkg).find()) return;
        Bundle e = n.extras;
        if (e == null) return;

        String title = str(e.getCharSequence(Notification.EXTRA_TITLE));
        String text = str(e.getCharSequence(Notification.EXTRA_TEXT));
        @SuppressWarnings("deprecation") Parcelable[] msgs = e.getParcelableArray(Notification.EXTRA_MESSAGES);   // MessagingStyle: newest last
        if (msgs != null && msgs.length > 0 && msgs[msgs.length - 1] instanceof Bundle) {
            Bundle last = (Bundle) msgs[msgs.length - 1];
            String t = str(last.getCharSequence("text")), who = str(last.getCharSequence("sender"));
            Object sp = last.get("sender_person");
            if (who.isEmpty() && sp instanceof android.app.Person && ((android.app.Person) sp).getName() != null) who = str(((android.app.Person) sp).getName());
            if (!t.isEmpty()) {
                String convo = str(e.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
                if (!convo.isEmpty() && !who.isEmpty()) { title = convo; text = who + ": " + t; }   // group chat
                else { if (title.isEmpty()) title = who; text = t; }
            }
        }
        if (text.isEmpty()) text = str(e.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (text.isEmpty() || COUNT.matcher(text).matches()) return;   // "3 new messages" is a summary, not a message
        DashService.popup(title, text, "listener");
    }

    private static String str(CharSequence c) { return c == null ? "" : c.toString().replaceAll("\\s+", " ").trim(); }
}
