package org.ungoogled.mockgps;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.location.provider.ProviderProperties;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Foreground Service injecting real OS-level Android Mock Locations via LocationManager.
 * Exposes playback controls strictly via the Android Notification shade (no screen overlays),
 * leaving Google Maps 100% clean and unmodified.
 */
public final class MockLocationService extends Service {
    public static final String ACTION_START = "org.ungoogled.mockgps.ACTION_START";
    public static final String ACTION_STOP = "org.ungoogled.mockgps.ACTION_STOP";
    public static final String ACTION_TOGGLE_PAUSE = "org.ungoogled.mockgps.ACTION_TOGGLE_PAUSE";
    public static final String ACTION_SPEED_DOWN = "org.ungoogled.mockgps.ACTION_SPEED_DOWN";
    public static final String ACTION_SPEED_UP = "org.ungoogled.mockgps.ACTION_SPEED_UP";
    public static final String ACTION_RESTART_ROUTE = "org.ungoogled.mockgps.ACTION_RESTART_ROUTE";

    private static final String PREFS = "mock_gps_prefs";
    private static final String CHANNEL_ID = "mock_gps_drive_v1";
    private static final int NOTIF_ID = 7401;

    private static final String K_MODE = "mode";
    private static final String K_START_LAT = "start_lat";
    private static final String K_START_LNG = "start_lng";
    private static final String K_DEST_LAT = "dest_lat";
    private static final String K_DEST_LNG = "dest_lng";
    private static final String K_SPEED_KMH = "speed_kmh";
    private static final String K_TICK_MS = "tick_ms";
    private static final String K_END_BEHAVIOR = "end_behavior";
    private static final String K_LOOP_RADIUS_M = "loop_radius_m";
    private static final String K_JITTER = "jitter";
    private static final String K_CORNER_SLOW = "corner_slow";
    private static final String K_PRESET_IDX = "preset_idx";

    public interface StateListener {
        void onMockStateChanged();
    }

    public static final class Snapshot {
        public boolean running;
        public boolean paused;
        public int mode = MockRouteEngine.MODE_ROAD_P2P;
        public int endBehavior = MockRouteEngine.END_LOOP;
        public int tickMs = 500;
        public int presetIdx = 0;
        public float targetSpeedKmh = 50f;
        public float liveSpeedKmh = 0f;
        public float loopRadiusM = 800f;
        public boolean jitter = true;
        public boolean cornerSlowdown = true;
        public double startLat = 52.52192;
        public double startLng = 13.41321;
        public double destLat = 52.51452;
        public double destLng = 13.35011;
        public double curLat = 52.52192;
        public double curLng = 13.41321;
        public float headingDeg = 0f;
        public double progress = 0.0;
        public double routeLengthM = 0.0;
        public boolean routeLoading = false;
        public boolean routeIsRealRoad = false;
        public String routePtsJson = "[]";
        public String errorMsg = null;
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<StateListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final ExecutorService ROUTE_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "mock-gps-router");
            t.setDaemon(true);
            return t;
        }
    });

    private static volatile boolean loaded = false;
    private static int mode = MockRouteEngine.MODE_ROAD_P2P;
    private static int endBehavior = MockRouteEngine.END_LOOP;
    private static int tickMs = 500;
    private static int presetIdx = 0;
    private static float targetSpeedKmh = 50f;
    private static float loopRadiusM = 800f;
    private static boolean jitter = true;
    private static boolean cornerSlowdown = true;
    private static double startLat = 52.52192;
    private static double startLng = 13.41321;
    private static double destLat = 52.51452;
    private static double destLng = 13.35011;

    private static volatile boolean running = false;
    private static volatile boolean paused = false;
    private static volatile boolean reverseLeg = false;
    private static volatile double traveledM = 0.0;
    private static volatile double curLat = 52.52192;
    private static volatile double curLng = 13.41321;
    private static volatile float liveSpeedKmh = 0f;
    private static volatile float curHeadingDeg = 0f;
    private static volatile long lastStepMs = 0L;
    private static volatile boolean routeLoading = false;
    private static volatile int routeSeq = 0;
    private static volatile MockRouteEngine.RouteGeometry activeRoute = null;
    private static volatile String activeRouteJson = "[]";
    private static volatile String lastError = null;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private boolean gpsTestProviderRegistered = false;
    private boolean netTestProviderRegistered = false;
    private long lastNotifUpdateMs = 0L;

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            stepAndPushLocation();
            int interval;
            synchronized (LOCK) {
                interval = tickMs;
            }
            handler.postDelayed(this, Math.max(250L, interval));
        }
    };

    public static void addListener(StateListener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(StateListener l) {
        LISTENERS.remove(l);
    }

    private static void notifyListeners() {
        for (StateListener l : LISTENERS) {
            try {
                l.onMockStateChanged();
            } catch (Throwable ignored) {}
        }
    }

    public static void ensureLoaded(Context ctx) {
        if (loaded || ctx == null) return;
        synchronized (LOCK) {
            if (loaded) return;
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            mode = sp.getInt(K_MODE, MockRouteEngine.MODE_ROAD_P2P);
            endBehavior = sp.getInt(K_END_BEHAVIOR, MockRouteEngine.END_LOOP);
            tickMs = sp.getInt(K_TICK_MS, 500);
            presetIdx = sp.getInt(K_PRESET_IDX, 0);
            targetSpeedKmh = sp.getFloat(K_SPEED_KMH, 50f);
            loopRadiusM = sp.getFloat(K_LOOP_RADIUS_M, 800f);
            jitter = sp.getBoolean(K_JITTER, true);
            cornerSlowdown = sp.getBoolean(K_CORNER_SLOW, true);
            startLat = Double.longBitsToDouble(sp.getLong(K_START_LAT, Double.doubleToRawLongBits(52.52192)));
            startLng = Double.longBitsToDouble(sp.getLong(K_START_LNG, Double.doubleToRawLongBits(13.41321)));
            destLat = Double.longBitsToDouble(sp.getLong(K_DEST_LAT, Double.doubleToRawLongBits(52.51452)));
            destLng = Double.longBitsToDouble(sp.getLong(K_DEST_LNG, Double.doubleToRawLongBits(13.35011)));
            if (!MockRouteEngine.isValidLatLng(startLat, startLng)) {
                startLat = 52.52192;
                startLng = 13.41321;
            }
            if (!MockRouteEngine.isValidLatLng(destLat, destLng)) {
                destLat = 52.51452;
                destLng = 13.35011;
            }
            curLat = startLat;
            curLng = startLng;
            loaded = true;
        }
        rebuildRouteAsync(ctx, true);
    }

    private static void savePrefs(Context ctx) {
        if (ctx == null) return;
        SharedPreferences.Editor ed = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        synchronized (LOCK) {
            ed.putInt(K_MODE, mode);
            ed.putInt(K_END_BEHAVIOR, endBehavior);
            ed.putInt(K_TICK_MS, tickMs);
            ed.putInt(K_PRESET_IDX, presetIdx);
            ed.putFloat(K_SPEED_KMH, targetSpeedKmh);
            ed.putFloat(K_LOOP_RADIUS_M, loopRadiusM);
            ed.putBoolean(K_JITTER, jitter);
            ed.putBoolean(K_CORNER_SLOW, cornerSlowdown);
            ed.putLong(K_START_LAT, Double.doubleToRawLongBits(startLat));
            ed.putLong(K_START_LNG, Double.doubleToRawLongBits(startLng));
            ed.putLong(K_DEST_LAT, Double.doubleToRawLongBits(destLat));
            ed.putLong(K_DEST_LNG, Double.doubleToRawLongBits(destLng));
        }
        ed.apply();
    }

    public static Snapshot snapshot(Context ctx) {
        ensureLoaded(ctx);
        Snapshot s = new Snapshot();
        synchronized (LOCK) {
            s.running = running;
            s.paused = paused;
            s.mode = mode;
            s.endBehavior = endBehavior;
            s.tickMs = tickMs;
            s.presetIdx = presetIdx;
            s.targetSpeedKmh = targetSpeedKmh;
            s.liveSpeedKmh = running ? liveSpeedKmh : 0f;
            s.loopRadiusM = loopRadiusM;
            s.jitter = jitter;
            s.cornerSlowdown = cornerSlowdown;
            s.startLat = startLat;
            s.startLng = startLng;
            s.destLat = destLat;
            s.destLng = destLng;
            s.curLat = curLat;
            s.curLng = curLng;
            s.headingDeg = curHeadingDeg;
            s.routeLoading = routeLoading;
            MockRouteEngine.RouteGeometry g = activeRoute;
            s.routeLengthM = g != null ? g.totalLengthM : 0.0;
            s.routeIsRealRoad = g != null && g.isRealRoad;
            s.routePtsJson = activeRouteJson;
            if (g != null && g.totalLengthM > 1.0) {
                double p = traveledM / g.totalLengthM;
                if (reverseLeg) p = 1.0 - p;
                s.progress = Math.max(0.0, Math.min(1.0, p));
            }
            s.errorMsg = lastError;
        }
        return s;
    }

    public static void setMode(Context ctx, int nextMode) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            mode = Math.max(0, Math.min(2, nextMode));
            traveledM = 0.0;
            reverseLeg = false;
            lastError = null;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void setStart(Context ctx, double lat, double lng) {
        if (!MockRouteEngine.isValidLatLng(lat, lng)) return;
        ensureLoaded(ctx);
        synchronized (LOCK) {
            startLat = lat;
            startLng = lng;
            presetIdx = -1;
            traveledM = 0.0;
            reverseLeg = false;
            if (!running || mode == MockRouteEngine.MODE_PIN) {
                curLat = lat;
                curLng = lng;
            }
            lastError = null;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void setDest(Context ctx, double lat, double lng) {
        if (!MockRouteEngine.isValidLatLng(lat, lng)) return;
        ensureLoaded(ctx);
        synchronized (LOCK) {
            destLat = lat;
            destLng = lng;
            presetIdx = -1;
            traveledM = 0.0;
            reverseLeg = false;
            lastError = null;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void swapEndpoints(Context ctx) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            double tl = startLat, tg = startLng;
            startLat = destLat;
            startLng = destLng;
            destLat = tl;
            destLng = tg;
            presetIdx = -1;
            traveledM = 0.0;
            reverseLeg = false;
            curLat = startLat;
            curLng = startLng;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void applyPreset(Context ctx, int idx) {
        if (idx < 0 || idx >= MockRouteEngine.PRESETS.length) return;
        ensureLoaded(ctx);
        MockRouteEngine.Preset p = MockRouteEngine.PRESETS[idx];
        synchronized (LOCK) {
            presetIdx = idx;
            mode = p.mode;
            startLat = p.startLat;
            startLng = p.startLng;
            destLat = p.destLat;
            destLng = p.destLng;
            targetSpeedKmh = p.defaultSpeedKmh;
            loopRadiusM = p.loopRadiusM;
            traveledM = 0.0;
            reverseLeg = false;
            curLat = startLat;
            curLng = startLng;
            lastError = null;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void setTargetSpeedKmh(Context ctx, float kmh) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            targetSpeedKmh = Math.max(0f, Math.min(250f, kmh));
        }
        savePrefs(ctx);
        notifyListeners();
    }

    public static void setEndBehavior(Context ctx, int behavior) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            endBehavior = Math.max(0, Math.min(2, behavior));
        }
        savePrefs(ctx);
        notifyListeners();
    }

    public static void setLoopRadiusM(Context ctx, float radiusM) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            loopRadiusM = Math.max(250f, Math.min(5000f, radiusM));
            traveledM = 0.0;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
        notifyListeners();
    }

    public static void setTickMs(Context ctx, int ms) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            tickMs = Math.max(250, Math.min(2000, ms));
        }
        savePrefs(ctx);
        notifyListeners();
    }

    public static void setRealism(Context ctx, boolean speedJitter, boolean slowCorners) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            jitter = speedJitter;
            cornerSlowdown = slowCorners;
        }
        savePrefs(ctx);
        notifyListeners();
    }

    /** Teleports immediately to (lat, lng) in Pin mode (or resets Start there). */
    public static void teleportTo(Context ctx, double lat, double lng) {
        if (!MockRouteEngine.isValidLatLng(lat, lng)) return;
        ensureLoaded(ctx);
        synchronized (LOCK) {
            mode = MockRouteEngine.MODE_PIN;
            startLat = lat;
            startLng = lng;
            curLat = lat;
            curLng = lng;
            traveledM = 0.0;
            liveSpeedKmh = 0f;
            presetIdx = -1;
            activeRoute = null;
            activeRouteJson = "[]";
            lastError = null;
        }
        savePrefs(ctx);
        notifyListeners();
    }

    public static boolean isMockLocationAllowed(Context ctx) {
        try {
            AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int modeVal = ops.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.getPackageName());
            return modeVal == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void openDeveloperOptions(Context ctx) {
        try {
            Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            dev.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(dev);
        } catch (Throwable t) {
            try {
                Intent appSettings = new Intent(Settings.ACTION_SETTINGS);
                appSettings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(appSettings);
            } catch (Throwable ignored) {}
        }
    }

    public static void sendServiceAction(Context ctx, String action) {
        ensureLoaded(ctx);
        Intent intent = new Intent(ctx, MockLocationService.class);
        intent.setAction(action);
        if (ACTION_STOP.equals(action) && !running) return;
        if (Build.VERSION.SDK_INT >= 26 && ACTION_START.equals(action)) {
            ctx.startForegroundService(intent);
        } else {
            ctx.startService(intent);
        }
    }

    private static void rebuildRouteAsync(Context ctx, boolean resetProgress) {
        final int seq;
        final int curMode;
        final double sLat, sLng, dLat, dLng;
        final float radius;
        synchronized (LOCK) {
            seq = ++routeSeq;
            curMode = mode;
            sLat = startLat;
            sLng = startLng;
            dLat = destLat;
            dLng = destLng;
            radius = loopRadiusM;
            if (resetProgress) {
                traveledM = 0.0;
                reverseLeg = false;
            }
            if (curMode == MockRouteEngine.MODE_PIN) {
                activeRoute = null;
                activeRouteJson = "[]";
                routeLoading = false;
                curLat = sLat;
                curLng = sLng;
                curHeadingDeg = 0f;
            } else if (curMode == MockRouteEngine.MODE_LOOP) {
                MockRouteEngine.RouteGeometry loop = MockRouteEngine.buildLoopGeometry(sLat, sLng, radius);
                activeRoute = loop;
                activeRouteJson = loop != null ? loop.toCompactJsonArray() : "[]";
                routeLoading = false;
                if (loop != null) {
                    double[] sample = loop.sampleAtDistance(0.0, false);
                    curLat = sample[0];
                    curLng = sample[1];
                    curHeadingDeg = (float) sample[2];
                }
            } else {
                // Immediate fallback line so UI & Start work instantly while BRouter fetches real road geometry
                MockRouteEngine.RouteGeometry fallback = MockRouteEngine.buildDirectPolyline(sLat, sLng, dLat, dLng);
                activeRoute = fallback;
                activeRouteJson = fallback != null ? fallback.toCompactJsonArray() : "[]";
                curLat = sLat;
                curLng = sLng;
                curHeadingDeg = (float) MockRouteEngine.bearingDeg(sLat, sLng, dLat, dLng);
                routeLoading = true;
            }
        }
        notifyListeners();
        if (curMode != MockRouteEngine.MODE_ROAD_P2P) return;

        ROUTE_EXEC.execute(() -> {
            MockRouteEngine.RouteGeometry road = MockRouteEngine.fetchRoadRoute(sLat, sLng, dLat, dLng);
            synchronized (LOCK) {
                if (seq != routeSeq || mode != MockRouteEngine.MODE_ROAD_P2P) return;
                routeLoading = false;
                if (road != null) {
                    double oldLen = activeRoute != null ? activeRoute.totalLengthM : 1.0;
                    double frac = oldLen > 1.0 ? Math.max(0.0, Math.min(1.0, traveledM / oldLen)) : 0.0;
                    activeRoute = road;
                    activeRouteJson = road.toCompactJsonArray();
                    traveledM = frac * road.totalLengthM;
                    double[] sample = road.sampleAtDistance(traveledM, reverseLeg);
                    curLat = sample[0];
                    curLng = sample[1];
                    curHeadingDeg = (float) sample[2];
                }
            }
            notifyListeners();
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureLoaded(this);
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopSpoofingAndSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_PAUSE.equals(action)) {
            synchronized (LOCK) {
                paused = !paused;
                lastStepMs = SystemClock.elapsedRealtime();
            }
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_SPEED_DOWN.equals(action)) {
            synchronized (LOCK) {
                targetSpeedKmh = Math.max(0f, targetSpeedKmh - 10f);
            }
            savePrefs(this);
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_SPEED_UP.equals(action)) {
            synchronized (LOCK) {
                targetSpeedKmh = Math.min(250f, targetSpeedKmh + 10f);
            }
            savePrefs(this);
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_RESTART_ROUTE.equals(action)) {
            synchronized (LOCK) {
                traveledM = 0.0;
                reverseLeg = false;
                paused = false;
                lastStepMs = SystemClock.elapsedRealtime();
            }
            stepAndPushLocation();
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }

        // ACTION_START
        ensureForegroundSafe();
        if (!setupTestProviders()) {
            running = false;
            notifyListeners();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        synchronized (LOCK) {
            running = true;
            paused = false;
            lastError = null;
            lastStepMs = SystemClock.elapsedRealtime();
        }
        acquireWakeLock();
        handler.removeCallbacks(tickTask);
        stepAndPushLocation();
        handler.postDelayed(tickTask, Math.max(250L, tickMs));
        updateNotification(true);
        notifyListeners();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(tickTask);
        teardownTestProviders();
        releaseWakeLock();
        notifyListeners();
        super.onDestroy();
    }

    private void stopSpoofingAndSelf() {
        running = false;
        paused = false;
        liveSpeedKmh = 0f;
        handler.removeCallbacks(tickTask);
        teardownTestProviders();
        releaseWakeLock();
        stopForegroundCompat();
        notifyListeners();
        stopSelf();
    }

    private void ensureForegroundSafe() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW);
                ch.setDescription(getString(R.string.notif_channel_desc));
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Notification notif = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (SecurityException se) {
            synchronized (LOCK) {
                lastError = "Grant Location permission to run Mock GPS in foreground";
            }
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
    }

    private boolean setupTestProviders() {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) {
            synchronized (LOCK) {
                lastError = "LocationManager unavailable on device";
            }
            return false;
        }
        try {
            try { lm.removeTestProvider(LocationManager.GPS_PROVIDER); } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= 31) {
                ProviderProperties props = new ProviderProperties.Builder()
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build();
                lm.addTestProvider(LocationManager.GPS_PROVIDER, props);
            } else {
                lm.addTestProvider(
                        LocationManager.GPS_PROVIDER,
                        false, false, false, false,
                        true, true, true,
                        Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            }
            lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true);
            gpsTestProviderRegistered = true;
        } catch (SecurityException se) {
            synchronized (LOCK) {
                lastError = "Select 'RouteMock GPS' in Developer options \u2192 Select mock location app";
            }
            return false;
        } catch (Throwable t) {
            synchronized (LOCK) {
                lastError = "Could not attach mock GPS provider: " + t.getMessage();
            }
            return false;
        }

        // Best-effort secondary network provider mock so coarse Wi-Fi/cell fixes never hijack FusedLocationProvider
        try {
            try { lm.removeTestProvider(LocationManager.NETWORK_PROVIDER); } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= 31) {
                ProviderProperties nProps = new ProviderProperties.Builder()
                        .setHasNetworkRequirement(true)
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build();
                lm.addTestProvider(LocationManager.NETWORK_PROVIDER, nProps);
            } else {
                lm.addTestProvider(
                        LocationManager.NETWORK_PROVIDER,
                        true, false, true, false,
                        true, true, true,
                        Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            }
            lm.setTestProviderEnabled(LocationManager.NETWORK_PROVIDER, true);
            netTestProviderRegistered = true;
        } catch (Throwable ignored) {
            netTestProviderRegistered = false;
        }
        return true;
    }

    private void teardownTestProviders() {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return;
        if (gpsTestProviderRegistered) {
            try { lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false); } catch (Throwable ignored) {}
            try { lm.removeTestProvider(LocationManager.GPS_PROVIDER); } catch (Throwable ignored) {}
            gpsTestProviderRegistered = false;
        }
        if (netTestProviderRegistered) {
            try { lm.setTestProviderEnabled(LocationManager.NETWORK_PROVIDER, false); } catch (Throwable ignored) {}
            try { lm.removeTestProvider(LocationManager.NETWORK_PROVIDER); } catch (Throwable ignored) {}
            netTestProviderRegistered = false;
        }
    }

    private void stepAndPushLocation() {
        double lat, lng;
        float speedMs, bearingDeg;
        long nowElapsed = SystemClock.elapsedRealtime();

        synchronized (LOCK) {
            long dtMs = Math.max(50L, Math.min(3000L, nowElapsed - lastStepMs));
            lastStepMs = nowElapsed;

            MockRouteEngine.RouteGeometry g = activeRoute;
            if (mode == MockRouteEngine.MODE_PIN || g == null) {
                lat = startLat;
                lng = startLng;
                speedMs = 0f;
                bearingDeg = curHeadingDeg;
                curLat = lat;
                curLng = lng;
                liveSpeedKmh = 0f;
            } else {
                double[] pre = g.sampleAtDistance(traveledM, reverseLeg);
                float cornerFactor = (float) pre[3];
                speedMs = paused
                        ? 0f
                        : MockRouteEngine.computeEffectiveSpeedMs(
                                targetSpeedKmh, cornerFactor, cornerSlowdown, jitter, nowElapsed);

                if (!paused && speedMs > 0.05f) {
                    traveledM += speedMs * (dtMs / 1000.0);
                    if (traveledM >= g.totalLengthM) {
                        if (mode == MockRouteEngine.MODE_LOOP || endBehavior == MockRouteEngine.END_LOOP) {
                            traveledM = traveledM % g.totalLengthM;
                        } else if (endBehavior == MockRouteEngine.END_PING_PONG) {
                            traveledM = traveledM - g.totalLengthM;
                            reverseLeg = !reverseLeg;
                        } else {
                            traveledM = g.totalLengthM;
                            paused = true;
                            speedMs = 0f;
                        }
                    }
                }
                double[] post = g.sampleAtDistance(traveledM, reverseLeg);
                lat = post[0];
                lng = post[1];
                bearingDeg = (float) post[2];
                curLat = lat;
                curLng = lng;
                curHeadingDeg = bearingDeg;
                liveSpeedKmh = speedMs * 3.6f;
            }
        }

        pushProviderLocation(LocationManager.GPS_PROVIDER, lat, lng, speedMs, bearingDeg, 3.2f);
        if (netTestProviderRegistered) {
            pushProviderLocation(LocationManager.NETWORK_PROVIDER, lat, lng, speedMs, bearingDeg, 6.0f);
        }

        long now = SystemClock.elapsedRealtime();
        if (now - lastNotifUpdateMs >= 1000L) {
            updateNotification(false);
        }
        notifyListeners();
    }

    private void pushProviderLocation(String provider, double lat, double lng,
                                      float speedMs, float bearingDeg, float accuracyM) {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return;
        Location loc = new Location(provider);
        loc.setLatitude(lat);
        loc.setLongitude(lng);
        loc.setAccuracy(accuracyM);
        loc.setAltitude(42.0);
        loc.setSpeed(Math.max(0f, speedMs));
        loc.setBearing(((bearingDeg % 360f) + 360f) % 360f);
        loc.setTime(System.currentTimeMillis());
        loc.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        if (Build.VERSION.SDK_INT >= 26) {
            loc.setVerticalAccuracyMeters(4.0f);
            loc.setSpeedAccuracyMetersPerSecond(0.4f);
            loc.setBearingAccuracyDegrees(2.5f);
        }
        try {
            lm.setTestProviderLocation(provider, loc);
        } catch (SecurityException se) {
            synchronized (LOCK) {
                lastError = "Mock permission revoked in Developer options";
            }
            stopSpoofingAndSelf();
        } catch (Throwable ignored) {}
    }

    private void updateNotification(boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastNotifUpdateMs < 950L) return;
        lastNotifUpdateMs = now;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                nm.notify(NOTIF_ID, buildNotification());
            } catch (Throwable ignored) {}
        }
    }

    private Notification buildNotification() {
        Intent openUi = new Intent(this, MainActivity.class);
        openUi.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent contentPi = PendingIntent.getActivity(this, 10, openUi, piFlags);

        String title;
        String text;
        synchronized (LOCK) {
            String modeName = mode == MockRouteEngine.MODE_PIN ? "Pin"
                    : (mode == MockRouteEngine.MODE_LOOP ? "Loop" : "Road");
            if (paused) {
                title = "RouteMock GPS \u00B7 Paused (" + modeName + ")";
            } else if (mode == MockRouteEngine.MODE_PIN) {
                title = "RouteMock GPS \u00B7 Static Pin";
            } else {
                title = String.format(Locale.ROOT, "RouteMock GPS \u00B7 %.0f km/h (%s)", liveSpeedKmh, modeName);
            }
            MockRouteEngine.RouteGeometry g = activeRoute;
            int pct = (g != null && g.totalLengthM > 1.0)
                    ? (int) Math.round(100.0 * (reverseLeg ? (1.0 - traveledM / g.totalLengthM) : (traveledM / g.totalLengthM)))
                    : 0;
            text = String.format(Locale.ROOT, "%.5f, %.5f", curLat, curLng)
                    + (mode != MockRouteEngine.MODE_PIN ? "  \u00B7  " + Math.max(0, Math.min(100, pct)) + "%" : "");
        }

        PendingIntent pausePi = PendingIntent.getService(
                this, 11, new Intent(this, MockLocationService.class).setAction(ACTION_TOGGLE_PAUSE), piFlags);
        PendingIntent slowerPi = PendingIntent.getService(
                this, 12, new Intent(this, MockLocationService.class).setAction(ACTION_SPEED_DOWN), piFlags);
        PendingIntent fasterPi = PendingIntent.getService(
                this, 13, new Intent(this, MockLocationService.class).setAction(ACTION_SPEED_UP), piFlags);
        PendingIntent stopPi = PendingIntent.getService(
                this, 14, new Intent(this, MockLocationService.class).setAction(ACTION_STOP), piFlags);

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        nb.setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(0, paused ? "Resume" : "Pause", pausePi).build())
                .addAction(new Notification.Action.Builder(0, "-10", slowerPi).build())
                .addAction(new Notification.Action.Builder(0, "+10", fasterPi).build())
                .addAction(new Notification.Action.Builder(0, "Stop", stopPi).build());
        return nb.build();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RouteMockGPS::DriveLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }
}
