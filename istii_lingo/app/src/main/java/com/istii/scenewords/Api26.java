package com.istii.scenewords;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

/** Calls that only exist on Android 8+. Use only after checking SDK_INT >= 26. */
final class Api26 {
    static Notification.Builder builder(Context c) {
        NotificationManager m = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        m.createNotificationChannel(new NotificationChannel("daily", "Daily review", NotificationManager.IMPORTANCE_DEFAULT));
        return new Notification.Builder(c, "daily");
    }
}
