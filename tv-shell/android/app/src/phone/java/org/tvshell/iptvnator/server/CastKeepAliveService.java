package org.tvshell.iptvnator.server;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.tvshell.iptvnator.R;

/**
 * Phone build only: keeps the app alive while a stream is cast through the phone. A foreground service
 * (with a notification and a Stop button) plus a CPU and Wi-Fi lock, so the stream keeps flowing with the
 * screen off or the app in the background. Stops on Stop, or after a safety limit.
 */
public final class CastKeepAliveService extends Service {

    static final String ACTION_STOP = "org.tvshell.iptvnator.CAST_STOP";
    static final String ACTION_SKIP = "org.tvshell.iptvnator.CAST_SKIP";
    static final String EXTRA_SECONDS = "seconds";
    private static final String CHANNEL = "cast";
    private static final int NOTIFICATION_ID = 4301;
    private static final long MAX_MS = 8L * 60 * 60 * 1000;

    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable limit = new Runnable() {
        @Override public void run() {
            stopCastingOffMainThread();
        }
    };

    /** Talking to the TV is network work: never on the main thread. */
    private void stopCastingOffMainThread() {
        final CastService service = CastService.get(this);
        new Thread(new Runnable() {
            @Override public void run() {
                service.stopCasting();
            }
        }, "cast-stop").start();
    }

    static void start(Context context) {
        Intent intent = new Intent(context, CastKeepAliveService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (RuntimeException e) {
            // Not allowed to start from here (app in the background): the stream still works while the app is open.
        }
    }

    private static volatile boolean running;
    private static volatile String lastLine = "";

    /** Shows the relay's latest event (for example a provider reconnect) in the casting notification. */
    static void status(Context context, String line) {
        lastLine = line; // kept so a notification that starts a moment later still shows it
        if (!running) return; // never bring the notification back after casting ended
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, build(context, line));
        } catch (RuntimeException ignored) {
            // The notification is only a convenience.
        }
    }

    private static Notification build(Context context, String detail) {
        Intent stop = new Intent(context, CastKeepAliveService.class).setAction(ACTION_STOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent stopPi = PendingIntent.getService(context, 0, stop, piFlags);
        PendingIntent backPi = PendingIntent.getService(context, 1,
                new Intent(context, CastKeepAliveService.class).setAction(ACTION_SKIP).putExtra(EXTRA_SECONDS, -60), piFlags);
        PendingIntent forwardPi = PendingIntent.getService(context, 2,
                new Intent(context, CastKeepAliveService.class).setAction(ACTION_SKIP).putExtra(EXTRA_SECONDS, 60), piFlags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
        String text = detail == null || detail.isEmpty() ? "Keep this on to keep the stream going. Tap Stop to end it." : detail;
        b.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Casting to your TV")
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "-1 min", backPi).build())
            .addAction(new Notification.Action.Builder(null, "+1 min", forwardPi).build())
            .addAction(new Notification.Action.Builder(null, "Stop casting", stopPi).build());
        return b.build();
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, CastKeepAliveService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopCastingOffMainThread();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SKIP.equals(intent.getAction())) {
            // Only schedules the jump (no network work here).
            CastService.get(this).skip(intent.getIntExtra(EXTRA_SECONDS, 0) * 1000L);
            if (!running) stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW));
        }
        running = true;
        Notification n = build(this, lastLine);
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIFICATION_ID, n);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (cpu == null && pm != null) {
            cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "streambros:cast");
            cpu.setReferenceCounted(false);
            cpu.acquire(MAX_MS);
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null && wm != null) {
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "streambros:cast");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }
        handler.removeCallbacks(limit);
        handler.postDelayed(limit, MAX_MS);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        lastLine = "";
        handler.removeCallbacks(limit);
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
