package org.ungoogled.mockgps;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java road router (OSRM primary + BRouter fallback), nearest-road snapper,
 * kinematics engine, and Photon geocoding client powering {@link MockLocationService}.
 */
public final class MockRouteEngine {
    public static final int MODE_ROAD_P2P = 0;
    public static final int MODE_LOOP = 1;
    public static final int MODE_PIN = 2;

    public static final int END_LOOP = 0;
    public static final int END_PING_PONG = 1;
    public static final int END_STOP = 2;

    private static final double EARTH_RADIUS_M = 6_371_000.0;
    private static final double MIN_VERTEX_STEP_M = 2.5;

    public static final class Preset {
        public final String title;
        public final int mode;
        public final double startLat;
        public final double startLng;
        public final double destLat;
        public final double destLng;
        public final float defaultSpeedKmh;
        public final float loopRadiusM;

        Preset(String title, int mode, double sLat, double sLng, double dLat, double dLng, float speedKmh, float radiusM) {
            this.title = title;
            this.mode = mode;
            this.startLat = sLat;
            this.startLng = sLng;
            this.destLat = dLat;
            this.destLng = dLng;
            this.defaultSpeedKmh = speedKmh;
            this.loopRadiusM = radiusM;
        }
    }

    public static final Preset[] PRESETS = {
            new Preset("Berlin Mitte (Alexanderstr. \u2192 Siegess\u00E4ule)", MODE_ROAD_P2P,
                    52.52155, 13.41670, 52.51452, 13.35011, 50f, 800f),
            new Preset("Berlin A100 Freeway (8.5 km)", MODE_ROAD_P2P,
                    52.46785, 13.43835, 52.50150, 13.28550, 100f, 1500f),
            new Preset("Munich Mittlerer Ring (6.5 km)", MODE_ROAD_P2P,
                    48.11600, 11.53100, 48.16350, 11.58400, 60f, 1000f),
            new Preset("Hamburg Elbbr\u00FCcken \u2192 Altona", MODE_ROAD_P2P,
                    53.53350, 10.02300, 53.55150, 9.93550, 50f, 900f),
            new Preset("Berlin Mitte Real Road Loop", MODE_LOOP,
                    52.52155, 13.41670, 52.52155, 13.41670, 50f, 800f)
    };

    public static final class SearchPlace {
        public final String label;
        public final String subtitle;
        public final double lat;
        public final double lng;

        public SearchPlace(String label, String subtitle, double lat, double lng) {
            this.label = label;
            this.subtitle = subtitle;
            this.lat = lat;
            this.lng = lng;
        }
    }

    public static final class SnappedPoint {
        public final double lat;
        public final double lng;
        public final String roadName;
        public final double offsetM;

        public SnappedPoint(double lat, double lng, String roadName, double offsetM) {
            this.lat = lat;
            this.lng = lng;
            this.roadName = roadName != null ? roadName : "";
            this.offsetM = offsetM;
        }
    }

    public static final class RouteGeometry {
        public final double[] latLngs; // deduplicated [lat0, lng0, lat1, lng1, ...]
        public final double[] cumDistM;
        public final double totalLengthM;
        public final boolean closedLoop;
        public final boolean isRealRoad;

        private RouteGeometry(double[] latLngs, double[] cumDistM, double totalLengthM,
                              boolean closedLoop, boolean isRealRoad) {
            this.latLngs = latLngs;
            this.cumDistM = cumDistM;
            this.totalLengthM = totalLengthM;
            this.closedLoop = closedLoop;
            this.isRealRoad = isRealRoad;
        }

        public int pointCount() {
            return latLngs.length / 2;
        }

        public double startLat() { return latLngs[0]; }
        public double startLng() { return latLngs[1]; }
        public double endLat() { return latLngs[latLngs.length - 2]; }
        public double endLng() { return latLngs[latLngs.length - 1]; }

        public static RouteGeometry fromLatLngs(double[] rawLatLngs, boolean closedLoop, boolean isRealRoad) {
            if (rawLatLngs == null || rawLatLngs.length < 4) return null;
            int rawN = rawLatLngs.length / 2;
            // Deduplicate zero/near-zero segments (< 2.5m) so OSRM duplicate points never scramble bearings
            double[] dedup = new double[rawN * 2];
            int count = 0;
            dedup[0] = rawLatLngs[0];
            dedup[1] = rawLatLngs[1];
            count = 1;
            for (int i = 1; i < rawN; i++) {
                double lat = rawLatLngs[i * 2];
                double lng = rawLatLngs[i * 2 + 1];
                boolean isLast = (i == rawN - 1);
                double prevLat = dedup[(count - 1) * 2];
                double prevLng = dedup[(count - 1) * 2 + 1];
                double segM = haversineM(prevLat, prevLng, lat, lng);
                if (segM >= MIN_VERTEX_STEP_M || (isLast && segM >= 0.3)) {
                    dedup[count * 2] = lat;
                    dedup[count * 2 + 1] = lng;
                    count++;
                }
            }
            if (count < 2) return null;
            double[] clean = new double[count * 2];
            System.arraycopy(dedup, 0, clean, 0, clean.length);

            double[] cum = new double[count];
            cum[0] = 0.0;
            double acc = 0.0;
            for (int i = 1; i < count; i++) {
                acc += haversineM(clean[(i - 1) * 2], clean[(i - 1) * 2 + 1], clean[i * 2], clean[i * 2 + 1]);
                cum[i] = acc;
            }
            if (acc < 1.0) return null;
            return new RouteGeometry(clean, cum, acc, closedLoop, isRealRoad);
        }

        private double[] rawInterpolate(double d) {
            int n = pointCount();
            double clamped = Math.max(0.0, Math.min(totalLengthM, d));
            int lo = 0;
            int hi = n - 2;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (cumDistM[mid] <= clamped) lo = mid;
                else hi = mid - 1;
            }
            int i = Math.max(0, Math.min(n - 2, lo));
            double segStart = cumDistM[i];
            double segEnd = cumDistM[i + 1];
            double segLen = Math.max(1e-6, segEnd - segStart);
            double f = Math.max(0.0, Math.min(1.0, (clamped - segStart) / segLen));
            double aLat = latLngs[i * 2];
            double aLng = latLngs[i * 2 + 1];
            double bLat = latLngs[(i + 1) * 2];
            double bLng = latLngs[(i + 1) * 2 + 1];
            return new double[]{aLat + (bLat - aLat) * f, aLng + (bLng - aLng) * f, i};
        }

        /**
         * Samples position, smoothed forward road tangent heading, and sharp-corner factor [0..1].
         * @return {lat, lng, headingDeg, cornerFactor}
         */
        public double[] sampleAtDistance(double distanceM, boolean reverse) {
            double rawD = Math.max(0.0, Math.min(totalLengthM, distanceM));
            if (reverse) rawD = totalLengthM - rawD;

            double[] pos = rawInterpolate(rawD);
            double lat = pos[0];
            double lng = pos[1];

            // Compute smooth tangent heading looking 15m ahead along road (avoids micro-segment jitter)
            double lookM = Math.min(18.0, totalLengthM * 0.25);
            double dLead = reverse ? Math.max(0.0, rawD - lookM) : Math.min(totalLengthM, rawD + lookM);
            double dTrail = reverse ? Math.min(totalLengthM, rawD + Math.min(8.0, lookM)) : Math.max(0.0, rawD - Math.min(8.0, lookM));
            double[] pA = rawInterpolate(dTrail);
            double[] pB = rawInterpolate(dLead);
            double heading;
            if (haversineM(pA[0], pA[1], pB[0], pB[1]) >= 1.0) {
                heading = bearingDeg(pA[0], pA[1], pB[0], pB[1]);
            } else {
                int i = (int) pos[2];
                double aLat = latLngs[i * 2], aLng = latLngs[i * 2 + 1];
                double bLat = latLngs[(i + 1) * 2], bLng = latLngs[(i + 1) * 2 + 1];
                heading = reverse ? bearingDeg(bLat, bLng, aLat, aLng) : bearingDeg(aLat, aLng, bLat, bLng);
            }

            // Look ahead ~45m along travel direction for optional corner slowdown mode
            double aheadDist = reverse ? Math.max(0.0, rawD - 45.0) : Math.min(totalLengthM, rawD + 45.0);
            double cornerFactor = 0.0;
            if (Math.abs(aheadDist - rawD) > 8.0) {
                double d2 = reverse ? Math.max(0.0, aheadDist - 14.0) : Math.min(totalLengthM, aheadDist + 14.0);
                double[] q1 = rawInterpolate(aheadDist);
                double[] q2 = rawInterpolate(d2);
                if (haversineM(q1[0], q1[1], q2[0], q2[1]) >= 1.0) {
                    double aheadHeading = bearingDeg(q1[0], q1[1], q2[0], q2[1]);
                    double turnDeg = Math.abs(angleDiffDeg(heading, aheadHeading));
                    if (turnDeg > 25.0) {
                        cornerFactor = Math.min(1.0, (turnDeg - 25.0) / 65.0);
                    }
                }
            }
            return new double[]{lat, lng, heading, cornerFactor};
        }

        public String toCompactJsonArray() {
            StringBuilder sb = new StringBuilder(latLngs.length * 10);
            sb.append('[');
            int n = pointCount();
            int step = Math.max(1, n / 750);
            boolean first = true;
            for (int i = 0; i < n; i += step) {
                if (!first) sb.append(',');
                first = false;
                sb.append('[').append(String.format(Locale.ROOT, "%.5f", latLngs[i * 2]))
                  .append(',').append(String.format(Locale.ROOT, "%.5f", latLngs[i * 2 + 1])).append(']');
            }
            if ((n - 1) % step != 0) {
                sb.append(",[").append(String.format(Locale.ROOT, "%.5f", latLngs[(n - 1) * 2]))
                  .append(',').append(String.format(Locale.ROOT, "%.5f", latLngs[(n - 1) * 2 + 1])).append(']');
            }
            sb.append(']');
            return sb.toString();
        }
    }

    private MockRouteEngine() {}

    public static boolean isValidLatLng(double lat, double lng) {
        if (Double.isNaN(lat) || Double.isNaN(lng) || Double.isInfinite(lat) || Double.isInfinite(lng)) {
            return false;
        }
        if (Math.abs(lat) < 1e-6 && Math.abs(lng) < 1e-6) return false;
        return lat >= -85.05 && lat <= 85.05 && lng >= -180.0 && lng <= 180.0;
    }

    public static double haversineM(double lat1, double lng1, double lat2, double lng2) {
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double dLat = rLat2 - rLat1;
        double dLng = Math.toRadians(lng2 - lng1);
        double sinLat = Math.sin(dLat * 0.5);
        double sinLng = Math.sin(dLng * 0.5);
        double a = sinLat * sinLat + Math.cos(rLat1) * Math.cos(rLat2) * sinLng * sinLng;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_M * c;
    }

    public static double bearingDeg(double lat1, double lng1, double lat2, double lng2) {
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double dLng = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLng) * Math.cos(rLat2);
        double x = Math.cos(rLat1) * Math.sin(rLat2) - Math.sin(rLat1) * Math.cos(rLat2) * Math.cos(dLng);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360.0) % 360.0;
    }

    public static double angleDiffDeg(double a, double b) {
        return ((b - a + 540.0) % 360.0) - 180.0;
    }

    /** Offline fallback geometric loop when no internet connection is available. */
    public static RouteGeometry buildLoopGeometry(double centerLat, double centerLng, float radiusM) {
        double r = Math.max(250.0, Math.min(8000.0, radiusM));
        double latPerM = 1.0 / 111_132.0;
        double cosLat = Math.max(0.2, Math.cos(Math.toRadians(centerLat)));
        double lngPerM = 1.0 / (111_320.0 * cosLat);
        int steps = 48;
        double[] pts = new double[(steps + 1) * 2];
        for (int i = 0; i <= steps; i++) {
            double theta = (2.0 * Math.PI * i) / steps;
            double northM = Math.sin(theta) * r * 0.85;
            double eastM = Math.cos(theta) * r * 1.15;
            pts[i * 2] = centerLat + northM * latPerM;
            pts[i * 2 + 1] = centerLng + eastM * lngPerM;
        }
        return RouteGeometry.fromLatLngs(pts, true, false);
    }

    /** Offline fallback straight polyline between Start and Destination. */
    public static RouteGeometry buildDirectPolyline(double sLat, double sLng, double dLat, double dLng) {
        double dist = haversineM(sLat, sLng, dLat, dLng);
        if (dist < 5.0) return buildLoopGeometry(sLat, sLng, 400f);
        int segs = Math.max(8, Math.min(80, (int) Math.ceil(dist / 120.0)));
        double[] pts = new double[(segs + 1) * 2];
        for (int i = 0; i <= segs; i++) {
            double t = (double) i / segs;
            pts[i * 2] = sLat + (dLat - sLat) * t;
            pts[i * 2 + 1] = sLng + (dLng - sLng) * t;
        }
        return RouteGeometry.fromLatLngs(pts, false, false);
    }

    public static RouteGeometry parseOsrmRouteJson(String json, boolean closedLoop) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json);
            if (!"Ok".equalsIgnoreCase(root.optString("code", ""))) return null;
            JSONArray routes = root.optJSONArray("routes");
            if (routes == null || routes.length() == 0) return null;
            JSONObject r0 = routes.optJSONObject(0);
            if (r0 == null) return null;
            JSONObject geom = r0.optJSONObject("geometry");
            if (geom == null) return null;
            JSONArray coords = geom.optJSONArray("coordinates");
            return parseLngLatCoordArray(coords, closedLoop, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static RouteGeometry parseBRouterGeoJson(String json) {
        return parseBRouterGeoJson(json, false);
    }

    public static RouteGeometry parseBRouterGeoJson(String json, boolean closedLoop) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json);
            JSONArray features = root.optJSONArray("features");
            if (features == null || features.length() == 0) return null;
            JSONObject feat = features.optJSONObject(0);
            if (feat == null) return null;
            JSONObject geom = feat.optJSONObject("geometry");
            if (geom == null) return null;
            JSONArray coords = geom.optJSONArray("coordinates");
            return parseLngLatCoordArray(coords, closedLoop, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static RouteGeometry parseLngLatCoordArray(JSONArray coords, boolean closedLoop, boolean isRealRoad) {
        if (coords == null || coords.length() < 2) return null;
        double[] latLngs = new double[coords.length() * 2];
        int count = 0;
        for (int i = 0; i < coords.length(); i++) {
            JSONArray c = coords.optJSONArray(i);
            if (c == null || c.length() < 2) continue;
            double lng = c.optDouble(0, Double.NaN);
            double lat = c.optDouble(1, Double.NaN);
            if (!isValidLatLng(lat, lng)) continue;
            latLngs[count * 2] = lat;
            latLngs[count * 2 + 1] = lng;
            count++;
        }
        if (count < 2) return null;
        if (count * 2 != latLngs.length) {
            double[] trimmed = new double[count * 2];
            System.arraycopy(latLngs, 0, trimmed, 0, trimmed.length);
            latLngs = trimmed;
        }
        return RouteGeometry.fromLatLngs(latLngs, closedLoop, isRealRoad);
    }

    /** Routes point-to-point strictly on real car roads via OSRM (BRouter car-fast fallback). */
    public static RouteGeometry fetchRoadRoute(double sLat, double sLng, double dLat, double dLng) {
        try {
            String osrmUrl = String.format(Locale.ROOT,
                    "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=false",
                    sLng, sLat, dLng, dLat);
            RouteGeometry osrm = parseOsrmRouteJson(httpGet(osrmUrl, 6000), false);
            if (osrm != null) return osrm;
        } catch (Throwable ignored) {}

        try {
            String brouterUrl = String.format(Locale.ROOT,
                    "https://brouter.de/brouter?lonlats=%.6f,%.6f|%.6f,%.6f&profile=car-fast&alternativeidx=0&format=geojson",
                    sLng, sLat, dLng, dLat);
            RouteGeometry br = parseBRouterGeoJson(httpGet(brouterUrl, 7000), false);
            if (br != null) return br;
        } catch (Throwable ignored) {}
        return null;
    }

    /** Builds a true road-snapped closed circuit loop around (centerLat, centerLng) via OSRM / BRouter. */
    public static RouteGeometry fetchRoadLoop(double centerLat, double centerLng, float radiusM) {
        double r = Math.max(250.0, Math.min(5000.0, radiusM));
        double dLat = (r * 0.72) / 111_132.0;
        double cosLat = Math.max(0.2, Math.cos(Math.toRadians(centerLat)));
        double dLng = (r * 0.72) / (111_320.0 * cosLat);

        // 4 compass anchors around center so OSRM forms a real drivable city/highway street loop back to start
        double[] wLat = { centerLat + dLat, centerLat + dLat, centerLat - dLat, centerLat - dLat, centerLat + dLat };
        double[] wLng = { centerLng - dLng, centerLng + dLng, centerLng + dLng, centerLng - dLng, centerLng - dLng };

        try {
            StringBuilder lonlats = new StringBuilder();
            for (int i = 0; i < wLat.length; i++) {
                if (i > 0) lonlats.append(';');
                lonlats.append(String.format(Locale.ROOT, "%.6f,%.6f", wLng[i], wLat[i]));
            }
            String osrmUrl = "https://router.project-osrm.org/route/v1/driving/" + lonlats
                    + "?overview=full&geometries=geojson&continue_straight=true&steps=false";
            RouteGeometry osrm = parseOsrmRouteJson(httpGet(osrmUrl, 7000), true);
            if (osrm != null && osrm.totalLengthM >= 400.0) return osrm;
        } catch (Throwable ignored) {}

        try {
            StringBuilder brPts = new StringBuilder();
            for (int i = 0; i < wLat.length; i++) {
                if (i > 0) brPts.append('|');
                brPts.append(String.format(Locale.ROOT, "%.6f,%.6f", wLng[i], wLat[i]));
            }
            String brouterUrl = "https://brouter.de/brouter?lonlats=" + brPts + "&profile=car-fast&alternativeidx=0&format=geojson";
            RouteGeometry br = parseBRouterGeoJson(httpGet(brouterUrl, 8000), true);
            if (br != null && br.totalLengthM >= 400.0) return br;
        } catch (Throwable ignored) {}

        return null;
    }

    public static SnappedPoint parseOsrmNearestJson(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json);
            if (!"Ok".equalsIgnoreCase(root.optString("code", ""))) return null;
            JSONArray wps = root.optJSONArray("waypoints");
            if (wps == null || wps.length() == 0) return null;
            JSONObject w = wps.optJSONObject(0);
            if (w == null) return null;
            JSONArray loc = w.optJSONArray("location");
            if (loc == null || loc.length() < 2) return null;
            double lng = loc.optDouble(0, Double.NaN);
            double lat = loc.optDouble(1, Double.NaN);
            if (!isValidLatLng(lat, lng)) return null;
            String name = w.optString("name", "").trim();
            double dist = w.optDouble("distance", 0.0);
            return new SnappedPoint(lat, lng, name, dist);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Snaps any arbitrary coordinate strictly onto the nearest real drivable road via OSRM Nearest. */
    public static SnappedPoint snapToNearestRoad(double lat, double lng) {
        try {
            String url = String.format(Locale.ROOT,
                    "https://router.project-osrm.org/nearest/v1/driving/%.6f,%.6f?number=1",
                    lng, lat);
            return parseOsrmNearestJson(httpGet(url, 4000));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static double[] parseLatLngInput(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        String[] parts = trimmed.split("[,;\\s]+");
        if (parts.length == 2) {
            try {
                double lat = Double.parseDouble(parts[0]);
                double lng = Double.parseDouble(parts[1]);
                if (isValidLatLng(lat, lng)) return new double[]{lat, lng};
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    public static List<SearchPlace> parsePhotonResults(String json) {
        List<SearchPlace> out = new ArrayList<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(json);
            JSONArray features = root.optJSONArray("features");
            if (features == null) return out;
            for (int i = 0; i < features.length(); i++) {
                JSONObject f = features.optJSONObject(i);
                if (f == null) continue;
                JSONObject geom = f.optJSONObject("geometry");
                JSONObject props = f.optJSONObject("properties");
                if (geom == null || props == null) continue;
                JSONArray coords = geom.optJSONArray("coordinates");
                if (coords == null || coords.length() < 2) continue;
                double lng = coords.optDouble(0, Double.NaN);
                double lat = coords.optDouble(1, Double.NaN);
                if (!isValidLatLng(lat, lng)) continue;
                String name = props.optString("name", "").trim();
                String street = props.optString("street", "").trim();
                String house = props.optString("housenumber", "").trim();
                String city = props.optString("city", props.optString("town", props.optString("state", ""))).trim();
                String country = props.optString("country", "").trim();

                String title = !name.isEmpty() ? name : (!street.isEmpty() ? (street + (house.isEmpty() ? "" : " " + house)) : city);
                if (title.isEmpty()) title = String.format(Locale.ROOT, "%.5f, %.5f", lat, lng);
                StringBuilder sub = new StringBuilder();
                if (!street.isEmpty() && !street.equals(title)) {
                    sub.append(street);
                    if (!house.isEmpty()) sub.append(' ').append(house);
                }
                if (!city.isEmpty() && !city.equals(title)) {
                    if (sub.length() > 0) sub.append(", ");
                    sub.append(city);
                }
                if (!country.isEmpty()) {
                    if (sub.length() > 0) sub.append(", ");
                    sub.append(country);
                }
                out.add(new SearchPlace(title, sub.toString(), lat, lng));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static List<SearchPlace> searchPlaces(String query) {
        double[] coords = parseLatLngInput(query);
        if (coords != null) {
            List<SearchPlace> direct = new ArrayList<>(1);
            direct.add(new SearchPlace(
                    String.format(Locale.ROOT, "%.5f, %.5f", coords[0], coords[1]),
                    "Direct coordinates",
                    coords[0], coords[1]));
            return direct;
        }
        try {
            String encoded = URLEncoder.encode(query.trim(), "UTF-8");
            String body = httpGet("https://photon.komoot.io/api/?q=" + encoded + "&limit=6", 6000);
            return parsePhotonResults(body);
        } catch (Throwable ignored) {
            return new ArrayList<>();
        }
    }

    /** Computes instantaneous speed (m/s), defaulting to exact cruise speed when jitter & cornerSlowdown are off. */
    public static float computeEffectiveSpeedMs(float targetKmh, float cornerFactor, boolean cornerSlowdown,
                                                boolean jitter, long elapsedMs) {
        double kmh = Math.max(0.0, Math.min(250.0, targetKmh));
        if (kmh < 0.5) return 0f;
        if (cornerSlowdown && cornerFactor > 0.01f) {
            kmh *= (1.0 - 0.42 * Math.min(1.0, cornerFactor));
        }
        if (jitter) {
            double wave = 0.03 * Math.sin(elapsedMs / 3200.0) + 0.015 * Math.cos(elapsedMs / 1700.0);
            kmh *= (1.0 + wave);
        }
        return (float) Math.max(0.0, kmh / 3.6);
    }

    public static String formatDistance(double meters) {
        if (meters >= 1000.0) {
            return String.format(Locale.ROOT, "%.1f km", meters / 1000.0);
        }
        return Math.round(meters) + " m";
    }

    private static String httpGet(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "RouteMockGPS/1.1 (Android)");
        conn.setRequestProperty("Accept", "application/json,application/geo+json");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            return null;
        }
        try (InputStream is = conn.getInputStream();
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder(4096);
            char[] buf = new char[4096];
            int r;
            while ((r = br.read(buf)) >= 0) sb.append(buf, 0, r);
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }
}
