package com.istii.scenewords;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;

public class Reminder extends BroadcastReceiver {
    private static final String FIRE = "com.istii.scenewords.REMIND";

    @Override
    public void onReceive(Context c, Intent i) {
        if (FIRE.equals(i.getAction())) notifyIfDue(c);
        // Also runs after reboot, app update and clock changes, which drop or shift alarms.
        schedule(c);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("reminder", Context.MODE_PRIVATE);
    }

    static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, new Intent(c, Reminder.class).setAction(FIRE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("on", false)) return;
        Calendar t = Calendar.getInstance();
        t.set(Calendar.HOUR_OF_DAY, p.getInt("hour", 21));
        t.set(Calendar.MINUTE, p.getInt("minute", 0));
        t.set(Calendar.SECOND, 0);
        t.set(Calendar.MILLISECOND, 0);
        if (t.getTimeInMillis() <= System.currentTimeMillis()) t.add(Calendar.DAY_OF_MONTH, 1);
        // Inexact on purpose: needs no special alarm permission.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.getTimeInMillis(), pi);
    }

    /** Same day numbering as the page: local calendar date counted as UTC days. */
    private static long today() {
        Calendar now = Calendar.getInstance();
        Calendar utc = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        utc.clear();
        utc.set(now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH));
        return utc.getTimeInMillis() / 86400000L;
    }

    private static int dueCount(Context c) {
        try (InputStream in = new FileInputStream(new File(c.getFilesDir(), "data.json"))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            JSONArray items = new JSONObject(out.toString("UTF-8")).getJSONArray("items");
            long day = today();
            int due = 0;
            for (int k = 0; k < items.length(); k++) {
                JSONObject x = items.getJSONObject(k);
                JSONObject srs = x.optJSONObject("srs");
                if (!x.optString("bangla").isEmpty() && (srs == null || srs.optLong("due") <= day)) due++;
            }
            return due;
        } catch (Exception e) {
            return 0;
        }
    }

    private static void notifyIfDue(Context c) {
        int due = dueCount(c);
        if (due == 0) return;
        PendingIntent open = PendingIntent.getActivity(c, 1,
                new Intent(c, MainActivity.class).putExtra("open", "review")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? Api26.builder(c) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("istii_lingo")
                .setContentText(due + (due == 1 ? " word is" : " words are") + " waiting for review")
                .setContentIntent(open)
                .setAutoCancel(true);
        ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(1, b.build());
    }
}
