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
import android.os.Bundle;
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
 * Foreground Service injecting synchronized 1 Hz Android Mock Locations via LocationManager.
 * Emits exact time-to-distance kinematics, smoothed on-road bearings, and GNSS satellite metadata
 * so Google Maps locks seamlessly onto streets and matches target speed accurately.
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
    private static final String K_TICK_MS = "tick_ms_v2";
    private static final String K_END_BEHAVIOR = "end_behavior";
    private static final String K_LOOP_RADIUS_M = "loop_radius_m";
    private static final String K_JITTER = "jitter_v2";
    private static final String K_CORNER_SLOW = "corner_slow_v2";
    private static final String K_SNAP_ROAD = "snap_road_v2";
    private static final String K_PRESET_IDX = "preset_idx";

    public interface StateListener {
        void onMockStateChanged();
    }

    public static final class Snapshot {
        public boolean running;
        public boolean paused;
        public int mode = MockRouteEngine.MODE_ROAD_P2P;
        public int endBehavior = MockRouteEngine.END_LOOP;
        public int tickMs = 1000;
        public int presetIdx = 0;
        public float targetSpeedKmh = 50f;
        public float liveSpeedKmh = 0f;
        public float loopRadiusM = 800f;
        public boolean jitter = false;
        public boolean cornerSlowdown = false;
        public boolean snapToRoad = true;
        public double startLat = 52.52155;
        public double startLng = 13.41670;
        public double destLat = 52.51452;
        public double destLng = 13.35011;
        public double curLat = 52.52155;
        public double curLng = 13.41670;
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
    private static int tickMs = 1000;
    private static int presetIdx = 0;
    private static float targetSpeedKmh = 50f;
    private static float loopRadiusM = 800f;
    private static boolean jitter = false;
    private static boolean cornerSlowdown = false;
    private static boolean snapToRoad = true;
    private static double startLat = 52.52155;
    private static double startLng = 13.41670;
    private static double destLat = 52.51452;
    private static double destLng = 13.35011;

    private static volatile boolean running = false;
    private static volatile boolean paused = false;
    private static volatile boolean reverseLeg = false;
    private static volatile double traveledM = 0.0;
    private static volatile double curLat = 52.52155;
    private static volatile double curLng = 13.41670;
    private static volatile float liveSpeedKmh = 0f;
    private static volatile float curHeadingDeg = 0f;
    private static volatile boolean routeLoading = false;
    private static volatile int routeSeq = 0;
    private static volatile MockRouteEngine.RouteGeometry activeRoute = null;
    private static volatile String activeRouteJson = "[]";
    private static volatile String lastError = null;

    // Monotonic clock anchor for exact displacement / dt == speedMs alignment
    private static long lastTickElapsedNs = 0L;
    private static long lastTickWallMs = 0L;
    private static double prevPushedLat = Double.NaN;
    private static double prevPushedLng = Double.NaN;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private boolean gpsTestProviderRegistered = false;
    private boolean netTestProviderRegistered = false;
    private boolean fusedTestProviderRegistered = false;
    private long nextTickUptimeMs = 0L;
    private long lastNotifUpdateMs = 0L;

    private final Runnable tickTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            stepAndPushLocation();
            int interval;
            synchronized (LOCK) {
                interval = Math.max(250, tickMs);
            }
            nextTickUptimeMs += interval;
            long nowUp = SystemClock.uptimeMillis();
            if (nextTickUptimeMs < nowUp) {
                nextTickUptimeMs = nowUp + interval;
            }
            handler.postAtTime(this, nextTickUptimeMs);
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
            tickMs = sp.getInt(K_TICK_MS, 1000);
            presetIdx = sp.getInt(K_PRESET_IDX, 0);
            targetSpeedKmh = sp.getFloat(K_SPEED_KMH, 50f);
            loopRadiusM = sp.getFloat(K_LOOP_RADIUS_M, 800f);
            jitter = sp.getBoolean(K_JITTER, false);
            cornerSlowdown = sp.getBoolean(K_CORNER_SLOW, false);
            snapToRoad = sp.getBoolean(K_SNAP_ROAD, true);
            startLat = Double.longBitsToDouble(sp.getLong(K_START_LAT, Double.doubleToRawLongBits(52.52155)));
            startLng = Double.longBitsToDouble(sp.getLong(K_START_LNG, Double.doubleToRawLongBits(13.41670)));
            destLat = Double.longBitsToDouble(sp.getLong(K_DEST_LAT, Double.doubleToRawLongBits(52.51452)));
            destLng = Double.longBitsToDouble(sp.getLong(K_DEST_LNG, Double.doubleToRawLongBits(13.35011)));
            if (!MockRouteEngine.isValidLatLng(startLat, startLng)) {
                startLat = 52.52155;
                startLng = 13.41670;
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
            ed.putBoolean(K_SNAP_ROAD, snapToRoad);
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
            s.snapToRoad = snapToRoad;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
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

    public static void setRealism(Context ctx, boolean speedJitter, boolean slowCorners, boolean snapRoad) {
        boolean needRebuild = false;
        ensureLoaded(ctx);
        synchronized (LOCK) {
            jitter = speedJitter;
            cornerSlowdown = slowCorners;
            if (snapToRoad != snapRoad) {
                snapToRoad = snapRoad;
                needRebuild = true;
            }
        }
        savePrefs(ctx);
        if (needRebuild) rebuildRouteAsync(ctx, false);
        notifyListeners();
    }

    public static void forceRebuildRoute(Context ctx) {
        ensureLoaded(ctx);
        rebuildRouteAsync(ctx, true);
    }

    /** Teleports immediately to (lat, lng) in Pin mode (auto-snapped onto road when Snap-to-Road is active). */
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
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
            presetIdx = -1;
            activeRoute = null;
            activeRouteJson = "[]";
            lastError = null;
        }
        savePrefs(ctx);
        rebuildRouteAsync(ctx, true);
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

    private static void rebuildRouteAsync(final Context ctx, boolean resetProgress) {
        final int seq;
        final int curMode;
        final double sLat, sLng, dLat, dLng;
        final float radius;
        final boolean doSnap;
        synchronized (LOCK) {
            seq = ++routeSeq;
            curMode = mode;
            sLat = startLat;
            sLng = startLng;
            dLat = destLat;
            dLng = destLng;
            radius = loopRadiusM;
            doSnap = snapToRoad;
            if (resetProgress) {
                traveledM = 0.0;
                reverseLeg = false;
                prevPushedLat = Double.NaN;
                prevPushedLng = Double.NaN;
            }
            if (curMode == MockRouteEngine.MODE_PIN) {
                activeRoute = null;
                activeRouteJson = "[]";
                curLat = sLat;
                curLng = sLng;
                curHeadingDeg = 0f;
                routeLoading = doSnap;
            } else if (curMode == MockRouteEngine.MODE_LOOP) {
                MockRouteEngine.RouteGeometry fallbackLoop = MockRouteEngine.buildLoopGeometry(sLat, sLng, radius);
                activeRoute = fallbackLoop;
                activeRouteJson = fallbackLoop != null ? fallbackLoop.toCompactJsonArray() : "[]";
                if (fallbackLoop != null) {
                    double[] sample = fallbackLoop.sampleAtDistance(0.0, false);
                    curLat = sample[0];
                    curLng = sample[1];
                    curHeadingDeg = (float) sample[2];
                }
                routeLoading = true;
            } else {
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

        if (curMode == MockRouteEngine.MODE_PIN && !doSnap) return;

        ROUTE_EXEC.execute(() -> {
            if (curMode == MockRouteEngine.MODE_PIN) {
                MockRouteEngine.SnappedPoint snapped = MockRouteEngine.snapToNearestRoad(sLat, sLng);
                synchronized (LOCK) {
                    if (seq != routeSeq || mode != MockRouteEngine.MODE_PIN) return;
                    routeLoading = false;
                    if (snapped != null) {
                        startLat = snapped.lat;
                        startLng = snapped.lng;
                        curLat = snapped.lat;
                        curLng = snapped.lng;
                    }
                }
                savePrefs(ctx);
                notifyListeners();
                return;
            }

            MockRouteEngine.RouteGeometry road = (curMode == MockRouteEngine.MODE_LOOP)
                    ? MockRouteEngine.fetchRoadLoop(sLat, sLng, radius)
                    : MockRouteEngine.fetchRoadRoute(sLat, sLng, dLat, dLng);

            synchronized (LOCK) {
                if (seq != routeSeq || mode != curMode) return;
                routeLoading = false;
                if (road != null) {
                    boolean keepRunningPos = running && !resetProgress;
                    double oldLen = activeRoute != null ? activeRoute.totalLengthM : 1.0;
                    double frac = (running || (!resetProgress && oldLen > 1.0))
                            ? Math.max(0.0, Math.min(1.0, traveledM / Math.max(1.0, oldLen)))
                            : 0.0;
                    activeRoute = road;
                    activeRouteJson = road.toCompactJsonArray();
                    if (doSnap && curMode == MockRouteEngine.MODE_ROAD_P2P) {
                        // Snap P2P endpoints onto real street start/end without drifting Loop center anchor
                        startLat = road.startLat();
                        startLng = road.startLng();
                        destLat = road.endLat();
                        destLng = road.endLng();
                    }
                    traveledM = keepRunningPos || running ? frac * road.totalLengthM : 0.0;
                    double[] sample = road.sampleAtDistance(traveledM, reverseLeg);
                    curLat = sample[0];
                    curLng = sample[1];
                    curHeadingDeg = (float) sample[2];
                    prevPushedLat = Double.NaN;
                    prevPushedLng = Double.NaN;
                }
            }
            if (road != null && doSnap && curMode == MockRouteEngine.MODE_ROAD_P2P) savePrefs(ctx);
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
            if (!running) { stopSelf(); return START_NOT_STICKY; }
            synchronized (LOCK) {
                paused = !paused;
                lastTickElapsedNs = 0L; // Avoid huge dt jump on resume
            }
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_SPEED_DOWN.equals(action)) {
            if (!running) { stopSelf(); return START_NOT_STICKY; }
            synchronized (LOCK) {
                targetSpeedKmh = Math.max(0f, targetSpeedKmh - 10f);
            }
            savePrefs(this);
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_SPEED_UP.equals(action)) {
            if (!running) { stopSelf(); return START_NOT_STICKY; }
            synchronized (LOCK) {
                targetSpeedKmh = Math.min(250f, targetSpeedKmh + 10f);
            }
            savePrefs(this);
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }
        if (ACTION_RESTART_ROUTE.equals(action)) {
            if (!running) { stopSelf(); return START_NOT_STICKY; }
            synchronized (LOCK) {
                traveledM = 0.0;
                reverseLeg = false;
                paused = false;
                lastTickElapsedNs = 0L;
                prevPushedLat = Double.NaN;
                prevPushedLng = Double.NaN;
            }
            stepAndPushLocation();
            updateNotification(true);
            notifyListeners();
            return START_STICKY;
        }

        // ACTION_START
        if (!ensureForegroundSafe()) {
            running = false;
            notifyListeners();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!setupTestProviders()) {
            running = false;
            notifyListeners();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        int interval;
        synchronized (LOCK) {
            running = true;
            paused = false;
            lastError = null;
            lastTickElapsedNs = 0L;
            lastTickWallMs = 0L;
            prevPushedLat = Double.NaN;
            prevPushedLng = Double.NaN;
            interval = Math.max(250, tickMs);
        }
        acquireWakeLock();
        handler.removeCallbacks(tickTask);
        stepAndPushLocation();
        nextTickUptimeMs = SystemClock.uptimeMillis() + interval;
        handler.postAtTime(tickTask, nextTickUptimeMs);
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
        lastTickElapsedNs = 0L;
        handler.removeCallbacks(tickTask);
        teardownTestProviders();
        releaseWakeLock();
        stopForegroundCompat();
        notifyListeners();
        stopSelf();
    }

    private boolean ensureForegroundSafe() {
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
            return true;
        } catch (Throwable t) {
            synchronized (LOCK) {
                lastError = "Grant Location & Notification permissions to run Mock GPS";
            }
            return false;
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
                        .setHasSatelliteRequirement(true)
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_MEDIUM)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build();
                lm.addTestProvider(LocationManager.GPS_PROVIDER, props);
            } else {
                lm.addTestProvider(
                        LocationManager.GPS_PROVIDER,
                        false, true, false, false,
                        true, true, true,
                        Criteria.POWER_MEDIUM, Criteria.ACCURACY_FINE);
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

        // Also override NETWORK_PROVIDER with coarse accuracy (15m, pushed BEFORE GPS at same timestamp)
        // so real cell/Wi-Fi fixes never pull Maps back to actual physical location
        try {
            try { lm.removeTestProvider(LocationManager.NETWORK_PROVIDER); } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= 31) {
                ProviderProperties nProps = new ProviderProperties.Builder()
                        .setHasNetworkRequirement(true)
                        .setHasAltitudeSupport(false)
                        .setHasSpeedSupport(false)
                        .setHasBearingSupport(false)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_COARSE)
                        .build();
                lm.addTestProvider(LocationManager.NETWORK_PROVIDER, nProps);
            } else {
                lm.addTestProvider(
                        LocationManager.NETWORK_PROVIDER,
                        true, false, true, false,
                        false, false, false,
                        Criteria.POWER_LOW, Criteria.ACCURACY_COARSE);
            }
            lm.setTestProviderEnabled(LocationManager.NETWORK_PROVIDER, true);
            netTestProviderRegistered = true;
        } catch (Throwable ignored) {
            netTestProviderRegistered = false;
        }

        // On Android 12+ (API 31+), mirror synchronized GPS fixes to system FUSED_PROVIDER too if permitted
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                try { lm.removeTestProvider(LocationManager.FUSED_PROVIDER); } catch (Throwable ignored) {}
                ProviderProperties fProps = new ProviderProperties.Builder()
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_MEDIUM)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build();
                lm.addTestProvider(LocationManager.FUSED_PROVIDER, fProps);
                lm.setTestProviderEnabled(LocationManager.FUSED_PROVIDER, true);
                fusedTestProviderRegistered = true;
            } catch (Throwable ignored) {
                fusedTestProviderRegistered = false;
            }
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
        if (fusedTestProviderRegistered && Build.VERSION.SDK_INT >= 31) {
            try { lm.setTestProviderEnabled(LocationManager.FUSED_PROVIDER, false); } catch (Throwable ignored) {}
            try { lm.removeTestProvider(LocationManager.FUSED_PROVIDER); } catch (Throwable ignored) {}
            fusedTestProviderRegistered = false;
        }
    }

    private void stepAndPushLocation() {
        double lat, lng;
        float speedMs, bearingDeg;
        // Capture exact monotonic nanosecond & wall clock ONCE so displacement == speedMs * exactDtSec
        final long nowNs = SystemClock.elapsedRealtimeNanos();
        final long sysWallMs = System.currentTimeMillis();

        synchronized (LOCK) {
            long rawDtNs = lastTickElapsedNs > 0L ? Math.max(0L, nowNs - lastTickElapsedNs) : 0L;
            long exactDtNs = Math.min(3_000_000_000L, rawDtNs);
            double exactDtSec = exactDtNs / 1_000_000_000.0;
            if (lastTickElapsedNs == 0L || lastTickWallMs == 0L || rawDtNs > 3_000_000_000L) {
                lastTickWallMs = sysWallMs;
            } else {
                lastTickWallMs += Math.round(rawDtNs / 1_000_000.0);
            }
            lastTickElapsedNs = nowNs;
            final long fixWallMs = lastTickWallMs;

            MockRouteEngine.RouteGeometry g = activeRoute;
            if (mode == MockRouteEngine.MODE_PIN || g == null) {
                lat = startLat;
                lng = startLng;
                speedMs = 0f;
                bearingDeg = curHeadingDeg;
                curLat = lat;
                curLng = lng;
                liveSpeedKmh = 0f;
                prevPushedLat = lat;
                prevPushedLng = lng;
            } else {
                double[] pre = g.sampleAtDistance(traveledM, reverseLeg);
                float cornerFactor = (float) pre[3];
                speedMs = paused
                        ? 0f
                        : MockRouteEngine.computeEffectiveSpeedMs(
                                targetSpeedKmh, cornerFactor, cornerSlowdown, jitter, nowNs / 1_000_000L);

                if (!paused && speedMs > 0.05f && exactDtSec > 0.0) {
                    traveledM += speedMs * exactDtSec;
                    if (traveledM >= g.totalLengthM) {
                        if (mode == MockRouteEngine.MODE_LOOP || endBehavior == MockRouteEngine.END_LOOP) {
                            traveledM = traveledM % g.totalLengthM;
                            prevPushedLat = Double.NaN;
                            prevPushedLng = Double.NaN;
                        } else if (endBehavior == MockRouteEngine.END_PING_PONG) {
                            traveledM = traveledM - g.totalLengthM;
                            reverseLeg = !reverseLeg;
                            prevPushedLat = Double.NaN;
                            prevPushedLng = Double.NaN;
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
                float tangentBearing = (float) post[2];

                // Ensure bearing matches physical motion chord (prev -> cur) while following curved road lanes
                if (!Double.isNaN(prevPushedLat) && exactDtSec > 0.1) {
                    double chordM = MockRouteEngine.haversineM(prevPushedLat, prevPushedLng, lat, lng);
                    if (chordM >= 2.0) {
                        double chordBearing = MockRouteEngine.bearingDeg(prevPushedLat, prevPushedLng, lat, lng);
                        double diff = MockRouteEngine.angleDiffDeg(chordBearing, tangentBearing);
                        bearingDeg = (float) ((chordBearing + diff * 0.30 + 360.0) % 360.0);
                    } else {
                        bearingDeg = tangentBearing;
                    }
                } else {
                    bearingDeg = tangentBearing;
                }

                prevPushedLat = lat;
                prevPushedLng = lng;
                curLat = lat;
                curLng = lng;
                curHeadingDeg = bearingDeg;
                liveSpeedKmh = speedMs * 3.6f;
            }

            pushSynchronizedLocations(lat, lng, speedMs, bearingDeg, fixWallMs, nowNs);
        }

        long now = SystemClock.elapsedRealtime();
        if (running && now - lastNotifUpdateMs >= 1000L) {
            updateNotification(false);
        }
        notifyListeners();
    }

    private void pushSynchronizedLocations(double lat, double lng, float speedMs, float bearingDeg,
                                           long wallMs, long elapsedNs) {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return;

        float cleanBearing = ((bearingDeg % 360f) + 360f) % 360f;
        float cleanSpeed = Math.max(0f, speedMs);
        Bundle extras = new Bundle(1);
        extras.putInt("satellites", 12);

        // Push coarse network fix FIRST (no speed/bearing, 15m accuracy) at same timestamp so GPS wins speed/lane
        if (netTestProviderRegistered) {
            try {
                Location netLoc = new Location(LocationManager.NETWORK_PROVIDER);
                netLoc.setLatitude(lat);
                netLoc.setLongitude(lng);
                netLoc.setAccuracy(15.0f);
                netLoc.setTime(wallMs);
                netLoc.setElapsedRealtimeNanos(elapsedNs);
                lm.setTestProviderLocation(LocationManager.NETWORK_PROVIDER, netLoc);
            } catch (Throwable ignored) {}
        }

        Location gpsLoc = new Location(LocationManager.GPS_PROVIDER);
        gpsLoc.setLatitude(lat);
        gpsLoc.setLongitude(lng);
        gpsLoc.setAccuracy(2.5f);
        gpsLoc.setAltitude(45.0);
        gpsLoc.setSpeed(cleanSpeed);
        gpsLoc.setBearing(cleanBearing);
        gpsLoc.setTime(wallMs);
        gpsLoc.setElapsedRealtimeNanos(elapsedNs);
        gpsLoc.setExtras(extras);
        if (Build.VERSION.SDK_INT >= 26) {
            gpsLoc.setVerticalAccuracyMeters(3.0f);
            gpsLoc.setSpeedAccuracyMetersPerSecond(0.1f);
            gpsLoc.setBearingAccuracyDegrees(1.5f);
        }

        try {
            lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, gpsLoc);
        } catch (SecurityException se) {
            lastError = "Mock permission revoked in Developer options";
            stopSpoofingAndSelf();
            return;
        } catch (Throwable ignored) {}

        if (fusedTestProviderRegistered && Build.VERSION.SDK_INT >= 31) {
            try {
                Location fusedLoc = new Location(gpsLoc);
                fusedLoc.setProvider(LocationManager.FUSED_PROVIDER);
                lm.setTestProviderLocation(LocationManager.FUSED_PROVIDER, fusedLoc);
            } catch (Throwable ignored) {}
        }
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
                .addAction(new Notification.Action.Builder(R.drawable.ic_notif, paused ? "Resume" : "Pause", pausePi).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_notif, "-10", slowerPi).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_notif, "+10", fasterPi).build())
                .addAction(new Notification.Action.Builder(R.drawable.ic_notif, "Stop", stopPi).build());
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
