package org.ungoogled.mockgps;

import java.util.List;

/**
 * JVM unit tests verifying MockRouteEngine OSRM/BRouter routing parsers, nearest-road snapping,
 * vertex deduplication, smoothed tangent bearings, loop geometry, and exact speed kinematics.
 */
public final class MockRouteEngineTest {
    public static void main(String[] args) {
        testDirectAndLoopGeometry();
        testOsrmAndBRouterParsersAndVertexDeduplication();
        testOsrmNearestSnapParser();
        testPhotonSearchParser();
        testCoordinateInputAndSpeedKinematics();
        System.out.println("MockRouteEngineTest: ALL PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("MockRouteEngineTest FAIL: " + msg);
    }

    private static void checkApprox(double exp, double act, double tol, String msg) {
        if (Double.isNaN(act) || Math.abs(exp - act) > tol) {
            throw new AssertionError("MockRouteEngineTest FAIL: " + msg + " expected=" + exp + " got=" + act);
        }
    }

    private static void testDirectAndLoopGeometry() {
        MockRouteEngine.RouteGeometry direct = MockRouteEngine.buildDirectPolyline(
                52.5200, 13.4000, 52.5300, 13.4000);
        check(direct != null, "direct polyline non-null");
        checkApprox(1112.0, direct.totalLengthM, 15.0, "northbound 0.01 deg ~ 1112m");
        double[] mid = direct.sampleAtDistance(direct.totalLengthM * 0.5, false);
        checkApprox(52.5250, mid[0], 0.0005, "midpoint lat");
        checkApprox(0.0, mid[2], 1.5, "northbound bearing ~ 0 deg");
        checkApprox(0.0, mid[3], 0.05, "straight road has 0 corner factor");

        double[] rev = direct.sampleAtDistance(0.0, true);
        checkApprox(52.5300, rev[0], 0.0005, "reverse leg starts at destination");
        checkApprox(180.0, rev[2], 1.5, "reverse leg heads south ~ 180 deg");

        MockRouteEngine.RouteGeometry loop = MockRouteEngine.buildLoopGeometry(52.52192, 13.41321, 800f);
        check(loop != null && loop.closedLoop, "loop geometry built");
        check(loop.totalLengthM > 4000.0 && loop.totalLengthM < 6500.0, "800m loop perimeter reasonable");
        String json = loop.toCompactJsonArray();
        check(json.startsWith("[[") && json.endsWith("]]"), "compact JSON array format valid");
    }

    private static void testOsrmAndBRouterParsersAndVertexDeduplication() {
        // OSRM often starts with duplicate coordinates [13.4000,52.5200],[13.4000,52.5200] — deduplication must clean them!
        String osrmJson = "{\"code\":\"Ok\",\"routes\":[{\"distance\":1200.5,\"geometry\":{\"type\":\"LineString\","
                + "\"coordinates\":[[13.4000,52.5200],[13.4000,52.5200],[13.400001,52.520001],[13.4000,52.5250],[13.4100,52.5250]]}}]}";
        MockRouteEngine.RouteGeometry osrm = MockRouteEngine.parseOsrmRouteJson(osrmJson, false);
        check(osrm != null && osrm.isRealRoad, "OSRM route parsed as real road");
        check(osrm.pointCount() == 3, "duplicate/micro-step vertices deduplicated cleanly (got " + osrm.pointCount() + ")");
        double[] turnSample = osrm.sampleAtDistance(510.0, false);
        check(turnSample[3] > 0.5, "90-degree turn ahead triggers cornerFactor > 0.5 (got " + turnSample[3] + ")");

        String brJson = "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\","
                + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[13.4000,52.5200],[13.4000,52.5250],[13.4100,52.5250]]}}]}";
        MockRouteEngine.RouteGeometry br = MockRouteEngine.parseBRouterGeoJson(brJson, true);
        check(br != null && br.isRealRoad && br.closedLoop, "BRouter GeoJSON parsed with closedLoop flag");
        check(br.totalLengthM > 1100.0, "L-route total length > 1100m");
    }

    private static void testOsrmNearestSnapParser() {
        String snapJson = "{\"code\":\"Ok\",\"waypoints\":[{\"location\":[13.41373,52.522937],\"name\":\"Alexanderstra\\u00DFe\",\"distance\":118.5}]}";
        MockRouteEngine.SnappedPoint sp = MockRouteEngine.parseOsrmNearestJson(snapJson);
        check(sp != null, "OSRM nearest snap parsed");
        checkApprox(52.522937, sp.lat, 1e-5, "snapped road lat");
        checkApprox(13.41373, sp.lng, 1e-5, "snapped road lng");
        check("Alexanderstra\u00DFe".equals(sp.roadName), "snapped road name");
    }

    private static void testPhotonSearchParser() {
        String json = "{\"type\":\"FeatureCollection\",\"features\":["
                + "{\"geometry\":{\"coordinates\":[13.40495,52.52001]},"
                + "\"properties\":{\"name\":\"Alexanderplatz\",\"city\":\"Berlin\",\"country\":\"Germany\"}},"
                + "{\"geometry\":{\"coordinates\":[11.57612,48.13715]},"
                + "\"properties\":{\"street\":\"Marienplatz\",\"housenumber\":\"1\",\"city\":\"Munich\",\"country\":\"Germany\"}}"
                + "]}";
        List<MockRouteEngine.SearchPlace> places = MockRouteEngine.parsePhotonResults(json);
        check(places.size() == 2, "parsed 2 Photon places");
        check("Alexanderplatz".equals(places.get(0).label), "first place label");
        checkApprox(52.52001, places.get(0).lat, 1e-4, "first place lat");
        check(places.get(1).label.contains("Marienplatz"), "second place street fallback label");
    }

    private static void testCoordinateInputAndSpeedKinematics() {
        double[] parsed = MockRouteEngine.parseLatLngInput(" 52.52192, 13.41321 ");
        check(parsed != null, "coordinate string parsed");
        checkApprox(52.52192, parsed[0], 1e-5, "parsed lat");
        check(MockRouteEngine.parseLatLngInput("Berlin Alexanderplatz") == null, "non-coord query returns null");

        // Exact speed when cornerSlowdown=false and jitter=false (default cruise control)
        float exactMs = MockRouteEngine.computeEffectiveSpeedMs(80f, 1.0f, false, false, 1234L);
        checkApprox(80f / 3.6f, exactMs, 0.001f, "exact speed honors 80 km/h regardless of corner when realism off");

        float steadyMs = MockRouteEngine.computeEffectiveSpeedMs(72f, 0f, true, false, 0L);
        checkApprox(20.0f, steadyMs, 0.05f, "72 km/h == 20 m/s");
        float cornerMs = MockRouteEngine.computeEffectiveSpeedMs(72f, 1.0f, true, false, 0L);
        check(cornerMs < steadyMs * 0.70f, "corner slowdown reduces speed at sharp bend when enabled");
    }
}
