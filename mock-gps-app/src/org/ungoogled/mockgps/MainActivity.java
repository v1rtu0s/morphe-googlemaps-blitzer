package org.ungoogled.mockgps;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Clean standalone UI for selecting routes/destinations/loops/pins, tuning speed & realism,
 * and starting {@link MockLocationService} so Google Maps runs unmodified with real GPS telemetry.
 */
public final class MainActivity extends Activity implements MockLocationService.StateListener {
    private static final int REQ_PERMS_AND_START = 401;

    private static final int TAP_DEST = 0;
    private static final int TAP_START = 1;
    private static final int TAP_PIN = 2;

    private static final int BG_DARK = 0xFF0B0F17;
    private static final int CARD_BG = 0xFF131A27;
    private static final int CHIP_BG = 0xFF1C2638;
    private static final int ACCENT = 0xFF22D3EE;
    private static final int EMERALD = 0xFF10B981;
    private static final int AMBER = 0xFFF59E0B;
    private static final int CORAL = 0xFFF43F5E;
    private static final int TEXT_PRI = 0xFFF1F5F9;
    private static final int TEXT_SEC = 0xFF94A3B8;

    private static final ExecutorService SEARCH_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "mock-gps-search");
            t.setDaemon(true);
            return t;
        }
    });

    private float dp;
    private int tapTarget = TAP_DEST;
    private boolean mapReady = false;
    private boolean initialFitDone = false;

    private TextView statusBadge;
    private LinearLayout setupBanner;
    private TextView setupBannerText;
    private EditText searchInput;
    private LinearLayout searchResultsBox;
    private WebView mapWebView;
    private TextView routeInfoPill;

    private Button chipTapDest, chipTapStart, chipTapPin;
    private Button modeRoadBtn, modeLoopBtn, modePinBtn;
    private TextView speedValueText;
    private SeekBar speedSeek;
    private TextView optionsSummaryText;
    private Button primaryBtn, stopBtn, restartBtn;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp = getResources().getDisplayMetrics().density;
        MockLocationService.ensureLoaded(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                top = sys.top;
                bottom = sys.bottom;
                left = sys.left;
                right = sys.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });

        // 1. Top Header Bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(p(14), p(10), p(14), p(8));
        header.setBackgroundColor(BG_DARK);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView appTitle = new TextView(this);
        appTitle.setText("RouteMock GPS");
        appTitle.setTextColor(TEXT_PRI);
        appTitle.setTextSize(17f);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(appTitle);

        statusBadge = new TextView(this);
        statusBadge.setTextSize(12f);
        statusBadge.setTextColor(TEXT_SEC);
        titleCol.addView(statusBadge);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button openMapsBtn = pillButton("Open Maps", CHIP_BG, TEXT_PRI);
        openMapsBtn.setOnClickListener(v -> launchGoogleMaps());
        header.addView(openMapsBtn);
        root.addView(header);

        // 2. Conditional Setup Banner (when Developer Options mock-location isn't granted yet or error occurred)
        setupBanner = new LinearLayout(this);
        setupBanner.setOrientation(LinearLayout.HORIZONTAL);
        setupBanner.setGravity(Gravity.CENTER_VERTICAL);
        setupBanner.setPadding(p(12), p(8), p(12), p(8));
        setupBanner.setBackgroundColor(0xFF3B1D26);
        setupBanner.setVisibility(View.GONE);

        setupBannerText = new TextView(this);
        setupBannerText.setTextColor(0xFFFECDD3);
        setupBannerText.setTextSize(12f);
        setupBanner.addView(setupBannerText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button devBtn = pillButton("Dev Options", CORAL, Color.WHITE);
        devBtn.setOnClickListener(v -> MockLocationService.openDeveloperOptions(this));
        setupBanner.addView(devBtn);
        root.addView(setupBanner);

        // 3. Interactive Map Container (Search + Map + Overlay Tools)
        FrameLayout mapFrame = new FrameLayout(this);
        mapWebView = new WebView(this);
        WebSettings ws = mapWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        mapWebView.setBackgroundColor(0xFF0D131F);
        mapWebView.addJavascriptInterface(new JsBridge(), "AndroidBridge");
        mapWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                mapReady = true;
                syncUiAndMap(true);
            }
        });
        mapWebView.loadUrl("file:///android_asset/map.html");
        mapFrame.addView(mapWebView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Top search overlay inside map frame
        LinearLayout searchOverlay = new LinearLayout(this);
        searchOverlay.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams searchLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        searchLp.setMargins(p(10), p(10), p(10), 0);

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setBackground(roundedRect(0xE8131A27, 14, 0xFF283548));
        searchRow.setPadding(p(10), p(2), p(6), p(2));

        searchInput = new EditText(this);
        searchInput.setHint("Search place or lat, lng...");
        searchInput.setHintTextColor(TEXT_SEC);
        searchInput.setTextColor(TEXT_PRI);
        searchInput.setTextSize(13.5f);
        searchInput.setSingleLine(true);
        searchInput.setBackground(null);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setOnEditorActionListener((TextView v, int actionId, KeyEvent event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runPlaceSearch();
                return true;
            }
            return false;
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button goBtn = pillButton("Find", ACCENT, 0xFF041016);
        goBtn.setOnClickListener(v -> runPlaceSearch());
        searchRow.addView(goBtn);

        Button presetBtn = pillButton("Presets", CHIP_BG, TEXT_PRI);
        LinearLayout.LayoutParams preLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        preLp.leftMargin = p(6);
        searchRow.addView(presetBtn, preLp);
        presetBtn.setOnClickListener(v -> showPresetDialog());
        searchOverlay.addView(searchRow);

        // Tap-mode pill row right under search
        HorizontalScrollView tapScroll = new HorizontalScrollView(this);
        tapScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tapRow = new LinearLayout(this);
        tapRow.setOrientation(LinearLayout.HORIZONTAL);
        tapRow.setPadding(0, p(6), 0, 0);

        chipTapDest = pillButton("Tap: Dest B", CHIP_BG, TEXT_PRI);
        chipTapStart = pillButton("Tap: Start A", CHIP_BG, TEXT_PRI);
        chipTapPin = pillButton("Tap: Teleport", CHIP_BG, TEXT_PRI);
        Button swapBtn = pillButton("Swap A\u2194B", 0xD8131A27, TEXT_PRI);

        chipTapDest.setOnClickListener(v -> setTapTarget(TAP_DEST));
        chipTapStart.setOnClickListener(v -> setTapTarget(TAP_START));
        chipTapPin.setOnClickListener(v -> setTapTarget(TAP_PIN));
        swapBtn.setOnClickListener(v -> MockLocationService.swapEndpoints(this));

        addSpacedChip(tapRow, chipTapDest);
        addSpacedChip(tapRow, chipTapStart);
        addSpacedChip(tapRow, chipTapPin);
        addSpacedChip(tapRow, swapBtn);
        tapScroll.addView(tapRow);
        searchOverlay.addView(tapScroll);

        searchResultsBox = new LinearLayout(this);
        searchResultsBox.setOrientation(LinearLayout.VERTICAL);
        searchResultsBox.setBackground(roundedRect(0xF2131A27, 12, 0xFF283548));
        searchResultsBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = p(6);
        searchOverlay.addView(searchResultsBox, srLp);

        mapFrame.addView(searchOverlay, searchLp);

        // Bottom-right map zoom/recenter controls & route badge
        routeInfoPill = new TextView(this);
        routeInfoPill.setTextColor(TEXT_PRI);
        routeInfoPill.setTextSize(11.5f);
        routeInfoPill.setPadding(p(10), p(5), p(10), p(5));
        routeInfoPill.setBackground(roundedRect(0xD8131A27, 10, 0xFF283548));
        FrameLayout.LayoutParams riLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        riLp.setMargins(p(10), 0, 0, p(30));
        mapFrame.addView(routeInfoPill, riLp);

        LinearLayout zoomCol = new LinearLayout(this);
        zoomCol.setOrientation(LinearLayout.VERTICAL);
        Button zIn = squareMapBtn("+", v -> evalJs("window.MockMap && window.MockMap.zoomBy(1);"));
        Button zOut = squareMapBtn("-", v -> evalJs("window.MockMap && window.MockMap.zoomBy(-1);"));
        Button recenter = squareMapBtn("\u2316", v -> fitOrCenterMap());
        zoomCol.addView(zIn);
        zoomCol.addView(zOut);
        zoomCol.addView(recenter);
        FrameLayout.LayoutParams zLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        zLp.setMargins(0, 0, p(10), p(10));
        mapFrame.addView(zoomCol, zLp);

        root.addView(mapFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 4. Bottom Drive Control Deck
        LinearLayout deck = new LinearLayout(this);
        deck.setOrientation(LinearLayout.VERTICAL);
        deck.setBackgroundColor(CARD_BG);
        deck.setPadding(p(14), p(10), p(14), p(12));

        // Mode selector
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRoadBtn = segButton("Road A\u2192B", v -> MockLocationService.setMode(this, MockRouteEngine.MODE_ROAD_P2P));
        modeLoopBtn = segButton("Loop", v -> MockLocationService.setMode(this, MockRouteEngine.MODE_LOOP));
        modePinBtn = segButton("Teleport Pin", v -> MockLocationService.setMode(this, MockRouteEngine.MODE_PIN));
        modeRow.addView(modeRoadBtn, segLp(0, 4));
        modeRow.addView(modeLoopBtn, segLp(4, 4));
        modeRow.addView(modePinBtn, segLp(4, 0));
        deck.addView(modeRow);

        // Speed slider + quick presets
        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setGravity(Gravity.CENTER_VERTICAL);
        speedRow.setPadding(0, p(10), 0, p(2));

        TextView speedLbl = new TextView(this);
        speedLbl.setText("Speed");
        speedLbl.setTextColor(TEXT_SEC);
        speedLbl.setTextSize(13f);
        speedRow.addView(speedLbl);

        speedSeek = new SeekBar(this);
        speedSeek.setMax(220);
        speedSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    speedValueText.setText(progress + " km/h");
                    MockLocationService.setTargetSpeedKmh(MainActivity.this, progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        speedRow.addView(speedSeek, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        speedValueText = new TextView(this);
        speedValueText.setTextColor(ACCENT);
        speedValueText.setTextSize(16f);
        speedValueText.setTypeface(Typeface.DEFAULT_BOLD);
        speedValueText.setMinWidth(p(72));
        speedValueText.setGravity(Gravity.END);
        speedRow.addView(speedValueText);
        deck.addView(speedRow);

        // Quick speed + Options row
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);
        quickRow.setPadding(0, p(4), 0, p(8));
        int[] quickSpeeds = {30, 50, 80, 120};
        for (int qs : quickSpeeds) {
            Button qb = pillButton(qs + "", CHIP_BG, TEXT_PRI);
            qb.setOnClickListener(v -> MockLocationService.setTargetSpeedKmh(this, qs));
            addSpacedChip(quickRow, qb);
        }
        optionsSummaryText = new TextView(this);
        optionsSummaryText.setTextColor(TEXT_SEC);
        optionsSummaryText.setTextSize(11.5f);
        optionsSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        optionsSummaryText.setSingleLine(true);
        optionsSummaryText.setGravity(Gravity.END);
        optionsSummaryText.setOnClickListener(v -> showOptionsDialog());
        quickRow.addView(optionsSummaryText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button gearBtn = pillButton("Tune", CHIP_BG, ACCENT);
        gearBtn.setOnClickListener(v -> showOptionsDialog());
        quickRow.addView(gearBtn);
        deck.addView(quickRow);

        // Primary playback buttons
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);

        primaryBtn = bigButton("START MOCK GPS", EMERALD, 0xFF04120C);
        primaryBtn.setOnClickListener(v -> onPrimaryAction());
        actionRow.addView(primaryBtn, new LinearLayout.LayoutParams(0, p(46), 1.7f));

        restartBtn = bigButton("0%", CHIP_BG, TEXT_PRI);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, p(46), 0.55f);
        rLp.leftMargin = p(8);
        restartBtn.setOnClickListener(v -> MockLocationService.sendServiceAction(this, MockLocationService.ACTION_RESTART_ROUTE));
        actionRow.addView(restartBtn, rLp);

        stopBtn = bigButton("STOP", CORAL, Color.WHITE);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, p(46), 0.85f);
        sLp.leftMargin = p(8);
        stopBtn.setOnClickListener(v -> MockLocationService.sendServiceAction(this, MockLocationService.ACTION_STOP));
        actionRow.addView(stopBtn, sLp);

        deck.addView(actionRow);
        root.addView(deck);

        setContentView(root);
        root.requestApplyInsets();
        updateTapChipColors();
        syncUiAndMap(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        MockLocationService.addListener(this);
        syncUiAndMap(!initialFitDone);
    }

    @Override
    protected void onPause() {
        MockLocationService.removeListener(this);
        super.onPause();
    }

    @Override
    public void onMockStateChanged() {
        runOnUiThread(() -> syncUiAndMap(false));
    }

    private void onPrimaryAction() {
        MockLocationService.Snapshot s = MockLocationService.snapshot(this);
        if (s.running) {
            MockLocationService.sendServiceAction(this, MockLocationService.ACTION_TOGGLE_PAUSE);
            return;
        }
        if (!hasRequiredPermissions()) {
            requestRequiredPermissions();
            return;
        }
        if (!MockLocationService.isMockLocationAllowed(this)) {
            Toast.makeText(this,
                    "Pick 'RouteMock GPS' under Developer options \u2192 Select mock location app",
                    Toast.LENGTH_LONG).show();
            MockLocationService.openDeveloperOptions(this);
            return;
        }
        MockLocationService.sendServiceAction(this, MockLocationService.ACTION_START);
    }

    private boolean hasRequiredPermissions() {
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        return fine || coarse;
    }

    private void requestRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS
            }, REQ_PERMS_AND_START);
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_PERMS_AND_START);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS_AND_START && hasRequiredPermissions()) {
            onPrimaryAction();
        }
    }

    private void setTapTarget(int next) {
        tapTarget = next;
        updateTapChipColors();
    }

    private void updateTapChipColors() {
        styleChip(chipTapDest, tapTarget == TAP_DEST, CORAL);
        styleChip(chipTapStart, tapTarget == TAP_START, EMERALD);
        styleChip(chipTapPin, tapTarget == TAP_PIN, ACCENT);
    }

    private void syncUiAndMap(boolean recenterViewport) {
        MockLocationService.Snapshot s = MockLocationService.snapshot(this);
        boolean mockAllowed = MockLocationService.isMockLocationAllowed(this);

        if (s.errorMsg != null) {
            setupBanner.setVisibility(View.VISIBLE);
            setupBannerText.setText(s.errorMsg);
        } else if (!mockAllowed) {
            setupBanner.setVisibility(View.VISIBLE);
            setupBannerText.setText("Setup required: Developer options \u2192 Select mock location app \u2192 RouteMock GPS");
        } else {
            setupBanner.setVisibility(View.GONE);
        }

        if (s.running) {
            if (s.paused) {
                statusBadge.setText("PAUSED \u00B7 " + Math.round(s.progress * 100.0) + "%");
                statusBadge.setTextColor(AMBER);
            } else if (s.mode == MockRouteEngine.MODE_PIN) {
                statusBadge.setText("ACTIVE \u00B7 Static GPS Pin");
                statusBadge.setTextColor(EMERALD);
            } else {
                statusBadge.setText(String.format(Locale.ROOT, "DRIVING \u00B7 %.0f km/h \u00B7 %d%%",
                        s.liveSpeedKmh, Math.round(s.progress * 100.0)));
                statusBadge.setTextColor(ACCENT);
            }
        } else {
            statusBadge.setText(mockAllowed ? "Ready \u00B7 Mock location granted" : "Mock app not selected yet");
            statusBadge.setTextColor(mockAllowed ? TEXT_SEC : AMBER);
        }

        // Mode buttons
        styleSegment(modeRoadBtn, s.mode == MockRouteEngine.MODE_ROAD_P2P);
        styleSegment(modeLoopBtn, s.mode == MockRouteEngine.MODE_LOOP);
        styleSegment(modePinBtn, s.mode == MockRouteEngine.MODE_PIN);

        int spd = Math.round(s.targetSpeedKmh);
        if (speedSeek.getProgress() != spd) speedSeek.setProgress(Math.min(220, spd));
        speedValueText.setText(spd + " km/h");

        String endLbl = s.endBehavior == MockRouteEngine.END_STOP ? "Stop"
                : (s.endBehavior == MockRouteEngine.END_PING_PONG ? "Ping-Pong" : "Loop");
        optionsSummaryText.setText(endLbl + " \u00B7 " + (s.tickMs / 1000.0 == 1.0 ? "1Hz" : s.tickMs + "ms")
                + (s.snapToRoad ? " \u00B7 Road-snap" : ""));

        if (s.mode == MockRouteEngine.MODE_PIN) {
            routeInfoPill.setText(String.format(Locale.ROOT,
                    (s.routeLoading ? "Snapping... " : (s.snapToRoad ? "Road Pin " : "Pin ")) + "%.5f, %.5f",
                    s.startLat, s.startLng));
        } else {
            String src = s.routeLoading ? "Fetching road route..."
                    : (s.routeIsRealRoad
                            ? (s.mode == MockRouteEngine.MODE_LOOP ? "Road loop" : "Snapped road")
                            : (s.mode == MockRouteEngine.MODE_LOOP ? "Offline loop" : "Offline line"));
            routeInfoPill.setText(src + " \u00B7 " + MockRouteEngine.formatDistance(s.routeLengthM));
        }

        if (!s.running) {
            primaryBtn.setText("START MOCK GPS");
            primaryBtn.setBackground(roundedRect(EMERALD, 12, 0));
            primaryBtn.setTextColor(0xFF04120C);
            stopBtn.setEnabled(false);
            stopBtn.setAlpha(0.45f);
            restartBtn.setEnabled(false);
            restartBtn.setAlpha(0.45f);
        } else {
            primaryBtn.setText(s.paused ? "RESUME" : "PAUSE");
            primaryBtn.setBackground(roundedRect(s.paused ? ACCENT : AMBER, 12, 0));
            primaryBtn.setTextColor(0xFF061018);
            stopBtn.setEnabled(true);
            stopBtn.setAlpha(1f);
            restartBtn.setEnabled(s.mode != MockRouteEngine.MODE_PIN);
            restartBtn.setAlpha(s.mode != MockRouteEngine.MODE_PIN ? 1f : 0.45f);
        }

        if (mapReady) {
            String payload = String.format(Locale.ROOT,
                    "{\"mode\":%d,\"active\":%s,\"paused\":%s,"
                            + "\"startLat\":%.6f,\"startLng\":%.6f,"
                            + "\"destLat\":%.6f,\"destLng\":%.6f,"
                            + "\"curLat\":%.6f,\"curLng\":%.6f,"
                            + "\"headingDeg\":%.1f,\"speedKmh\":%.1f,\"routePts\":%s}",
                    s.mode, s.running, s.paused,
                    s.startLat, s.startLng,
                    s.destLat, s.destLng,
                    s.curLat, s.curLng,
                    s.headingDeg, s.liveSpeedKmh,
                    s.routePtsJson);
            String escaped = payload.replace("\\", "\\\\").replace("'", "\\'");
            evalJs("window.MockMap && window.MockMap.updateState('" + escaped + "');");
            if (recenterViewport) {
                initialFitDone = true;
                fitOrCenterMap();
            }
        }
    }

    private void fitOrCenterMap() {
        MockLocationService.Snapshot s = MockLocationService.snapshot(this);
        if (!mapReady) return;
        if (s.running) {
            evalJs(String.format(Locale.ROOT, "window.MockMap && window.MockMap.centerOn(%.6f, %.6f, 15);", s.curLat, s.curLng));
        } else if (s.mode == MockRouteEngine.MODE_ROAD_P2P) {
            double minLat = Math.min(s.startLat, s.destLat);
            double maxLat = Math.max(s.startLat, s.destLat);
            double minLng = Math.min(s.startLng, s.destLng);
            double maxLng = Math.max(s.startLng, s.destLng);
            evalJs(String.format(Locale.ROOT,
                    "window.MockMap && window.MockMap.fitBounds(%.6f, %.6f, %.6f, %.6f);",
                    minLat, minLng, maxLat, maxLng));
        } else {
            evalJs(String.format(Locale.ROOT, "window.MockMap && window.MockMap.centerOn(%.6f, %.6f, 14.5);", s.startLat, s.startLng));
        }
    }

    private void evalJs(String js) {
        if (mapWebView != null) {
            mapWebView.evaluateJavascript(js, null);
        }
    }

    private void runPlaceSearch() {
        String q = searchInput.getText().toString().trim();
        if (q.isEmpty()) {
            searchResultsBox.setVisibility(View.GONE);
            return;
        }
        hideKeyboard();
        SEARCH_EXEC.execute(() -> {
            List<MockRouteEngine.SearchPlace> places = MockRouteEngine.searchPlaces(q);
            runOnUiThread(() -> showSearchResults(places));
        });
    }

    private void showSearchResults(List<MockRouteEngine.SearchPlace> places) {
        searchResultsBox.removeAllViews();
        if (places == null || places.isEmpty()) {
            searchResultsBox.setVisibility(View.GONE);
            Toast.makeText(this, "No matching places found", Toast.LENGTH_SHORT).show();
            return;
        }
        searchResultsBox.setVisibility(View.VISIBLE);
        int limit = Math.min(5, places.size());
        for (int i = 0; i < limit; i++) {
            final MockRouteEngine.SearchPlace pPlace = places.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(p(12), p(8), p(12), p(8));
            TextView t1 = new TextView(this);
            t1.setText(pPlace.label);
            t1.setTextColor(TEXT_PRI);
            t1.setTextSize(13.5f);
            t1.setTypeface(Typeface.DEFAULT_BOLD);
            row.addView(t1);
            if (!pPlace.subtitle.isEmpty()) {
                TextView t2 = new TextView(this);
                t2.setText(pPlace.subtitle);
                t2.setTextColor(TEXT_SEC);
                t2.setTextSize(11.5f);
                row.addView(t2);
            }
            row.setOnClickListener(v -> {
                searchResultsBox.setVisibility(View.GONE);
                applyPointSelection(pPlace.lat, pPlace.lng);
                evalJs(String.format(Locale.ROOT,
                        "window.MockMap && window.MockMap.centerOn(%.6f, %.6f, 14.5);",
                        pPlace.lat, pPlace.lng));
            });
            searchResultsBox.addView(row);
        }
    }

    private void applyPointSelection(double lat, double lng) {
        if (tapTarget == TAP_PIN) {
            MockLocationService.teleportTo(this, lat, lng);
        } else if (tapTarget == TAP_START) {
            MockLocationService.setStart(this, lat, lng);
        } else {
            MockLocationService.setDest(this, lat, lng);
        }
    }

    private void showPresetDialog() {
        String[] labels = new String[MockRouteEngine.PRESETS.length];
        for (int i = 0; i < labels.length; i++) labels[i] = MockRouteEngine.PRESETS[i].title;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Test Route Presets")
                .setItems(labels, (d, which) -> {
                    MockLocationService.applyPreset(this, which);
                    fitOrCenterMap();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showOptionsDialog() {
        MockLocationService.Snapshot s = MockLocationService.snapshot(this);
        String[] endOpts = {"End: Loop from 0%", "End: Ping-Pong A\u2194B", "End: Stop at Destination"};
        String[] tickOpts = {"Rate: 1000 ms (1 Hz standard GNSS)", "Rate: 500 ms (2 Hz high-rate)", "Rate: 2000 ms (0.5 Hz)"};
        int curTickIdx = s.tickMs <= 600 ? 1 : (s.tickMs <= 1200 ? 0 : 2);
        String[] radiusOpts = {"Loop radius: 400 m", "Loop radius: 800 m", "Loop radius: 1.5 km", "Loop radius: 3.0 km"};

        String[] items = {
                endOpts[s.endBehavior],
                tickOpts[curTickIdx],
                radiusOpts[s.loopRadiusM < 600 ? 0 : (s.loopRadiusM < 1100 ? 1 : (s.loopRadiusM < 2200 ? 2 : 3))],
                "Snap points to real roads: " + (s.snapToRoad ? "ON" : "OFF"),
                "Exact cruise speed jitter: " + (s.jitter ? "ON" : "OFF"),
                "Corner slowdown: " + (s.cornerSlowdown ? "ON" : "OFF"),
                "Re-fetch road route now"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Drive Simulation Options")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        MockLocationService.setEndBehavior(this, (s.endBehavior + 1) % 3);
                    } else if (which == 1) {
                        int nextMs = curTickIdx == 0 ? 500 : (curTickIdx == 1 ? 2000 : 1000);
                        MockLocationService.setTickMs(this, nextMs);
                    } else if (which == 2) {
                        float[] radii = {400f, 800f, 1500f, 3000f};
                        int cur = s.loopRadiusM < 600 ? 0 : (s.loopRadiusM < 1100 ? 1 : (s.loopRadiusM < 2200 ? 2 : 3));
                        MockLocationService.setLoopRadiusM(this, radii[(cur + 1) % radii.length]);
                    } else if (which == 3) {
                        MockLocationService.setRealism(this, s.jitter, s.cornerSlowdown, !s.snapToRoad);
                    } else if (which == 4) {
                        MockLocationService.setRealism(this, !s.jitter, s.cornerSlowdown, s.snapToRoad);
                    } else if (which == 5) {
                        MockLocationService.setRealism(this, s.jitter, !s.cornerSlowdown, s.snapToRoad);
                    } else if (which == 6) {
                        MockLocationService.forceRebuildRoute(this);
                    }
                })
                .setNegativeButton("Done", null)
                .show();
    }

    private void launchGoogleMaps() {
        Intent maps = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
        if (maps != null) {
            maps.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(maps);
        } else {
            Toast.makeText(this, "Google Maps is not installed on this device", Toast.LENGTH_SHORT).show();
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && getCurrentFocus() != null) {
                imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    private final class JsBridge {
        @JavascriptInterface
        public void onMapTap(final double lat, final double lng) {
            runOnUiThread(() -> {
                searchResultsBox.setVisibility(View.GONE);
                applyPointSelection(lat, lng);
            });
        }
    }

    // --- UI widget helpers ---
    private int p(int dps) {
        return Math.round(dps * dp);
    }

    private GradientDrawable roundedRect(int fill, int radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(p(radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, p(1)), stroke);
        return d;
    }

    private Button pillButton(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTextColor(fg);
        b.setBackground(roundedRect(bg, 10, 0));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(p(11), p(6), p(11), p(6));
        return b;
    }

    private Button segButton(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(p(34));
        b.setPadding(p(8), p(6), p(8), p(6));
        b.setOnClickListener(l);
        return b;
    }

    private Button bigButton(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        b.setBackground(roundedRect(bg, 12, 0));
        b.setMinHeight(0);
        b.setMinimumHeight(p(44));
        return b;
    }

    private Button squareMapBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(17f);
        b.setTextColor(TEXT_PRI);
        b.setBackground(roundedRect(0xE0131A27, 10, 0xFF283548));
        b.setMinHeight(0);
        b.setMinimumHeight(p(38));
        b.setMinWidth(0);
        b.setMinimumWidth(p(38));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(p(38), p(38));
        lp.topMargin = p(6);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void addSpacedChip(LinearLayout row, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = p(6);
        row.addView(v, lp);
    }

    private LinearLayout.LayoutParams segLp(int l, int r) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = p(l);
        lp.rightMargin = p(r);
        return lp;
    }

    private void styleSegment(Button b, boolean selected) {
        b.setBackground(roundedRect(selected ? ACCENT : CHIP_BG, 10, 0));
        b.setTextColor(selected ? 0xFF041016 : TEXT_SEC);
    }

    private void styleChip(Button b, boolean selected, int activeColor) {
        b.setBackground(roundedRect(selected ? activeColor : 0xD8131A27, 10, selected ? 0 : 0xFF283548));
        b.setTextColor(selected ? 0xFF041016 : TEXT_PRI);
    }
}
