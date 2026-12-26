package org.ungoogled.mockgps;

import java.util.List;

/**
 * JVM unit tests verifying MockRouteEngine kinematics, route interpolation,
 * corner slowdown, BRouter GeoJSON parsing, loop geometry, and Photon geocoding parser.
 */
public final class MockRouteEngineTest {
    public static void main(String[] args) {
        testDirectAndLoopGeometry();
        testBRouterGeoJsonParser();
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

    private static void testBRouterGeoJsonParser() {
        String geoJson = "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\","
                + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[13.4000,52.5200],[13.4000,52.5250],[13.4100,52.5250]]}}]}";
        MockRouteEngine.RouteGeometry g = MockRouteEngine.parseBRouterGeoJson(geoJson);
        check(g != null && g.isRealRoad, "BRouter GeoJSON parsed as real road");
        check(g.totalLengthM > 1100.0, "L-route total length > 1100m");
        // Sample right before the 90-degree turn (at ~530m along 556m leg): cornerFactor > 0.5!
        double[] nearTurn = g.sampleAtDistance(530.0, false);
        check(nearTurn[3] > 0.5, "90-degree turn ahead triggers cornerFactor > 0.5 (got " + nearTurn[3] + ")");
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

        float steadyMs = MockRouteEngine.computeEffectiveSpeedMs(72f, 0f, true, false, 0L);
        checkApprox(20.0f, steadyMs, 0.05f, "72 km/h == 20 m/s");
        float cornerMs = MockRouteEngine.computeEffectiveSpeedMs(72f, 1.0f, true, false, 0L);
        check(cornerMs < steadyMs * 0.65f, "corner slowdown reduces speed at sharp bend");
    }
}
