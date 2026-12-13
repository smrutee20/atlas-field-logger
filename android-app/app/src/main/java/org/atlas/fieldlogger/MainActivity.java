package org.atlas.fieldlogger;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.PhoneStateListener;
import android.telephony.SignalStrength;
import android.telephony.TelephonyDisplayInfo;
import android.telephony.TelephonyManager;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ATLAS Field Logger: records 5G NR / LTE signal measurements together with GPS
 * so they can be compared with the ATLAS campus digital twin.
 *
 * Two modes:
 *  - Point: stand still at a spot for N seconds (default 30) and log once per second.
 *  - Walk:  log once per second while walking a route (for handover / mobility checks).
 *
 * Output: one CSV per session, exported to Downloads/ATLAS and shared via the share sheet.
 */
public class MainActivity extends Activity {

    private static final int TICK_MS = 1000;
    private static final int REQ_PERMS = 1;
    private static final float GOOD_GPS_M = 10f;

    private static final String[] HEADER = {
            "session_id", "collector", "device", "android_sdk", "operator",
            "mode", "point_id", "route_id", "env_tag",
            "utc_iso", "unix_ms",
            "lat", "lon", "alt_m", "gps_acc_m", "gps_vacc_m", "speed_mps", "gps_age_ms",
            "data_net_type", "override_net_type",
            "source", "rat", "registered",
            "pci", "arfcn", "bands", "tac", "cell_id", "mcc", "mnc",
            "rsrp_dbm", "rsrq_db", "sinr_db",
            "csi_rsrp_dbm", "csi_rsrq_db", "csi_sinr_db",
            "rssi_dbm", "cqi", "timing_advance", "cellinfo_age_ms"
    };

    private static final String[] ENV_LABELS = {
            "Outdoor - can see the tower (LoS)",
            "Outdoor - building blocks the tower (NLoS)",
            "Outdoor - under trees",
            "Indoor",
            "Not sure"
    };
    private static final String[] ENV_CODES = {"LOS", "NLOS", "TREES", "INDOOR", "UNSURE"};

    private TelephonyManager tm;
    private LocationManager lm;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PhoneStateListener displayListener;
    private ToneGenerator tone;
    private SharedPreferences prefs;

    private Location lastLoc;
    private int overrideNetType = -1;

    // Logging state
    private String mode = "idle";          // idle | point | walk
    private long pointEndElapsed;
    private String curPointId = "";
    private String curRouteId = "";
    private String curEnv = "";
    private final List<Double> pointRsrp = new ArrayList<>();
    private final List<Float> pointAcc = new ArrayList<>();
    private String pointRat = "";
    private String pointPci = "";

    private String sessionId;
    private File sessionFile;
    private BufferedWriter out;
    private int rowsWritten = 0;
    private int pointsDone = 0;
    private boolean sensorsStarted = false;

    // UI
    private EditText etCollector, etPoint, etRoute, etDuration;
    private Spinner spEnv;
    private Button btnPoint, btnWalk, btnExport, btnNewSession;
    private TextView tvLive, tvStatus, tvLog;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            poll();
            handler.postDelayed(this, TICK_MS);
        }
    };

    private final LocationListener locListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) { lastLoc = location; }
        // Implemented explicitly: on Android 10 these are still abstract.
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) {
            toast("Location is OFF - please turn it on");
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("atlas", MODE_PRIVATE);
        tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        try { tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100); } catch (RuntimeException ignored) { }
        buildUi();
        if (hasLocationPerm()) {
            startSensors();
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.READ_PHONE_STATE}, REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (hasLocationPerm()) {
            startSensors();
        } else {
            tvStatus.setText("Precise location permission is required (cell info needs it). "
                    + "Open Settings > Apps > ATLAS Field Logger > Permissions.");
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(tick);
        try { lm.removeUpdates(locListener); } catch (Exception ignored) { }
        if (displayListener != null) {
            try { tm.listen(displayListener, PhoneStateListener.LISTEN_NONE); } catch (Exception ignored) { }
        }
        closeSessionFile();
        if (tone != null) tone.release();
        super.onDestroy();
    }

    private boolean hasLocationPerm() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasPhonePerm() {
        return checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED;
    }

    private void startSensors() {
        if (sensorsStarted) return;
        sensorsStarted = true;
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                toast("Please turn ON Location (GPS) in quick settings");
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper());
        } catch (SecurityException | IllegalArgumentException e) {
            toast("GPS not available: " + e.getMessage());
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                displayListener = new PhoneStateListener() {
                    @Override
                    public void onDisplayInfoChanged(TelephonyDisplayInfo info) {
                        overrideNetType = info.getOverrideNetworkType();
                    }
                };
                tm.listen(displayListener, PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED);
            } catch (Exception ignored) {
                displayListener = null;
            }
        }
        handler.post(tick);
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        int pad = dp(14);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        tvLive = new TextView(this);
        tvLive.setTypeface(Typeface.MONOSPACE);
        tvLive.setTextSize(15);
        tvLive.setBackgroundColor(0xFF10202E);
        tvLive.setTextColor(Color.WHITE);
        tvLive.setPadding(pad, pad, pad, pad);
        tvLive.setText("Waiting for permissions...");
        root.addView(tvLive);

        tvStatus = new TextView(this);
        tvStatus.setPadding(0, dp(8), 0, dp(8));
        tvStatus.setTextSize(14);
        root.addView(tvStatus);

        root.addView(label("Your name"));
        etCollector = edit(prefs.getString("collector", ""), InputType.TYPE_CLASS_TEXT);
        root.addView(etCollector);

        root.addView(label("Where are you standing?"));
        spEnv = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, ENV_LABELS);
        spEnv.setAdapter(ad);
        root.addView(spEnv);

        root.addView(header("POINT MEASUREMENT (stand still)"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout c1 = new LinearLayout(this); c1.setOrientation(LinearLayout.VERTICAL);
        c1.addView(label("Point ID"));
        etPoint = edit(prefs.getString("next_point", "P01"), InputType.TYPE_CLASS_TEXT);
        c1.addView(etPoint);
        LinearLayout c2 = new LinearLayout(this); c2.setOrientation(LinearLayout.VERTICAL);
        c2.addView(label("Seconds"));
        etDuration = edit("30", InputType.TYPE_CLASS_NUMBER);
        c2.addView(etDuration);
        row.addView(c1, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
        row.addView(c2, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);
        btnPoint = new Button(this);
        btnPoint.setText("Start point");
        btnPoint.setOnClickListener(v -> onPointClicked());
        root.addView(btnPoint);

        root.addView(header("WALK (route logging)"));
        root.addView(label("Route ID (e.g. GATE_TO_LIBRARY)"));
        etRoute = edit(prefs.getString("route", "R01"), InputType.TYPE_CLASS_TEXT);
        root.addView(etRoute);
        btnWalk = new Button(this);
        btnWalk.setText("Start walk");
        btnWalk.setOnClickListener(v -> onWalkClicked());
        root.addView(btnWalk);

        root.addView(header("DATA"));
        btnExport = new Button(this);
        btnExport.setText("Save to Downloads + Share CSV");
        btnExport.setOnClickListener(v -> exportAndShare());
        root.addView(btnExport);
        btnNewSession = new Button(this);
        btnNewSession.setText("Start new session file");
        btnNewSession.setOnClickListener(v -> {
            if (!"idle".equals(mode)) { toast("Stop the current measurement first"); return; }
            closeSessionFile();
            sessionFile = null;
            rowsWritten = 0;
            pointsDone = 0;
            tvLog.setText("");
            toast("A new file will start with the next measurement");
        });
        root.addView(btnNewSession);

        root.addView(header("LOG"));
        tvLog = new TextView(this);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextSize(12);
        root.addView(tvLog);

        TextView help = new TextView(this);
        help.setPadding(0, dp(16), 0, 0);
        help.setTextSize(12);
        help.setText("Tips: hold the phone at chest height (~1.5 m), screen up, don't cover the top. "
                + "Keep this app OPEN while logging (screen stays on). Wait until GPS is better than ±10 m "
                + "before starting a point. Mobile data ON, Wi-Fi can stay on, airplane mode OFF.");
        root.addView(help);

        setContentView(scroll);
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setPadding(0, dp(6), 0, 0);
        return t;
    }

    private TextView header(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(18), 0, dp(2));
        return t;
    }

    private EditText edit(String val, int type) {
        EditText e = new EditText(this);
        e.setText(val);
        e.setInputType(type);
        e.setSingleLine(true);
        return e;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void beep(int times) {
        if (tone == null) return;
        for (int i = 0; i < times; i++) {
            handler.postDelayed(() -> { try { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 200); } catch (Exception ignored) { } }, i * 350L);
        }
    }

    // ------------------------------------------------------------------ actions

    private void onPointClicked() {
        if (!hasLocationPerm()) { toast("Location permission needed"); return; }
        if ("point".equals(mode)) { finishPoint(true); return; }
        if (!"idle".equals(mode)) { toast("Stop the walk first"); return; }
        String collector = etCollector.getText().toString().trim();
        if (collector.isEmpty()) { toast("Enter your name first"); return; }
        String pid = etPoint.getText().toString().trim();
        if (pid.isEmpty()) { toast("Enter a point ID"); return; }
        int secs;
        try { secs = Math.max(5, Integer.parseInt(etDuration.getText().toString().trim())); } catch (NumberFormatException e) { secs = 30; }
        if (lastLoc == null || !lastLoc.hasAccuracy() || lastLoc.getAccuracy() > GOOD_GPS_M) {
            toast("Warning: GPS is not accurate yet (want < ±10 m). Logging anyway.");
        }
        if (!ensureSessionFile()) return;
        curPointId = pid;
        curEnv = ENV_CODES[spEnv.getSelectedItemPosition()];
        pointRsrp.clear();
        pointAcc.clear();
        pointRat = "";
        pointPci = "";
        pointEndElapsed = SystemClock.elapsedRealtime() + secs * 1000L;
        mode = "point";
        btnPoint.setText("Stop point early");
        btnWalk.setEnabled(false);
        beep(1);
    }

    private void finishPoint(boolean early) {
        mode = "idle";
        btnPoint.setText("Start point");
        btnWalk.setEnabled(true);
        flush();
        pointsDone++;
        String summary;
        if (pointRsrp.isEmpty()) {
            summary = curPointId + " [" + curEnv + "]  NO SIGNAL SAMPLES (no 5G/LTE reading)";
        } else {
            double m = 0; for (double d : pointRsrp) m += d; m /= pointRsrp.size();
            double s = 0; for (double d : pointRsrp) s += (d - m) * (d - m); s = Math.sqrt(s / pointRsrp.size());
            float a = 0; for (float f : pointAcc) a += f; a = pointAcc.isEmpty() ? -1 : a / pointAcc.size();
            summary = String.format(Locale.US, "%s [%s] %s PCI %s  RSRP %.1f dBm (sd %.1f, n=%d)  GPS ±%.0f m%s",
                    curPointId, curEnv, pointRat, pointPci, m, s, pointRsrp.size(), a, early ? "  (stopped early)" : "");
        }
        tvLog.setText(summary + "\n" + tvLog.getText());
        String next = incrementId(curPointId);
        etPoint.setText(next);
        prefs.edit().putString("next_point", next).putString("collector", etCollector.getText().toString().trim()).apply();
        beep(2);
    }

    private void onWalkClicked() {
        if (!hasLocationPerm()) { toast("Location permission needed"); return; }
        if ("walk".equals(mode)) {
            mode = "idle";
            btnWalk.setText("Start walk");
            btnPoint.setEnabled(true);
            flush();
            tvLog.setText("Walk " + curRouteId + " saved\n" + tvLog.getText());
            prefs.edit().putString("route", incrementId(curRouteId)).apply();
            etRoute.setText(incrementId(curRouteId));
            beep(2);
            return;
        }
        if (!"idle".equals(mode)) { toast("Finish the point first"); return; }
        String collector = etCollector.getText().toString().trim();
        if (collector.isEmpty()) { toast("Enter your name first"); return; }
        String rid = etRoute.getText().toString().trim();
        if (rid.isEmpty()) { toast("Enter a route ID"); return; }
        if (!ensureSessionFile()) return;
        curRouteId = rid;
        curEnv = ENV_CODES[spEnv.getSelectedItemPosition()];
        mode = "walk";
        btnWalk.setText("Stop walk");
        btnPoint.setEnabled(false);
        beep(1);
    }

    private static String incrementId(String id) {
        Matcher m = Pattern.compile("^(.*?)(\\d+)$").matcher(id);
        if (!m.matches()) return id + "_2";
        String digits = m.group(2);
        long n = Long.parseLong(digits) + 1;
        String num = String.valueOf(n);
        while (num.length() < digits.length()) num = "0" + num;
        return m.group(1) + num;
    }

    // ------------------------------------------------------------------ sampling

    private void poll() {
        if (!hasLocationPerm()) return;
        if ("point".equals(mode) && SystemClock.elapsedRealtime() >= pointEndElapsed) {
            finishPoint(false);
        }
        try {
            tm.requestCellInfoUpdate(getMainExecutor(), new TelephonyManager.CellInfoCallback() {
                @Override
                public void onCellInfo(List<CellInfo> cellInfo) {
                    handleSample(cellInfo);
                }

                @Override
                public void onError(int errorCode, Throwable detail) {
                    handleSample(cachedCellInfo());
                }
            });
        } catch (SecurityException e) {
            tvStatus.setText("Permission problem: " + e.getMessage());
        } catch (Exception e) {
            handleSample(cachedCellInfo());
        }
    }

    private List<CellInfo> cachedCellInfo() {
        try {
            List<CellInfo> l = tm.getAllCellInfo();
            return l == null ? new ArrayList<>() : l;
        } catch (SecurityException e) {
            return new ArrayList<>();
        }
    }

    private void handleSample(List<CellInfo> cells) {
        if (cells == null) cells = new ArrayList<>();
        long nowMs = System.currentTimeMillis();
        List<Map<String, String>> rows = new ArrayList<>();

        // Serving-cell candidates for the live display / point summary
        Map<String, String> servingNr = null, servingLte = null, sigNr = null, sigLte = null;

        for (CellInfo ci : cells) {
            Map<String, String> r = null;
            if (ci instanceof CellInfoNr) {
                r = baseRow(nowMs);
                CellIdentityNr id = (CellIdentityNr) ((CellInfoNr) ci).getCellIdentity();
                CellSignalStrengthNr s = (CellSignalStrengthNr) ((CellInfoNr) ci).getCellSignalStrength();
                r.put("rat", "NR");
                r.put("pci", iv(id.getPci()));
                r.put("arfcn", iv(id.getNrarfcn()));
                r.put("tac", iv(id.getTac()));
                long nci = id.getNci();
                r.put("cell_id", nci == CellInfo.UNAVAILABLE_LONG ? "" : String.valueOf(nci));
                r.put("mcc", nz(id.getMccString()));
                r.put("mnc", nz(id.getMncString()));
                if (Build.VERSION.SDK_INT >= 30) r.put("bands", joinBands(id.getBands()));
                putNrSignal(r, s);
                if (ci.isRegistered() && servingNr == null) servingNr = r;
            } else if (ci instanceof CellInfoLte) {
                r = baseRow(nowMs);
                CellIdentityLte id = ((CellInfoLte) ci).getCellIdentity();
                CellSignalStrengthLte s = ((CellInfoLte) ci).getCellSignalStrength();
                r.put("rat", "LTE");
                r.put("pci", iv(id.getPci()));
                r.put("arfcn", iv(id.getEarfcn()));
                r.put("tac", iv(id.getTac()));
                r.put("cell_id", iv(id.getCi()));
                r.put("mcc", nz(id.getMccString()));
                r.put("mnc", nz(id.getMncString()));
                if (Build.VERSION.SDK_INT >= 30) r.put("bands", joinBands(id.getBands()));
                putLteSignal(r, s);
                if (ci.isRegistered() && servingLte == null) servingLte = r;
            }
            if (r != null) {
                r.put("source", "cellinfo");
                r.put("registered", ci.isRegistered() ? "1" : "0");
                long tsMs = Build.VERSION.SDK_INT >= 30 ? ci.getTimestampMillis() : ci.getTimeStamp() / 1_000_000L;
                long age = SystemClock.elapsedRealtime() - tsMs;
                r.put("cellinfo_age_ms", (age >= 0 && age < 3_600_000L) ? String.valueOf(age) : "");
                rows.add(r);
            }
        }

        // SignalStrength gives the NR leg in 5G NSA (e.g. Airtel) even when CellInfoNr is missing.
        try {
            SignalStrength ss = tm.getSignalStrength();
            if (ss != null) {
                for (CellSignalStrength cs : ss.getCellSignalStrengths()) {
                    Map<String, String> r = null;
                    if (cs instanceof CellSignalStrengthNr) {
                        r = baseRow(nowMs);
                        r.put("rat", "NR");
                        putNrSignal(r, (CellSignalStrengthNr) cs);
                        if (sigNr == null) sigNr = r;
                    } else if (cs instanceof CellSignalStrengthLte) {
                        r = baseRow(nowMs);
                        r.put("rat", "LTE");
                        putLteSignal(r, (CellSignalStrengthLte) cs);
                        if (sigLte == null) sigLte = r;
                    }
                    if (r != null) {
                        r.put("source", "sigstr");
                        rows.add(r);
                    }
                }
            }
        } catch (Exception ignored) { }

        // Pick the primary reading: NR serving cell > NR from SignalStrength > LTE serving cell
        Map<String, String> primary = null;
        if (servingNr != null && !servingNr.get("rsrp_dbm").isEmpty()) primary = servingNr;
        else if (sigNr != null && !sigNr.get("rsrp_dbm").isEmpty()) {
            // Copy so the logged SignalStrength row is not modified
            primary = new LinkedHashMap<>(sigNr);
            if (servingNr != null) primary.put("pci", servingNr.get("pci"));
        } else if (servingLte != null && !servingLte.get("rsrp_dbm").isEmpty()) primary = servingLte;
        else if (sigLte != null && !sigLte.get("rsrp_dbm").isEmpty()) primary = sigLte;

        boolean logging = "point".equals(mode) || "walk".equals(mode);
        if (logging) {
            for (Map<String, String> r : rows) writeRow(r);
            if (rows.isEmpty()) writeRow(baseRow(nowMs)); // keep GPS track even with no signal
            if ("point".equals(mode) && primary != null) {
                try {
                    pointRsrp.add(Double.parseDouble(primary.get("rsrp_dbm")));
                    pointRat = primary.get("rat");
                    pointPci = primary.get("pci").isEmpty() ? "?" : primary.get("pci");
                    if (lastLoc != null && lastLoc.hasAccuracy()) pointAcc.add(lastLoc.getAccuracy());
                } catch (NumberFormatException ignored) { }
            }
            if (rowsWritten % 10 == 0) flush();
        }
        updateLive(primary, cells.size());
    }

    private void putNrSignal(Map<String, String> r, CellSignalStrengthNr s) {
        r.put("rsrp_dbm", iv(s.getSsRsrp()));
        r.put("rsrq_db", iv(s.getSsRsrq()));
        r.put("sinr_db", iv(s.getSsSinr()));
        r.put("csi_rsrp_dbm", iv(s.getCsiRsrp()));
        r.put("csi_rsrq_db", iv(s.getCsiRsrq()));
        r.put("csi_sinr_db", iv(s.getCsiSinr()));
    }

    private void putLteSignal(Map<String, String> r, CellSignalStrengthLte s) {
        r.put("rsrp_dbm", iv(s.getRsrp()));
        r.put("rsrq_db", iv(s.getRsrq()));
        r.put("sinr_db", iv(s.getRssnr()));
        r.put("rssi_dbm", iv(s.getRssi()));
        r.put("cqi", iv(s.getCqi()));
        r.put("timing_advance", iv(s.getTimingAdvance()));
    }

    private Map<String, String> baseRow(long nowMs) {
        Map<String, String> r = new LinkedHashMap<>();
        for (String h : HEADER) r.put(h, "");
        r.put("session_id", sessionId == null ? "" : sessionId);
        r.put("collector", etCollector.getText().toString().trim());
        r.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        r.put("android_sdk", String.valueOf(Build.VERSION.SDK_INT));
        r.put("operator", nz(tm.getNetworkOperatorName()));
        r.put("mode", mode);
        r.put("point_id", "point".equals(mode) ? curPointId : "");
        r.put("route_id", "walk".equals(mode) ? curRouteId : "");
        r.put("env_tag", "idle".equals(mode) ? "" : curEnv);
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        r.put("utc_iso", f.format(new Date(nowMs)));
        r.put("unix_ms", String.valueOf(nowMs));
        if (lastLoc != null) {
            r.put("lat", String.format(Locale.US, "%.7f", lastLoc.getLatitude()));
            r.put("lon", String.format(Locale.US, "%.7f", lastLoc.getLongitude()));
            if (lastLoc.hasAltitude()) r.put("alt_m", String.format(Locale.US, "%.1f", lastLoc.getAltitude()));
            if (lastLoc.hasAccuracy()) r.put("gps_acc_m", String.format(Locale.US, "%.1f", lastLoc.getAccuracy()));
            if (lastLoc.hasVerticalAccuracy()) r.put("gps_vacc_m", String.format(Locale.US, "%.1f", lastLoc.getVerticalAccuracyMeters()));
            if (lastLoc.hasSpeed()) r.put("speed_mps", String.format(Locale.US, "%.2f", lastLoc.getSpeed()));
            long age = (SystemClock.elapsedRealtimeNanos() - lastLoc.getElapsedRealtimeNanos()) / 1_000_000L;
            r.put("gps_age_ms", String.valueOf(age));
        }
        r.put("data_net_type", dataNetType());
        r.put("override_net_type", overrideName(overrideNetType));
        return r;
    }

    private String dataNetType() {
        if (!hasPhonePerm()) return "";
        try {
            int t = tm.getDataNetworkType();
            if (t == TelephonyManager.NETWORK_TYPE_NR) return "NR";
            if (t == TelephonyManager.NETWORK_TYPE_LTE) return "LTE";
            if (t == TelephonyManager.NETWORK_TYPE_UNKNOWN) return "UNKNOWN";
            return "TYPE_" + t;
        } catch (SecurityException e) {
            return "";
        }
    }

    private static String overrideName(int t) {
        switch (t) {
            case 0: return "NONE";
            case 1: return "LTE_CA";
            case 2: return "LTE_ADV_PRO";
            case 3: return "NR_NSA";
            case 4: return "NR_NSA_MMWAVE";
            case 5: return "NR_ADVANCED";
            default: return "";
        }
    }

    private static String iv(int v) {
        return v == CellInfo.UNAVAILABLE ? "" : String.valueOf(v);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String joinBands(int[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) { if (i > 0) sb.append(';'); sb.append(b[i]); }
        return sb.toString();
    }

    private void updateLive(Map<String, String> p, int nCells) {
        StringBuilder sb = new StringBuilder();
        String net = dataNetType();
        String ov = overrideName(overrideNetType);
        sb.append("Network: ").append(nz(tm.getNetworkOperatorName())).append("  ")
                .append(net.isEmpty() ? "?" : net).append(ov.isEmpty() || ov.equals("NONE") ? "" : " (" + ov + ")").append('\n');
        if (p == null) {
            sb.append("Signal : no 5G/LTE reading\n");
        } else {
            sb.append(String.format(Locale.US, "Serving: %s  PCI %s  ARFCN %s\n", p.get("rat"),
                    p.get("pci").isEmpty() ? "?" : p.get("pci"), p.get("arfcn").isEmpty() ? "?" : p.get("arfcn")));
            sb.append(String.format(Locale.US, "RSRP %s dBm   RSRQ %s dB   SINR %s dB\n",
                    dash(p.get("rsrp_dbm")), dash(p.get("rsrq_db")), dash(p.get("sinr_db"))));
        }
        sb.append("Cells heard: ").append(nCells).append('\n');
        if (lastLoc == null) {
            sb.append("GPS    : waiting for fix...\n");
        } else {
            sb.append(String.format(Locale.US, "GPS    : %.6f, %.6f  ±%.0f m %s\n", lastLoc.getLatitude(), lastLoc.getLongitude(),
                    lastLoc.getAccuracy(), lastLoc.getAccuracy() <= GOOD_GPS_M ? "OK" : "<< WAIT"));
        }
        if ("point".equals(mode)) {
            long left = Math.max(0, (pointEndElapsed - SystemClock.elapsedRealtime()) / 1000);
            sb.append(String.format(Locale.US, ">> POINT %s  %d s left  (%d samples)\n", curPointId, left, pointRsrp.size()));
        } else if ("walk".equals(mode)) {
            sb.append(">> WALKING ").append(curRouteId).append("  (logging)\n");
        } else {
            sb.append(">> idle (not logging)\n");
        }
        tvLive.setText(sb.toString());
        tvStatus.setText(sessionFile == null ? "No data recorded yet."
                : String.format(Locale.US, "File: %s   rows: %d   points: %d", sessionFile.getName(), rowsWritten, pointsDone));
    }

    private static String dash(String s) {
        return (s == null || s.isEmpty()) ? "-" : s;
    }

    // ------------------------------------------------------------------ files

    private boolean ensureSessionFile() {
        if (out != null) return true;
        try {
            String collector = etCollector.getText().toString().trim().replaceAll("[^A-Za-z0-9_-]", "_");
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            sessionId = collector + "_" + stamp;
            File dir = new File(getExternalFilesDir(null), "sessions");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            sessionFile = new File(dir, "atlas_" + sessionId + ".csv");
            out = new BufferedWriter(new FileWriter(sessionFile, true));
            out.write(String.join(",", HEADER));
            out.newLine();
            rowsWritten = 0;
            prefs.edit().putString("collector", etCollector.getText().toString().trim()).apply();
            return true;
        } catch (IOException e) {
            toast("Cannot create file: " + e.getMessage());
            out = null;
            return false;
        }
    }

    private void writeRow(Map<String, String> r) {
        if (out == null) return;
        r.put("session_id", sessionId);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < HEADER.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(csv(r.get(HEADER[i])));
        }
        try {
            out.write(sb.toString());
            out.newLine();
            rowsWritten++;
        } catch (IOException e) {
            tvStatus.setText("Write error: " + e.getMessage());
        }
    }

    private static String csv(String v) {
        if (v == null) return "";
        if (v.contains(",") || v.contains("\"") || v.contains("\n")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    private void flush() {
        if (out == null) return;
        try { out.flush(); } catch (IOException ignored) { }
    }

    private void closeSessionFile() {
        if (out == null) return;
        try { out.flush(); out.close(); } catch (IOException ignored) { }
        out = null;
    }

    private void exportAndShare() {
        if (sessionFile == null || !sessionFile.exists()) { toast("Nothing recorded yet"); return; }
        if (!"idle".equals(mode)) { toast("Stop the current measurement first"); return; }
        flush();
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, sessionFile.getName());
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ATLAS");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("MediaStore insert failed");
            try (InputStream in = new FileInputStream(sessionFile);
                 OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("cannot open output");
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            toast("Saved to Downloads/ATLAS/" + sessionFile.getName());
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/csv");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "ATLAS field data " + sessionFile.getName());
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Send CSV to..."));
        } catch (Exception e) {
            toast("Export failed: " + e.getMessage());
        }
    }
}
