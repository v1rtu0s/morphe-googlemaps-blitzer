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
 * Pure-Java kinematics, route geometry, BRouter road-routing parser, and Photon search client
 * powering {@link MockLocationService} and {@link MainActivity}.
 */
public final class MockRouteEngine {
    public static final int MODE_ROAD_P2P = 0;
    public static final int MODE_LOOP = 1;
    public static final int MODE_PIN = 2;

    public static final int END_LOOP = 0;
    public static final int END_PING_PONG = 1;
    public static final int END_STOP = 2;

    private static final double EARTH_RADIUS_M = 6_371_000.0;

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
            new Preset("Berlin Mitte (Alex \u2192 Tiergarten)", MODE_ROAD_P2P,
                    52.52192, 13.41321, 52.51452, 13.35011, 50f, 800f),
            new Preset("Berlin A100 Freeway (8.5 km)", MODE_ROAD_P2P,
                    52.46750, 13.43850, 52.50150, 13.28550, 100f, 1500f),
            new Preset("Munich Mittlerer Ring (6.5 km)", MODE_ROAD_P2P,
                    48.11600, 11.53100, 48.16350, 11.58400, 60f, 1000f),
            new Preset("Hamburg Elbbr\u00FCcken \u2192 Altona", MODE_ROAD_P2P,
                    53.53350, 10.02300, 53.55150, 9.93550, 50f, 900f),
            new Preset("Berlin Alexanderplatz Circuit Loop", MODE_LOOP,
                    52.52192, 13.41321, 52.52192, 13.41321, 60f, 800f)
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

    public static final class RouteGeometry {
        public final double[] latLngs; // [lat0, lng0, lat1, lng1, ...]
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

        public static RouteGeometry fromLatLngs(double[] latLngs, boolean closedLoop, boolean isRealRoad) {
            if (latLngs == null || latLngs.length < 4) return null;
            int n = latLngs.length / 2;
            double[] cum = new double[n];
            cum[0] = 0.0;
            double acc = 0.0;
            for (int i = 1; i < n; i++) {
                double d = haversineM(
                        latLngs[(i - 1) * 2], latLngs[(i - 1) * 2 + 1],
                        latLngs[i * 2], latLngs[i * 2 + 1]);
                acc += d;
                cum[i] = acc;
            }
            if (acc < 1.0) return null;
            return new RouteGeometry(latLngs, cum, acc, closedLoop, isRealRoad);
        }

        /**
         * Samples position, heading, and sharp-corner factor [0..1] at the given route distance.
         * @return {lat, lng, headingDeg, cornerFactor}
         */
        public double[] sampleAtDistance(double distanceM, boolean reverse) {
            int n = pointCount();
            double d = Math.max(0.0, Math.min(totalLengthM, distanceM));
            if (reverse) d = totalLengthM - d;

            // Binary search segment i where cumDistM[i] <= d <= cumDistM[i+1]
            int lo = 0;
            int hi = n - 2;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (cumDistM[mid] <= d) lo = mid;
                else hi = mid - 1;
            }
            int i = Math.max(0, Math.min(n - 2, lo));
            double segStart = cumDistM[i];
            double segEnd = cumDistM[i + 1];
            double segLen = Math.max(1e-6, segEnd - segStart);
            double f = Math.max(0.0, Math.min(1.0, (d - segStart) / segLen));

            double aLat = latLngs[i * 2];
            double aLng = latLngs[i * 2 + 1];
            double bLat = latLngs[(i + 1) * 2];
            double bLng = latLngs[(i + 1) * 2 + 1];

            double lat = aLat + (bLat - aLat) * f;
            double lng = aLng + (bLng - aLng) * f;
            double heading = reverse ? bearingDeg(bLat, bLng, aLat, aLng) : bearingDeg(aLat, aLng, bLat, bLng);

            // Look ahead ~45m along travel direction to detect sharp turns cleanly.
            double aheadDist = reverse ? Math.max(0.0, d - 45.0) : Math.min(totalLengthM, d + 45.0);
            double cornerFactor = 0.0;
            if (Math.abs(aheadDist - d) > 5.0) {
                double aheadHeading = headingAtRawDist(aheadDist, reverse);
                double turnDeg = Math.abs(angleDiffDeg(heading, aheadHeading));
                if (turnDeg > 20.0) {
                    cornerFactor = Math.min(1.0, (turnDeg - 20.0) / 70.0);
                }
            }
            return new double[]{lat, lng, heading, cornerFactor};
        }

        private double headingAtRawDist(double d, boolean reverse) {
            int n = pointCount();
            int lo = 0;
            int hi = n - 2;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (cumDistM[mid] <= d) lo = mid;
                else hi = mid - 1;
            }
            int i = Math.max(0, Math.min(n - 2, lo));
            double aLat = latLngs[i * 2];
            double aLng = latLngs[i * 2 + 1];
            double bLat = latLngs[(i + 1) * 2];
            double bLng = latLngs[(i + 1) * 2 + 1];
            return reverse ? bearingDeg(bLat, bLng, aLat, aLng) : bearingDeg(aLat, aLng, bLat, bLng);
        }

        public String toCompactJsonArray() {
            StringBuilder sb = new StringBuilder(latLngs.length * 10);
            sb.append('[');
            // Downsample slightly only for huge >1500 point routes when rendering on WebView map
            int n = pointCount();
            int step = Math.max(1, n / 600);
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

    /** Builds a clean stadium/oval closed driving circuit centered around (centerLat, centerLng). */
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

    /** Offline/fallback subdivided straight polyline between Start and Destination. */
    public static RouteGeometry buildDirectPolyline(double sLat, double sLng, double dLat, double dLng) {
        double dist = haversineM(sLat, sLng, dLat, dLng);
        if (dist < 5.0) {
            // Tiny 400m loop fallback if Start == Dest
            return buildLoopGeometry(sLat, sLng, 400f);
        }
        int segs = Math.max(8, Math.min(80, (int) Math.ceil(dist / 120.0)));
        double[] pts = new double[(segs + 1) * 2];
        for (int i = 0; i <= segs; i++) {
            double t = (double) i / segs;
            pts[i * 2] = sLat + (dLat - sLat) * t;
            pts[i * 2 + 1] = sLng + (dLng - sLng) * t;
        }
        return RouteGeometry.fromLatLngs(pts, false, false);
    }

    public static RouteGeometry parseBRouterGeoJson(String json) {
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
            return RouteGeometry.fromLatLngs(latLngs, false, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Queries public BRouter car-fast endpoint for realistic street geometry between Start and Dest. */
    public static RouteGeometry fetchRoadRoute(double sLat, double sLng, double dLat, double dLng) {
        try {
            String url = String.format(Locale.ROOT,
                    "https://brouter.de/brouter?lonlats=%.6f,%.6f|%.6f,%.6f&profile=car-fast&alternativeidx=0&format=geojson",
                    sLng, sLat, dLng, dLat);
            String body = httpGet(url, 7000);
            RouteGeometry parsed = parseBRouterGeoJson(body);
            if (parsed != null) return parsed;
        } catch (Throwable ignored) {}
        return null;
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

    /** Computes dynamic instantaneous speed (m/s) honoring corner slowdown and gentle jitter. */
    public static float computeEffectiveSpeedMs(float targetKmh, float cornerFactor, boolean cornerSlowdown,
                                                boolean jitter, long elapsedMs) {
        double kmh = Math.max(0.0, Math.min(250.0, targetKmh));
        if (kmh < 0.5) return 0f;
        if (cornerSlowdown && cornerFactor > 0.01f) {
            kmh *= (1.0 - 0.48 * Math.min(1.0, cornerFactor));
        }
        if (jitter) {
            double wave = 0.04 * Math.sin(elapsedMs / 3200.0) + 0.02 * Math.cos(elapsedMs / 1700.0);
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
        conn.setRequestProperty("User-Agent", "RouteMockGPS/1.0 (Android)");
        conn.setRequestProperty("Accept", "application/json,application/geo+json");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            return null;
        }
        try (InputStream is = conn.getInputStream();
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder(2048);
            char[] buf = new char[2048];
            int r;
            while ((r = br.read(buf)) >= 0) sb.append(buf, 0, r);
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }
}
