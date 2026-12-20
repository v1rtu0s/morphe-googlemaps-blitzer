package org.ungoogled.ui;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Speed-trap warnings on the car's display (experimental). Android Auto cannot show Maps' phone-side
 * Views, but it does mirror the phone's navigation notifications to the car screen. This posts one
 * ongoing notification, in the navigation category, while a trap is ahead on the route, and cancels it
 * when the warning clears. It is text only: the car shows the title and text, and Android Auto decides
 * how long it stays. Off until switched on in Waze & external data source.
 */
public final class CarHud {
    private CarHud() {}

    public static final String KEY_ON = "car_hud";
    private static final String CHANNEL = "car_hud_warnings";
    private static final int NOTIF_ID = 41050;
    private static final int REQ_OPEN = 41051;

    /** The last text posted, so an update that changes nothing does not re-notify the car. */
    private static String lastText = "";

    /** Whether the user switched the car display on. */
    public static boolean on(Context c) {
        return c.getSharedPreferences(Shapes.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false);
    }

    public static void setOn(Context c, boolean on) {
        c.getSharedPreferences(Shapes.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply();
        if (!on) clear(c);
    }

    /** Shows or updates the warning for [cam] at [distM] metres. Safe to call often; a no-op when off. */
    static void show(Context c, MobileSpeedCameras.MobileCamera cam, double distM) {
        if (c == null || cam == null || !on(c)) return;
        try {
            String title = "Speed trap ahead · " + formatDistance(distM);
            String text = MobileSpeedCameras.label(cam);
            if (cam.speedLimitKmh > 0) text += " · limit " + cam.speedLimitKmh + " km/h";
            String key = title + "|" + text;
            if (key.equals(lastText)) return;
            lastText = key;
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(nm);
            nm.notify(NOTIF_ID, build(c, title, text));
        } catch (Throwable t) {
            android.util.Log.w("UA", "car hud show", t);
        }
    }

    /** Removes the warning from the car display. */
    static void clear(Context c) {
        if (c == null || lastText.isEmpty()) return;
        lastText = "";
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable t) {
            android.util.Log.w("UA", "car hud clear", t);
        }
    }

    private static Notification build(Context c, String title, String text) {
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        PendingIntent pi = open == null ? null : PendingIntent.getActivity(
                c, REQ_OPEN, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, CHANNEL)
                : new Notification.Builder(c);
        nb.setSmallIcon(c.getApplicationInfo().icon != 0 ? c.getApplicationInfo().icon : android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_NAVIGATION)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= 31) nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return nb.build();
    }

    private static void ensureChannel(NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Speed traps on the car display", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Speed-trap warnings mirrored to Android Auto");
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    static String formatDistance(double m) {
        if (m >= 1000.0) return String.format(java.util.Locale.US, "%.1f km", m / 1000.0);
        return Math.max(0, Math.round(m / 10.0) * 10) + " m";
    }
}
