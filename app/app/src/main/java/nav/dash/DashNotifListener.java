package nav.dash;

import android.content.Intent;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public class DashNotifListener extends NotificationListenerService {
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        
        String pkg = sbn.getPackageName();
        if (pkg.contains("whatsapp") || pkg.contains("messaging") || pkg.contains("sms")) {
            Bundle extras = sbn.getNotification().extras;
            String title = extras.getString("android.title", "");
            CharSequence textObj = extras.getCharSequence("android.text");
            String text = textObj != null ? textObj.toString() : "";
            
            if (!title.isEmpty() && !text.isEmpty()) {
                Intent i = new Intent("dashnav.NEW_NOTIF");
                i.putExtra("title", title);
                i.putExtra("text", text);
                sendBroadcast(i);
            }
        }
    }
}
