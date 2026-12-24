package org.ungoogled.ui;

import android.location.Location;
import android.media.AudioTrack;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * End-to-end lifecycle tests verifying the public-transport (Transit) non-latching suppression
 * contract and SavedOnMap browse pin persistence across Transit -> Browse -> Driving transitions.
 */
final class TransitAndNavLifecycleTest {
    private TransitAndNavLifecycleTest() {}

    static void runAll() throws Exception {
        testTransitSessionSuppressesAlertsWithoutKillingBrowsePins();
        testLiveDrivingHeartbeatOverridesStaleNonDrivingSignal();
        testDirectionsRecordNullOutsideNavResetsRouteState();
    }

    private static void testTransitSessionSuppressesAlertsWithoutKillingBrowsePins() {
        TestHarness.resetAllState();
        TestHarness.ensureApp();
        MobileSpeedCameras.ON = true;
        MobileSpeedCameras.MAP = true;
        MobileSpeedCameras.NAV = true;

        // Register a mock PersonalPlaceLabelGenerator and turn it ON
        Object generator = new Object();
        SavedOnMap.registerGenerator(generator);
        SavedOnMap.shown(generator, true);

        // Seed Blitzer cache with a trap 400m ahead along heading 0 deg
        MobileSpeedCameras.MobileCamera camAhead = TestHarness.makeCam(
                "blz:transit_check", 52.5236, 13.4050,
                MobileSpeedCameras.KIND_MOBILE_SPEED, "50 km/h", 50, "Torstr.", 4);
        BlitzerApiClient.cached = Collections.singletonList(camAhead);
        MapsCameraBridge.lastLiveCamLat = 52.5200;
        MapsCameraBridge.lastLiveCamLng = 13.4050;

        // 1. Pre-navigation browse mode: pins present via SavedOnMap.withLocal()
        List<?> browseItems = (List<?>) SavedOnMap.withLocal(generator, Arrays.asList("maps:saved_home"));
        TestHarness.assertTrue(browseItems.size() >= 2,
                "browse mode should include Maps personal place + mobile camera pin (got " + browseItems.size() + ")");

        // 2. Enter Public Transport (Transit) navigation
        Location loc = TestHarness.makeLocation(52.5200, 13.4050, 12.0f, 0f);
        MobileSpeedCameras.lastLocation = loc;
        MobileSpeedCameras.currentHeading = 0f;
        MobileSpeedCameras.currentSpeedMs = 12.0f;
        MobileSpeedCameras.applyNavigatingState(true);
        Looper.drainMainLooper();

        // Maps asks to hide personal places on route -> SavedOnMap.visible(gen, false) MUST return true
        // (keeps generator alive) and NOT get killed by Transit mode!
        boolean keepGen = SavedOnMap.visible(generator, false);
        TestHarness.assertTrue(keepGen,
                "SavedOnMap.visible(gen, false) must ALWAYS return true while trap layer is active");
        TestHarness.assertTrue(SavedOnMap.isRouteDrawn(), "routeOnly should record active route");

        // Trigger Transit/non-driving signal (no live driving heartbeat received)
        Steer.onLiveDrivingStyle(false);
        Looper.drainMainLooper();
        TestHarness.assertTrue(Steer.isNonDrivingNavSuppressed(),
                "Transit navigation without live driving heartbeat must suppress active alerts");

        // Even while suppressed in Transit nav, warning evaluation must NOT alert or chime
        MobileSpeedCameras.evaluateNavigationWarning(loc, 12.0f, 0f);
        TestHarness.assertNull(MobileSpeedCameras.activeWarnCam, "Transit must suppress activeWarnCam");
        TestHarness.assertEquals(0, AudioTrack.getTestPlayCount(), "Transit must suppress chimes");
        TestHarness.assertEquals(0, MobileSpeedCameras.navVisibleRoadMarkers(10, false).size(),
                "Transit must suppress nav road markers");

        // Still verify SavedOnMap.visible(gen, false) continues returning true (never disables generator!)
        TestHarness.assertTrue(SavedOnMap.visible(generator, false),
                "SavedOnMap.visible(gen, false) must stay true during Transit so browse pins recover");

        // 3. Exit Public Transport navigation back to main browse map
        MobileSpeedCameras.applyNavigatingState(false);
        SavedOnMap.visible(generator, true);
        SavedOnMap.visible(null, true);
        Looper.drainMainLooper();

        TestHarness.assertFalse(Steer.isNonDrivingNavSuppressed(),
                "Steer.isNonDrivingNavSuppressed() must fail open after exiting Transit nav");
        TestHarness.assertFalse(SavedOnMap.isRouteDrawn(),
                "SavedOnMap routeOnly must be cleared on exit from Transit nav");
        TestHarness.assertFalse(SavedOnMap.needsEnable(generator),
                "generator must remain enabled after Transit nav");

        // Main browse pins MUST still be rendered!
        MobileSpeedCameras.invalidateMemoizedLists();
        List<?> afterTransitItems = (List<?>) SavedOnMap.withLocal(generator, Arrays.asList("maps:saved_home"));
        TestHarness.assertTrue(afterTransitItems.size() >= 2,
                "after Transit nav ends, browse map speed trap pins must remain visible permanently");
    }

    private static void testLiveDrivingHeartbeatOverridesStaleNonDrivingSignal() throws Exception {
        TestHarness.resetAllState();
        TestHarness.ensureApp();
        MobileSpeedCameras.ON = true;
        MobileSpeedCameras.MAP = true;
        MobileSpeedCameras.NAV = true;

        MobileSpeedCameras.MobileCamera camAhead = TestHarness.makeCam(
                "blz:drive1", 52.5236, 13.4050,
                MobileSpeedCameras.KIND_MOBILE_SPEED, "60 km/h", 60, "Karl-Liebknecht-Str.", 3);
        BlitzerApiClient.cached = Collections.singletonList(camAhead);

        Location loc = TestHarness.makeLocation(52.5200, 13.4050, 15.0f, 0f);
        MobileSpeedCameras.lastLocation = loc;
        MobileSpeedCameras.currentHeading = 0f;
        MobileSpeedCameras.currentSpeedMs = 15.0f;

        // First run a prior Transit nav session and exit
        MobileSpeedCameras.applyNavigatingState(true);
        Steer.onLiveDrivingStyle(false);
        TestHarness.assertTrue(Steer.isNonDrivingNavSuppressed(), "first Transit session suppressed");
        MobileSpeedCameras.applyNavigatingState(false);

        // Start a fresh Driving navigation session 2 seconds later
        SystemClock.advanceTestMs(2_000L);
        MobileSpeedCameras.applyNavigatingState(true);
        TestHarness.assertFalse(Steer.isNonDrivingNavSuppressed(),
                "fresh Driving session must NOT inherit suppression from previous Transit session");

        // Even if a transient non-driving UI style signal arrives, a live driving speedometer /
        // PowerSaving signal immediately overrides suppression cleanly!
        Steer.onLiveDrivingStyle(false);
        TestHarness.assertTrue(Steer.isNonDrivingNavSuppressed(), "transient non-driving signal suppresses");
        Steer.onLiveSpeedometer();
        TestHarness.assertFalse(Steer.isNonDrivingNavSuppressed(),
                "live speedometer signal must clear non-driving suppression immediately");

        // Driving alerts & chime now fire normally!
        double[] route = new double[]{52.5190, 13.4050, 52.5270, 13.4050};
        MobileSpeedCameras.onDirectionsRoutes(Collections.singletonList(route), true);
        MobileSpeedCameras.evaluateNavigationWarning(loc, 15.0f, 0f);
        TestHarness.assertNotNull(MobileSpeedCameras.activeWarnCam, "Driving nav must arm activeWarnCam");
        TestHarness.assertEquals("blz:drive1", MobileSpeedCameras.activeWarnCam.id, "expected camera ahead");
        TestHarness.assertTrue(TestHarness.waitUntilAudioCountAtLeast(1, 1_500L),
                "Driving nav after prior Transit must play chime normally");
    }

    private static void testDirectionsRecordNullOutsideNavResetsRouteState() {
        TestHarness.resetAllState();
        TestHarness.ensureApp();
        Object gen = new Object();
        SavedOnMap.registerGenerator(gen);
        SavedOnMap.visible(gen, false);
        TestHarness.assertTrue(SavedOnMap.isRouteDrawn(), "route preview active");

        // Closing directions screen outside nav (record = null) clears route state and suppression hints
        Steer.navNonDrivingHint = true;
        Steer.directionsMode = 3;
        Steer.onDirectionsRecord(new Object(), null);
        Looper.drainMainLooper();

        TestHarness.assertEquals(-1, Steer.directionsMode, "directionsMode reset to -1");
        TestHarness.assertFalse(Steer.navNonDrivingHint, "navNonDrivingHint cleared");
        TestHarness.assertFalse(SavedOnMap.isRouteDrawn(), "routeOnly cleared on null record");
    }
}
