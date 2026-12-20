package com.c3.control;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Wi-Fi radar page (app side only - uses the reports the boards already send every 0.5 s per link:
 * wander, jitter, RSSI mean/std and 16 sub-channel amplitudes).
 *
 * Detection, from open-source CSI work:
 *  - ESPectre (francescopace/espectre): "spatial turbulence" = spread of the sub-channel amplitudes,
 *    and Moving Variance Segmentation (MVS) = how much that turbulence changes over a few seconds,
 *    compared with a calibrated quiet baseline.
 *  - Espressif esp-csi / esp-radar: waveform wander (drift from a reference) and jitter (short-term change).
 *  - Plus frame-to-frame sub-channel change, which reacts to very small movements.
 * Each feature is turned into "how many times above its quiet noise" with a robust baseline
 * (median / MAD), spikes are removed with a Hampel filter, and a hit filter (on after 2, off after 6)
 * stops flicker. Four levels: still, tiny movement, motion, strong motion.
 *
 * Dashboard: big zoomable chart (pinch / drag / double-tap, 15 s .. 30 min), feature chips,
 * per-link selector, sub-channel waterfall synced to the chart, room map, link cards, events.
 */
class RadarPage {
    final MainActivity a;
    LinearLayout boardBox, linksBox;
    TextView tStatus, tBig, tScore, tActivity, tBreath, tEvents, tSens, tChartInfo;
    Button bLinkSel, bPause, bY;
    LevelBar level;
    RoomMap map;
    Chart chart;
    Waterfall fall;
    SeekBar sens;
    CheckBox cVib, cTiny;
    final Set<String> selected = new LinkedHashSet<>();
    final Map<String, Link> links = new LinkedHashMap<>();
    final Map<String, String> nicks = new HashMap<>();
    final List<String> events = new ArrayList<>();
    final Ring room = new Ring(CAP, 2, 0);     // room level: score, limit
    int rate;
    boolean running = false, calibrating = false;
    long lastRefresh = 0, lastMotion = 0, lastTinyEvent = 0;
    String state = "STILL";
    String boardsSig = "";
    String chartLink = "";                     // "" = whole room
    FastRadar fast;
    final boolean[] show = {true, true, true, true, false, false};   // score, turbulence MVS, change, wander, jitter, rssi std

    static final int CAP = 3600;               // 30 min at 2 reports / s
    static final int F_SCORE = 0, F_MVS = 1, F_DAMP = 2, F_W = 3, F_J = 4, F_RSTD = 5, NF = 6;
    static final String[] FNAME = {"Score", "Turbulence", "Change", "Wander", "Jitter", "RSSI var"};
    static final int[] FCOL = {Color.rgb(96, 170, 255), Color.rgb(80, 220, 120), Color.rgb(255, 210, 80),
            Color.rgb(200, 140, 255), Color.rgb(255, 130, 170), Color.rgb(140, 220, 230)};
    static final float[] WEIGHT = {0, 0.35f, 0.30f, 0.25f, 0.10f, 0f};

    // ================================================================
    //  Time-stamped ring buffer
    // ================================================================
    static class Ring {
        final long[] t;
        final float[][] v;
        final float[][] amp;
        int n = 0, head = 0;   // head = next write

        Ring(int cap, int nv, int nAmp) {
            t = new long[cap];
            v = new float[cap][nv];
            amp = nAmp > 0 ? new float[cap][] : null;
        }

        int cap() { return t.length; }
        int idx(int i) { return (head - n + i + cap()) % cap(); }     // i = 0 oldest .. n-1 newest
        long time(int i) { return t[idx(i)]; }
        float val(int i, int k) { return v[idx(i)][k]; }
        float[] amp(int i) { return amp == null ? null : amp[idx(i)]; }

        void add(long time, float[] vals, float[] a) {
            t[head] = time;
            System.arraycopy(vals, 0, v[head], 0, vals.length);
            if (amp != null) amp[head] = a;
            head = (head + 1) % cap();
            n = Math.min(cap(), n + 1);
        }

        /** first index with time >= t0 */
        int from(long t0) {
            int lo = 0, hi = n;
            while (lo < hi) { int m = (lo + hi) >>> 1; if (time(m) < t0) lo = m + 1; else hi = m; }
            return lo;
        }
    }

    // ================================================================
    //  One link (tx -> rx) with its detector
    // ================================================================
    static class Link {
        String key, tx, rx;
        TextView title, stats;
        Spark spark;
        final Ring ring = new Ring(CAP, NF, 1);
        // robust per-feature baseline (median-like centre + noise scale)
        final float[] base = new float[NF], noise = new float[NF];
        boolean based = false, fan = false, ignored = false;
        final List<float[]> calib = new ArrayList<>(), pendingRaw = new ArrayList<>();
        float[] baseAmp;
        // recent raw values for MVS and the Hampel filter
        final float[] turbHist = new float[6];
        int turbN = 0;
        final float[][] rawHist = new float[NF][7];
        int rawN = 0;
        float[] lastAmp;
        float score = 0, smooth = 0, thr = 0;
        long last = 0, aboveSince = 0;
        int hitsOn = 0, hitsOff = 0, belowCount = 0;
        boolean motion = false;

        float ratio() { return thr > 0 ? smooth / thr : 0; }
    }

    RadarPage(MainActivity a) { this.a = a; }

    // ================================================================
    //  UI
    // ================================================================
    View build() {
        rate = a.prefs.getInt("radarRate", 20);
        for (String s : a.prefs.getString("radarIds", "").split(",")) if (!s.isEmpty()) selected.add(s);
        for (int i = 0; i < NF; i++) show[i] = a.prefs.getBoolean("rshow" + i, show[i]);

        LinearLayout p = a.vbox();
        p.setPadding(a.dp(12), 0, a.dp(12), a.dp(24));

        // --- boards and start/stop
        LinearLayout c1 = a.group(p, "Boards in the radar");
        c1.addView(a.text("Pick 2 or more boards. Put them 2-5 m apart with the area to watch between them, at chest height, away from fans.", 12, false, MainActivity.DIM));
        boardBox = a.vbox();
        c1.addView(boardBox);
        c1.addView(a.row(
                a.pill("10 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(10)),
                a.pill("20 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(20)),
                a.pill("50 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(50))));
        c1.addView(a.text("More pings per second = finer detail for tiny movement (50 Hz is best for breathing / fingers).", 11, false, MainActivity.DIM));
        c1.addView(a.row(
                a.pill("▶ Start radar", MainActivity.GREEN, Color.BLACK, v -> start()),
                a.pill("■ Stop", MainActivity.RED, Color.BLACK, v -> stop())));
        tStatus = a.text("Radar off", 13, false, MainActivity.DIM);
        c1.addView(tStatus);
        c1.addView(a.row(a.pill("☁ Online radar (from anywhere)", MainActivity.BLUE, Color.WHITE, v -> new OnlineRadar(a).open())));
        c1.addView(a.row(a.pill("🚀 Fast radar · full screen · 3D (phone hotspot)", MainActivity.ORANGE, Color.BLACK, v -> {
            if (fast == null) fast = new FastRadar(a, this);
            fast.open();
        })));
        c1.addView(a.text("Fast radar: boards join this phone's hotspot and stream every Wi-Fi measurement to the phone, "
                + "which does the heavy maths (spectrogram, breathing, 3D room). Firmware 3.20+.", 11, false, MainActivity.DIM));

        // --- live state
        LinearLayout c2 = a.group(p, "Room");
        tBig = a.text("—", 30, true, MainActivity.DIM);
        tBig.setGravity(Gravity.CENTER);
        c2.addView(tBig);
        tScore = a.text("", 13, false, MainActivity.DIM);
        tScore.setGravity(Gravity.CENTER);
        c2.addView(tScore);
        level = new LevelBar(a);
        c2.addView(level, new LinearLayout.LayoutParams(-1, a.dp(22)));
        tActivity = a.text("", 14, false, MainActivity.TXT);
        tActivity.setGravity(Gravity.CENTER);
        c2.addView(tActivity);
        tBreath = a.text("", 13, false, MainActivity.ACC);
        tBreath.setGravity(Gravity.CENTER);
        c2.addView(tBreath);
        tSens = a.text("", 13, false, MainActivity.TXT);
        c2.addView(tSens);
        sens = new SeekBar(a);
        sens.setMax(9);
        sens.setProgress(a.prefs.getInt("radarSens", 6) - 1);
        sens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int v, boolean user) { a.prefs.edit().putInt("radarSens", v + 1).apply(); showSens(); }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        c2.addView(sens);
        showSens();
        c2.addView(a.row(a.pill("Calibrate (15 s, room empty & still)", MainActivity.BLUE, Color.WHITE, v -> calibrate())));
        c2.addView(a.text("Calibrate first - tiny movement needs a clean quiet baseline. If a fan or AC is normally on, keep it on while calibrating.", 12, false, MainActivity.DIM));
        cTiny = a.check("Show tiny movement (fingers, typing, breathing-size)", "radarTiny", true);
        c2.addView(cTiny);
        cVib = a.check("Vibrate when motion starts", "radarVib", true);
        c2.addView(cVib);

        // --- zoomable chart + waterfall
        LinearLayout cg = a.group(p, "Live chart");
        cg.addView(a.text("Pinch to zoom time · drag to scroll back · double-tap = live. Values are \"× quiet noise\": 1 = normal background.", 12, false, MainActivity.DIM));
        bLinkSel = a.pill("Link: whole room ▾", MainActivity.CARD2, MainActivity.TXT, v -> nextLink());
        bPause = a.pill("⏸ Pause", MainActivity.CARD2, MainActivity.TXT, v -> { chart.setLive(!chart.live); });
        bY = a.pill("Y: auto", MainActivity.CARD2, MainActivity.TXT, v -> { chart.logY = !chart.logY; bY.setText(chart.logY ? "Y: log" : "Y: auto"); chart.invalidate(); });
        cg.addView(a.row(bLinkSel));
        cg.addView(a.row(
                a.pill("15s", MainActivity.CARD2, MainActivity.TXT, v -> chart.setSpan(15_000)),
                a.pill("1m", MainActivity.CARD2, MainActivity.TXT, v -> chart.setSpan(60_000)),
                a.pill("5m", MainActivity.CARD2, MainActivity.TXT, v -> chart.setSpan(300_000)),
                a.pill("30m", MainActivity.CARD2, MainActivity.TXT, v -> chart.setSpan(1_800_000))));
        cg.addView(a.row(bPause, bY));
        LinearLayout chips = new LinearLayout(a);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < NF; i++) {
            final int k = i;
            TextView t = a.text(FNAME[i], 11, true, show[i] ? Color.BLACK : FCOL[i]);
            t.setGravity(Gravity.CENTER);
            t.setPadding(a.dp(4), a.dp(5), a.dp(4), a.dp(5));
            t.setBackground(chipBg(i));
            t.setOnClickListener(v -> {
                show[k] = !show[k];
                a.prefs.edit().putBoolean("rshow" + k, show[k]).apply();
                ((TextView) v).setTextColor(show[k] ? Color.BLACK : FCOL[k]);
                v.setBackground(chipBg(k));
                chart.invalidate();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.setMargins(a.dp(2), a.dp(4), a.dp(2), a.dp(4));
            chips.addView(t, lp);
        }
        cg.addView(chips);
        chart = new Chart(a, this);
        cg.addView(chart, new LinearLayout.LayoutParams(-1, a.dp(260)));
        tChartInfo = a.text("", 11, false, MainActivity.DIM);
        cg.addView(tChartInfo);
        cg.addView(a.text("Sub-channel waterfall (same time window): each row is one Wi-Fi sub-channel, colour = change from the quiet level. "
                + "Blue/red stripes = something moved; a calm grey picture = still.", 11, false, MainActivity.DIM));
        fall = new Waterfall(a, this);
        cg.addView(fall, new LinearLayout.LayoutParams(-1, a.dp(120)));

        // --- room map
        LinearLayout cm = a.group(p, "Room map");
        cm.addView(a.text("Drag the dots to where your boards really are. Lines glow where movement crosses them; the circle is the likely spot.", 12, false, MainActivity.DIM));
        map = new RoomMap(a, this);
        cm.addView(map, new LinearLayout.LayoutParams(-1, a.dp(260)));

        // --- links
        LinearLayout c3 = a.group(p, "Links (signal between boards)");
        c3.addView(a.text("Each line between two boards is a sensor. Tap a card's chart button to open it in the big chart.", 12, false, MainActivity.DIM));
        linksBox = a.vbox();
        c3.addView(linksBox);

        LinearLayout c4 = a.group(p, "Events");
        tEvents = a.text("-", 13, false, MainActivity.TXT);
        tEvents.setTypeface(Typeface.MONOSPACE);
        c4.addView(tEvents);
        return a.scrollOf(p);
    }

    android.graphics.drawable.GradientDrawable chipBg(int k) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(a.dp(12));
        if (show[k]) g.setColor(FCOL[k]); else { g.setColor(MainActivity.CARD2); g.setStroke(a.dp(1), FCOL[k]); }
        return g;
    }

    int sensValue() { return a.prefs.getInt("radarSens", 6); }

    /** motion limit in "× quiet noise": sensitivity 10 -> 1.6, 1 -> 9.7 */
    float limit() { return 10.6f - 0.9f * sensValue(); }

    void showSens() {
        if (tSens != null) tSens.setText(String.format(Locale.US, "Sensitivity: %d / 10  ·  motion at %.1f× noise, tiny at %.1f×", sensValue(), limit(), limit() * 0.45f));
    }

    void setRate(int r) {
        rate = r;
        a.prefs.edit().putInt("radarRate", r).apply();
        a.toast("Ping rate " + r + " per second" + (running ? " - press Start again to apply" : ""));
    }

    String name(String id) {
        String n = nicks.get(id);
        return n == null || n.isEmpty() || n.equals(id) ? id : n;
    }

    void nextLink() {
        List<String> keys = new ArrayList<>(links.keySet());
        keys.add(0, "");
        int i = keys.indexOf(chartLink);
        chartLink = keys.get((i + 1) % keys.size());
        showChartLink();
    }

    void showChartLink() {
        Link l = links.get(chartLink);
        bLinkSel.setText(l == null ? "Link: whole room ▾" : "Link: " + name(l.tx) + " → " + name(l.rx) + " ▾");
        chart.invalidate();
        fall.invalidate();
    }

    void updateBoards(JSONObject st) {
        List<String[]> boards = new ArrayList<>();
        boards.add(new String[]{st.optString("id"), st.optString("nick"), "this board"});
        JSONArray pa = st.optJSONArray("peers");
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject q = pa.optJSONObject(i);
            if (q == null) continue;
            nicks.put(q.optString("id"), q.optString("nick"));
            if ("lost".equals(q.optString("via"))) continue;
            boards.add(new String[]{q.optString("id"), q.optString("nick"), MainActivity.viaName(q.optString("via"))});
        }
        nicks.put(st.optString("id"), st.optString("nick"));
        StringBuilder sig = new StringBuilder();
        for (String[] b : boards) sig.append(b[0]).append(b[1]).append(b[2]).append(';');
        if (sig.toString().equals(boardsSig)) return;
        boardsSig = sig.toString();
        boardBox.removeAllViews();
        for (String[] b : boards) {
            CheckBox cb = new CheckBox(a);
            cb.setText(MainActivity.boardLabel(b[0], b[1]) + "  ·  " + b[2]);
            cb.setTextColor(MainActivity.TXT);
            cb.setChecked(selected.contains(b[0]));
            String id = b[0];
            cb.setOnCheckedChangeListener((v, on) -> {
                if (on) selected.add(id); else selected.remove(id);
                a.prefs.edit().putString("radarIds", String.join(",", selected)).apply();
                map.invalidate();
            });
            boardBox.addView(cb);
        }
        map.invalidate();
    }

    // ================================================================
    //  Start / stop / calibrate
    // ================================================================
    void start() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        if (selected.size() < 2) { a.toast("Pick at least 2 boards"); return; }
        a.send("RADAR on " + String.join(",", selected) + " " + rate);
        running = true;
        lastRefresh = System.currentTimeMillis();
        tStatus.setText("Starting radar on " + String.join(", ", selected) + "…");
        addEvent("radar started (" + String.join(", ", selected) + ", " + rate + " Hz)");
        map.invalidate();
    }

    void stop() {
        if (a.connected()) a.send("RADAR off");
        running = false;
        tStatus.setText("Radar off");
        addEvent("radar stopped");
        evaluate();
    }

    void tick() {
        long now = System.currentTimeMillis();
        if (running && a.connected() && now - lastRefresh > 60_000) {
            lastRefresh = now;
            a.send("RADAR on " + String.join(",", selected) + " " + rate);
        }
        if (running) evaluate();
    }

    void onState(JSONObject o) {
        if (fast != null) fast.onState(o);
        boolean on = o.optInt("on") == 1;
        String err = o.optString("err");
        if (on) {
            tStatus.setText("Radar ON · boards " + o.optString("ids").replace(",", ", ") + " · " + o.optInt("rate") + " Hz"
                    + (err.isEmpty() ? "" : "\n⚠ " + err));
            tStatus.setTextColor(err.isEmpty() ? MainActivity.GREEN : MainActivity.ORANGE);
        } else {
            tStatus.setText("Radar off" + (err.isEmpty() ? "" : " (" + err + ")"));
            tStatus.setTextColor(MainActivity.DIM);
        }
    }

    void calibrate() {
        if (links.isEmpty()) { a.toast("Start the radar first and wait for data"); return; }
        calibrating = true;
        for (Link l : links.values()) l.calib.clear();
        tBig.setText("CALIBRATING");
        tBig.setTextColor(MainActivity.ACC);
        tActivity.setText("leave the room or stay completely still for 15 s");
        addEvent("calibrating - keep the room still");
        a.ui.postDelayed(() -> {
            calibrating = false;
            int done = 0;
            for (Link l : links.values()) {
                if (l.calib.size() < 8) continue;
                setBaseline(l, l.calib);
                l.fan = false;
                l.aboveSince = 0;
                done++;
            }
            addEvent("calibration done (" + done + " links)");
            a.toast(done > 0 ? "Calibrated " + done + " links" : "Not enough data - is the radar running?");
        }, 15_000);
    }

    static float median(float[] x, int n) {
        float[] c = Arrays.copyOf(x, n);
        Arrays.sort(c);
        return n == 0 ? 0 : (n % 2 == 1 ? c[n / 2] : (c[n / 2 - 1] + c[n / 2]) / 2);
    }

    /** robust baseline: median as centre, 1.4826 × MAD as noise (with a floor so a dead-flat signal is not hair-trigger) */
    static void setBaseline(Link l, List<float[]> rows) {
        int n = rows.size();
        float[] col = new float[n];
        for (int k = 1; k < NF; k++) {
            for (int i = 0; i < n; i++) col[i] = rows.get(i)[k];
            float med = median(col, n);
            for (int i = 0; i < n; i++) col[i] = Math.abs(col[i] - med);
            float mad = median(col, n) * 1.4826f;
            l.base[k] = med;
            l.noise[k] = Math.max(mad, Math.max(Math.abs(med) * 0.08f, 1e-5f));
        }
        // quiet sub-channel shape for the waterfall
        int m = 0;
        float[] sum = null;
        for (int i = Math.max(0, l.ring.n - n); i < l.ring.n; i++) {
            float[] amp = l.ring.amp(i);
            if (amp == null) continue;
            if (sum == null) sum = new float[amp.length];
            if (amp.length != sum.length) continue;
            for (int b = 0; b < amp.length; b++) sum[b] += amp[b];
            m++;
        }
        if (sum != null && m > 0) { for (int b = 0; b < sum.length; b++) sum[b] /= m; l.baseAmp = sum; }
        l.based = true;
    }

    // ================================================================
    //  Data from the boards
    // ================================================================
    Link link(String tx, String rx) {
        String key = tx + " → " + rx;
        Link l = links.get(key);
        if (l != null) return l;
        l = new Link();
        l.key = key;
        l.tx = tx;
        l.rx = rx;
        l.ignored = a.prefs.getBoolean("ign_" + key, false);
        LinearLayout box = a.vbox();
        box.setBackground(a.round(MainActivity.CARD2, 14));
        box.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, a.dp(6), 0, a.dp(6));
        box.setLayoutParams(lp);
        l.title = a.text(key, 14, true, MainActivity.TXT);
        l.stats = a.text("", 12, false, MainActivity.DIM);
        l.spark = new Spark(a, l);
        box.addView(l.title);
        box.addView(l.stats);
        box.addView(l.spark, new LinearLayout.LayoutParams(-1, a.dp(56)));
        final Link fl = l;
        box.addView(a.row(
                a.pill("📈 Big chart", MainActivity.CARD, MainActivity.TXT, v -> { chartLink = fl.key; showChartLink(); a.toast("Showing " + name(fl.tx) + " → " + name(fl.rx) + " in the chart"); }),
                a.pill(l.ignored ? "Use link" : "Ignore (fan)", MainActivity.CARD, MainActivity.TXT, v -> {
                    fl.ignored = !fl.ignored;
                    a.prefs.edit().putBoolean("ign_" + fl.key, fl.ignored).apply();
                    ((Button) v).setText(fl.ignored ? "Use link" : "Ignore (fan)");
                    addEvent((fl.ignored ? "ignoring " : "using ") + fl.key);
                    evaluate();
                })));
        linksBox.addView(box);
        links.put(key, l);
        return l;
    }

    /** Hampel filter: replace a value that is > 3 MAD from the recent median (single spikes) */
    static float hampel(float[] h, int n, float x) {
        if (n < 5) return x;
        float med = median(h, n);
        float[] d = new float[n];
        for (int i = 0; i < n; i++) d[i] = Math.abs(h[i] - med);
        float mad = median(d, n) * 1.4826f;
        return (mad > 0 && Math.abs(x - med) > 3 * mad) ? med : x;
    }

    void onData(JSONObject o) {
        Link l = link(o.optString("tx"), o.optString("rx"));
        int n = o.optInt("n");
        long now = System.currentTimeMillis();
        l.last = now;
        if (n == 0) {
            l.stats.setText("no pings heard - same channel? board selected? Is CSI available?");
            return;
        }
        JSONArray amp = o.optJSONArray("amp");
        float[] col = null;
        if (amp != null && amp.length() > 0) {
            col = new float[amp.length()];
            for (int i = 0; i < col.length; i++) col[i] = (float) amp.optDouble(i);
        }

        // ---- raw features
        float[] raw = new float[NF];
        raw[F_W] = (float) o.optDouble("w");
        raw[F_J] = (float) o.optDouble("j");
        raw[F_RSTD] = (float) o.optDouble("rstd");
        if (col != null) {
            float m = 0, s = 0;
            for (float v : col) m += v;
            m /= col.length;
            for (float v : col) s += (v - m) * (v - m);
            float turb = m > 0 ? (float) Math.sqrt(s / col.length) / m : 0;    // spatial turbulence (ESPectre)
            System.arraycopy(l.turbHist, 1, l.turbHist, 0, l.turbHist.length - 1);
            l.turbHist[l.turbHist.length - 1] = turb;
            l.turbN = Math.min(l.turbHist.length, l.turbN + 1);
            float tm = 0, tv = 0;
            int tn = l.turbN, off = l.turbHist.length - tn;
            for (int i = off; i < l.turbHist.length; i++) tm += l.turbHist[i];
            tm /= tn;
            for (int i = off; i < l.turbHist.length; i++) tv += (l.turbHist[i] - tm) * (l.turbHist[i] - tm);
            raw[F_MVS] = (float) Math.sqrt(tv / tn);                           // moving variance (as std) of turbulence
            if (l.lastAmp != null && l.lastAmp.length == col.length && m > 0) {
                float d = 0;
                for (int b = 0; b < col.length; b++) d += Math.abs(col[b] - l.lastAmp[b]);
                raw[F_DAMP] = d / col.length / m;                              // frame-to-frame sub-channel change
            }
            l.lastAmp = col;
        }
        // ---- Hampel on the spiky features (wander / jitter / rssi)
        for (int k : new int[]{F_W, F_J, F_RSTD}) {
            float[] h = l.rawHist[k];
            float x = hampel(h, Math.min(l.rawN, h.length), raw[k]);
            System.arraycopy(h, 1, h, 0, h.length - 1);
            h[h.length - 1] = raw[k];
            raw[k] = x;
        }
        l.rawN++;
        if (calibrating) l.calib.add(raw.clone());
        if (!l.based) {                          // first guess (12 reports ≈ 6 s) until a real calibration
            l.pendingRaw.add(raw.clone());
            if (l.pendingRaw.size() >= 12) { setBaseline(l, l.pendingRaw); l.pendingRaw.clear(); }
        }

        // ---- score = weighted "× noise" of each feature above its quiet level
        float[] z = new float[NF];
        float s = 0;
        if (l.based) {
            for (int k = 1; k < NF; k++) {
                z[k] = Math.max(0, (raw[k] - l.base[k]) / l.noise[k]);
                s += WEIGHT[k] * z[k];
            }
            // one strongly reacting feature should count even if the others are quiet
            float mx = 0;
            for (int k = 1; k < 5; k++) mx = Math.max(mx, z[k]);
            s = Math.max(s, mx * 0.6f);
        }
        z[F_SCORE] = s;
        l.score = s;
        l.smooth = l.smooth * 0.5f + s * 0.5f;
        float T = limit();
        l.thr = T;

        // ---- hit filter + fan / machine learning + slow baseline follow when quiet
        if (!calibrating && l.based) {
            if (l.smooth >= T) { l.hitsOn++; l.hitsOff = 0; } else { l.hitsOff++; l.hitsOn = 0; }
            if (!l.motion && l.hitsOn >= 2) l.motion = true;
            if (l.motion && l.hitsOff >= 6 && l.smooth < T * 0.7f) l.motion = false;

            if (l.smooth < T * 0.35f) {
                l.aboveSince = 0;
                for (int k = 1; k < NF; k++) {
                    l.base[k] += 0.01f * (raw[k] - l.base[k]);
                    l.noise[k] = Math.max(l.noise[k] * 0.995f + Math.abs(raw[k] - l.base[k]) * 1.25f * 0.005f, Math.max(Math.abs(l.base[k]) * 0.08f, 1e-5f));
                }
                if (l.baseAmp != null && col != null && col.length == l.baseAmp.length)
                    for (int b = 0; b < col.length; b++) l.baseAmp[b] += 0.01f * (col[b] - l.baseAmp[b]);
            } else if (l.smooth >= T) {
                if (l.aboveSince == 0) l.aboveSince = now;
                else if (now - l.aboveSince > 60_000) {
                    // raised for a minute and steady -> fan / machine, not a person: learn it as background
                    long t0 = now - 60_000;
                    int i0 = l.ring.from(t0);
                    float m = 0, v = 0;
                    int c = l.ring.n - i0;
                    for (int i = i0; i < l.ring.n; i++) m += l.ring.val(i, F_SCORE);
                    if (c > 10) {
                        m /= c;
                        for (int i = i0; i < l.ring.n; i++) v += (l.ring.val(i, F_SCORE) - m) * (l.ring.val(i, F_SCORE) - m);
                        v = (float) Math.sqrt(v / c);
                        if (m > 0 && v / m < 0.3f) {
                            List<float[]> rows = new ArrayList<>();
                            for (int i = i0; i < l.ring.n; i++) {
                                float[] r = new float[NF];
                                for (int k = 1; k < NF; k++) r[k] = l.base[k] + l.ring.val(i, k) * l.noise[k];   // back to raw units
                                rows.add(r);
                            }
                            setBaseline(l, rows);
                            if (!l.fan) addEvent("⚙ steady background on " + name(l.tx) + " → " + name(l.rx) + " (fan / machine?) - learned");
                            l.fan = true;
                        }
                    }
                    l.aboveSince = 0;
                }
            }
        }

        l.ring.add(now, z, col);
        l.spark.invalidate();
        l.stats.setText(String.format(Locale.US, "%d pings/s · RSSI %.1f ±%.1f dBm · score %.1f× (limit %.1f×)%s%s%s",
                n * 2, o.optDouble("rssi"), o.optDouble("rstd"), l.smooth, T,
                l.based ? "" : " · learning quiet level…", l.fan ? " · ⚙ fan/machine" : "", l.ignored ? " · ignored" : ""));
        l.title.setText(name(l.tx) + " → " + name(l.rx));
        l.title.setTextColor(l.ignored ? MainActivity.DIM : l.motion ? MainActivity.ORANGE : MainActivity.TXT);
        evaluate();
    }

    // ================================================================
    //  Room state, activity, breathing
    // ================================================================
    List<Link> liveLinks() {
        List<Link> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Link l : links.values()) if (!l.ignored && now - l.last < 3000 && l.based) out.add(l);
        return out;
    }

    long lastRoomAt = 0;

    void evaluate() {
        long now = System.currentTimeMillis();
        List<Link> live = liveLinks();
        float best = 0;
        Link bestL = null;
        boolean anyFan = false, anyMotion = false;
        for (Link l : live) {
            if (l.smooth > best) { best = l.smooth; bestL = l; }
            anyFan |= l.fan;
            anyMotion |= l.motion;
        }
        float T = limit(), tiny = T * 0.45f;
        if (now - lastRoomAt >= 400 && running) {
            room.add(now, new float[]{best, T}, null);
            lastRoomAt = now;
        }
        level.set(best, T, tiny);
        map.invalidate();
        chart.invalidate();
        fall.invalidate();
        if (calibrating) return;

        String ns;
        if (anyMotion && best >= T * 2.5f) ns = "STRONG MOTION";
        else if (anyMotion) ns = "MOTION";
        else if (cTiny.isChecked() && best >= tiny) ns = "TINY MOVEMENT";
        else ns = (now - lastMotion < 2000 && !state.equals("TINY MOVEMENT")) ? state : "STILL";
        if (anyMotion) lastMotion = now;
        if (!ns.equals(state)) {
            String where = bestL != null ? name(bestL.tx) + " → " + name(bestL.rx) : "?";
            if ((ns.equals("MOTION") || ns.equals("STRONG MOTION")) && !(state.equals("MOTION") || state.equals("STRONG MOTION"))) {
                addEvent("🚶 motion on " + where + String.format(Locale.US, " (%.1f×)", best));
                if (cVib.isChecked()) vibrate();
            } else if (ns.equals("TINY MOVEMENT") && state.equals("STILL") && now - lastTinyEvent > 10_000) {
                addEvent("🤏 tiny movement on " + where + String.format(Locale.US, " (%.1f×)", best));
                lastTinyEvent = now;
            } else if (ns.equals("STILL") && !state.equals("TINY MOVEMENT")) addEvent("still");
            state = ns;
        }
        boolean on = running && !live.isEmpty();
        tBig.setText(on ? state : (running ? "waiting for data…" : "—"));
        tBig.setTextColor(!on ? MainActivity.DIM : state.equals("STILL") ? MainActivity.GREEN
                : state.equals("TINY MOVEMENT") ? Color.rgb(120, 200, 255)
                : state.equals("MOTION") ? MainActivity.ORANGE : MainActivity.RED);
        tScore.setText(on ? String.format(Locale.US, "movement %.1f× noise · tiny ≥ %.1f× · motion ≥ %.1f×%s", best, tiny, T,
                bestL != null ? " · strongest: " + name(bestL.tx) + " → " + name(bestL.rx) : "") : "");

        String act = "";
        if (on && bestL != null && !state.equals("STILL")) {
            // walking makes large, uneven swings; sitting / hands make small steady ones
            int i0 = bestL.ring.from(now - 5000);
            float m = 0, s = 0;
            int c = bestL.ring.n - i0;
            for (int i = i0; i < bestL.ring.n; i++) m += bestL.ring.val(i, F_SCORE) / T;
            if (c > 0) m /= c;
            for (int i = i0; i < bestL.ring.n; i++) { float r = bestL.ring.val(i, F_SCORE) / T - m; s += r * r; }
            s = c > 0 ? (float) Math.sqrt(s / c) : 0;
            act = state.equals("TINY MOVEMENT") ? "🤏 very small movement (fingers, typing, shifting in a chair)"
                    : (m >= 1.8f || s >= 0.6f) ? "🚶 walking / big movement" : "🪑 small movement (sitting, hands)";
        } else if (on) {
            act = anyFan ? "⚙ fan / machine running - no person movement" : "empty or very still";
        }
        tActivity.setText(act);

        String br = "";
        if (on && (state.equals("STILL") || state.equals("TINY MOVEMENT"))) {
            for (Link l : live) {
                if (l.fan) continue;
                float bpm = breathing(l);
                if (bpm > 0) { br = String.format(Locale.US, "🫁 breathing ~%.0f /min on %s → %s (experimental)", bpm, name(l.tx), name(l.rx)); break; }
            }
        }
        tBreath.setText(br);
    }

    /** slow regular wave (6-30 / min) in the sub-channel that varies most over the last 40 s. 0 = none */
    float breathing(Link l) {
        long now = System.currentTimeMillis();
        int i0 = l.ring.from(now - 40_000), n = l.ring.n - i0;
        if (n < 60) return 0;
        int bands = 0;
        for (int i = i0; i < l.ring.n; i++) { float[] am = l.ring.amp(i); if (am == null) return 0; bands = am.length; }
        if (bands == 0) return 0;
        int bestBand = 0;
        float bestVar = 0;
        for (int b = 0; b < bands; b++) {
            float m = 0, v = 0;
            for (int i = i0; i < l.ring.n; i++) m += l.ring.amp(i)[b];
            m /= n;
            for (int i = i0; i < l.ring.n; i++) { float d = l.ring.amp(i)[b] - m; v += d * d; }
            if (v > bestVar) { bestVar = v; bestBand = b; }
        }
        float[] x = new float[n];
        float m = 0;
        for (int i = 0; i < n; i++) { x[i] = l.ring.amp(i0 + i)[bestBand]; m += x[i]; }
        m /= n;
        for (int i = 0; i < n; i++) x[i] -= m;
        float bestP = 0, sumP = 0, bestF = 0;
        int cnt = 0;
        for (float f = 0.1f; f <= 0.5f; f += 0.01f) {
            double re = 0, im = 0;
            for (int i = 0; i < n; i++) { double ph = 2 * Math.PI * f * i / 2.0; re += x[i] * Math.cos(ph); im -= x[i] * Math.sin(ph); }
            float pw = (float) (re * re + im * im);
            sumP += pw;
            cnt++;
            if (pw > bestP) { bestP = pw; bestF = f; }
        }
        if (cnt == 0 || bestP < 3.5f * (sumP / cnt)) return 0;
        return bestF * 60;
    }

    void addEvent(String s) {
        events.add(0, new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s);
        while (events.size() > 60) events.remove(events.size() - 1);
        tEvents.setText(String.join("\n", events));
    }

    @SuppressWarnings("deprecation")
    void vibrate() {
        try {
            Vibrator v = (Vibrator) a.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(300);
        } catch (Exception ignored) { }
    }

    // ================================================================
    //  Big zoomable chart
    // ================================================================
    static class Chart extends View {
        final RadarPage r;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        long span = 60_000, end = 0;          // visible window = [end - span, end]
        boolean live = true, logY = false;
        final ScaleGestureDetector scale;
        final GestureDetector gest;
        float downX, downY;
        long crossT = 0;                       // long-press crosshair time

        Chart(Context c, RadarPage r) {
            super(c);
            this.r = r;
            span = r.a.prefs.getLong("rspan", 60_000);
            scale = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    float f = d.getCurrentSpanX() > 10 && d.getPreviousSpanX() > 10 ? d.getPreviousSpanX() / d.getCurrentSpanX() : 1 / d.getScaleFactor();
                    long ns = (long) Math.max(10_000, Math.min(CAP * 500L, span * f));
                    if (!live) {   // zoom around the fingers
                        float fx = d.getFocusX() / Math.max(1, getWidth());
                        long focusT = end - (long) ((1 - fx) * span);
                        end = focusT + (long) ((1 - fx) * ns);
                    }
                    span = ns;
                    invalidate();
                    r.fall.invalidate();
                    return true;
                }
            });
            gest = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDoubleTap(MotionEvent e) { setLive(true); crossT = 0; return true; }
                @Override public void onLongPress(MotionEvent e) {
                    crossT = windowEnd() - (long) ((1 - e.getX() / getWidth()) * span);
                    invalidate();
                }
                @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                    if (scale.isInProgress()) return false;
                    if (live) { live = false; end = System.currentTimeMillis(); r.bPause.setText("▶ Live"); }
                    end += (long) (dx / Math.max(1, getWidth()) * span);
                    long now = System.currentTimeMillis();
                    if (end >= now) { end = now; }
                    invalidate();
                    r.fall.invalidate();
                    return true;
                }
            });
        }

        void setSpan(long s) { span = s; r.a.prefs.edit().putLong("rspan", s).apply(); invalidate(); r.fall.invalidate(); }

        void setLive(boolean l) {
            live = l;
            if (!l) end = System.currentTimeMillis();
            r.bPause.setText(l ? "⏸ Pause" : "▶ Live");
            invalidate();
            r.fall.invalidate();
        }

        long windowEnd() { return live ? System.currentTimeMillis() : end; }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: downX = e.getX(); downY = e.getY(); break;
                case MotionEvent.ACTION_MOVE:
                    if (e.getPointerCount() > 1 || Math.abs(e.getX() - downX) > Math.abs(e.getY() - downY))
                        getParent().requestDisallowInterceptTouchEvent(true);
                    break;
                case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    break;
            }
            scale.onTouchEvent(e);
            gest.onTouchEvent(e);
            return true;
        }

        float yOf(float v, float max, float h, float top) {
            if (logY) {
                float lv = (float) Math.log10(1 + Math.max(0, v)), lm = (float) Math.log10(1 + max);
                return top + h - h * lv / lm;
            }
            return top + h - h * Math.max(0, v) / max;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), d = r.a.getResources().getDisplayMetrics().density;
            float left = 30 * d, top = 8 * d, bottom = 18 * d, ph = h - top - bottom, pw = w - left - 4 * d;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(16, 22, 29));
            c.drawRoundRect(0, 0, w, h, 12 * d, 12 * d, p);

            long tEnd = windowEnd(), tStart = tEnd - span;
            Link l = r.links.get(r.chartLink);
            Ring ring = l != null ? l.ring : r.room;
            int i0 = Math.max(0, ring.from(tStart) - 1);
            float T = r.limit(), tiny = T * 0.45f;
            float max = T * 1.3f;
            for (int i = i0; i < ring.n; i++) {
                if (l == null) max = Math.max(max, ring.val(i, 0));
                else for (int k = 0; k < NF; k++) if (r.show[k]) max = Math.max(max, ring.val(i, k));
            }
            max *= 1.1f;

            // grid + y labels
            p.setTextSize(10 * d);
            p.setStrokeWidth(1);
            float[] ticks = logY ? new float[]{1, 3, 10, 30, 100, 300} : niceTicks(max);
            for (float tv : ticks) {
                if (tv > max) continue;
                float y = yOf(tv, max, ph, top);
                p.setColor(Color.rgb(36, 46, 58));
                c.drawLine(left, y, w, y, p);
                p.setColor(Color.rgb(120, 132, 146));
                c.drawText(fmt(tv) + "×", 2 * d, y + 4 * d, p);
            }
            // time grid
            long step = timeStep(span);
            SimpleDateFormat tf = new SimpleDateFormat(span <= 120_000 ? "HH:mm:ss" : "HH:mm", Locale.US);
            for (long t = (tStart / step + 1) * step; t < tEnd; t += step) {
                float x = left + pw * (t - tStart) / (float) span;
                p.setColor(Color.rgb(30, 40, 50));
                c.drawLine(x, top, x, top + ph, p);
                p.setColor(Color.rgb(120, 132, 146));
                String s = tf.format(new Date(t));
                c.drawText(s, Math.min(w - p.measureText(s), x - p.measureText(s) / 2), h - 4 * d, p);
            }
            // motion shading (room or link score over limit)
            p.setColor(Color.argb(40, 255, 150, 60));
            for (int i = i0; i < ring.n; i++) {
                float sv = l == null ? ring.val(i, 0) : ring.val(i, F_SCORE);
                if (sv < T) continue;
                long t = ring.time(i);
                long t2 = i + 1 < ring.n ? ring.time(i + 1) : t + 500;
                float x1 = left + pw * (t - tStart) / (float) span, x2 = left + pw * (t2 - tStart) / (float) span;
                c.drawRect(Math.max(left, x1), top, Math.min(w, x2), top + ph, p);
            }
            // limit lines
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f * d);
            p.setPathEffect(new DashPathEffect(new float[]{8 * d, 6 * d}, 0));
            p.setColor(MainActivity.ORANGE);
            float yT = yOf(T, max, ph, top);
            c.drawLine(left, yT, w, yT, p);
            if (r.cTiny != null && r.cTiny.isChecked()) {
                p.setColor(Color.rgb(120, 200, 255));
                float yt = yOf(tiny, max, ph, top);
                c.drawLine(left, yt, w, yt, p);
            }
            p.setPathEffect(null);

            // series (min/max envelope per pixel when zoomed out)
            int[] ks = l == null ? new int[]{0} : new int[]{5, 4, 3, 2, 1, 0};
            for (int k : ks) {
                if (l != null && !r.show[k]) continue;
                int col = FCOL[k];
                p.setColor(col);
                p.setStrokeWidth((k == 0 ? 2.5f : 1.6f) * d);
                Path path = new Path();
                boolean first = true;
                int lastPx = Integer.MIN_VALUE;
                float mn = 0, mx = 0;
                for (int i = i0; i < ring.n; i++) {
                    long t = ring.time(i);
                    if (t > tEnd) break;
                    float x = left + pw * (t - tStart) / (float) span;
                    float v = ring.val(i, l == null ? 0 : k);
                    int px = (int) x;
                    if (px == lastPx) { mn = Math.min(mn, v); mx = Math.max(mx, v); continue; }
                    if (lastPx != Integer.MIN_VALUE && mx != mn) {
                        path.lineTo(lastPx, yOf(mx, max, ph, top));
                        path.lineTo(lastPx, yOf(mn, max, ph, top));
                    }
                    float y = yOf(v, max, ph, top);
                    if (first) { path.moveTo(Math.max(left, x), y); first = false; } else path.lineTo(x, y);
                    lastPx = px; mn = mx = v;
                }
                c.save();
                c.clipRect(left, 0, w, h);
                c.drawPath(path, p);
                c.restore();
            }
            p.setStyle(Paint.Style.FILL);

            // crosshair
            if (crossT > tStart && crossT < tEnd && ring.n > 0) {
                int i = Math.min(ring.n - 1, ring.from(crossT));
                float x = left + pw * (ring.time(i) - tStart) / (float) span;
                p.setColor(Color.argb(160, 255, 255, 255));
                c.drawRect(x - 0.5f * d, top, x + 0.5f * d, top + ph, p);
                StringBuilder sb = new StringBuilder(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(ring.time(i))));
                if (l == null) sb.append("  score ").append(fmt(ring.val(i, 0))).append("×");
                else for (int k = 0; k < NF; k++) if (r.show[k]) sb.append("  ").append(FNAME[k]).append(" ").append(fmt(ring.val(i, k)));
                p.setColor(Color.WHITE);
                p.setTextSize(11 * d);
                c.drawText(sb.toString(), left + 4 * d, top + 12 * d, p);
            }
            if (ring.n == 0) {
                p.setColor(MainActivity.DIM);
                p.setTextSize(13 * d);
                c.drawText("No radar data yet - pick boards and press Start", left + 8 * d, top + ph / 2, p);
            }
            if (!live) {
                p.setColor(MainActivity.ORANGE);
                p.setTextSize(11 * d);
                c.drawText("⏸ paused - double-tap for live", w - 190 * d, top + 12 * d, p);
            }
            if (r.tChartInfo != null) r.tChartInfo.setText("Window " + fmtSpan(span) + (l == null ? " · whole room (strongest link)" : " · " + r.name(l.tx) + " → " + r.name(l.rx))
                    + " · orange dashed = motion limit" + (r.cTiny != null && r.cTiny.isChecked() ? ", blue dashed = tiny" : "") + " · long-press = values");
        }

        static float[] niceTicks(float max) {
            float raw = max / 4, mag = (float) Math.pow(10, Math.floor(Math.log10(raw)));
            float st = raw / mag < 2 ? 2 * mag : raw / mag < 5 ? 5 * mag : 10 * mag;
            int n = (int) (max / st) + 1;
            float[] t = new float[n];
            for (int i = 0; i < n; i++) t[i] = i * st;
            return t;
        }

        static long timeStep(long span) {
            long[] steps = {2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000};
            for (long s : steps) if (span / s <= 6) return s;
            return 900_000;
        }

        static String fmt(float v) { return v >= 10 ? String.format(Locale.US, "%.0f", v) : String.format(Locale.US, "%.1f", v); }

        static String fmtSpan(long s) { return s < 60_000 ? (s / 1000) + " s" : String.format(Locale.US, "%.1f min", s / 60_000f); }
    }

    // ================================================================
    //  Sub-channel waterfall, synced to the chart window
    // ================================================================
    static class Waterfall extends View {
        final RadarPage r;
        final Paint p = new Paint();
        Waterfall(Context c, RadarPage r) { super(c); this.r = r; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), d = r.a.getResources().getDisplayMetrics().density;
            float left = 30 * d;
            p.setColor(Color.rgb(16, 22, 29));
            c.drawRect(0, 0, w, h, p);
            Link l = r.links.get(r.chartLink);
            if (l == null) {   // whole room: show the strongest live link
                float best = -1;
                for (Link x : r.links.values()) if (!x.ignored && x.smooth > best && x.ring.n > 0) { best = x.smooth; l = x; }
            }
            if (l == null || l.ring.n == 0) return;
            long tEnd = r.chart.windowEnd(), span = r.chart.span, tStart = tEnd - span;
            int i0 = Math.max(0, l.ring.from(tStart) - 1);
            float[] base = l.baseAmp;
            // auto colour scale: 95th percentile of |change| in view
            List<Float> devs = new ArrayList<>();
            for (int i = i0; i < l.ring.n; i++) {
                float[] am = l.ring.amp(i);
                if (am == null || base == null || base.length != am.length) continue;
                for (int b = 0; b < am.length; b++) devs.add(Math.abs(am[b] / Math.max(base[b], 1e-3f) - 1));
            }
            float sc = 0.02f;
            if (!devs.isEmpty()) {
                float[] dv = new float[devs.size()];
                for (int i = 0; i < dv.length; i++) dv[i] = devs.get(i);
                Arrays.sort(dv);
                sc = Math.max(0.02f, dv[(int) (dv.length * 0.95f)]);
            }
            float pw = w - left - 4 * d;
            for (int i = i0; i < l.ring.n; i++) {
                float[] am = l.ring.amp(i);
                if (am == null) continue;
                long t = l.ring.time(i), t2 = i + 1 < l.ring.n ? l.ring.time(i + 1) : t + 500;
                float x1 = left + pw * (t - tStart) / (float) span, x2 = left + pw * (t2 - tStart) / (float) span + 1;
                if (x2 < left) continue;
                float bh = h / (float) am.length;
                for (int b = 0; b < am.length; b++) {
                    float v = (base != null && base.length == am.length) ? (am[b] / Math.max(base[b], 1e-3f) - 1) / sc : 0;
                    p.setColor(diverge(v));
                    c.drawRect(Math.max(left, x1), h - (b + 1) * bh, x2, h - b * bh + 1, p);
                }
            }
            p.setColor(Color.rgb(120, 132, 146));
            p.setTextSize(10 * d);
            p.setAntiAlias(true);
            c.drawText("low", 2 * d, h - 3 * d, p);
            c.drawText("high", 2 * d, 11 * d, p);
            c.drawText(String.format(Locale.US, "±%.0f%%", sc * 100), 2 * d, h / 2 + 4 * d, p);
            if (base == null) c.drawText("calibrate for a clean picture", left + 6 * d, h / 2, p);
        }

        /** blue (weaker) - grey (normal) - red (stronger) */
        static int diverge(float v) {
            v = Math.max(-1, Math.min(1, v));
            int g = 48;
            if (v >= 0) return Color.rgb((int) (g + v * (255 - g)), (int) (g + v * (110 - g)), (int) (g + v * (60 - g)));
            v = -v;
            return Color.rgb((int) (g + v * (40 - g)), (int) (g + v * (150 - g)), (int) (g + v * (255 - g)));
        }
    }

    // ================================================================
    //  Small per-link sparkline (last 60 s)
    // ================================================================
    static class Spark extends View {
        final Link l;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Spark(Context c, Link l) { super(c); this.l = l; }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(20, 27, 35));
            c.drawRect(0, 0, w, h, p);
            Ring g = l.ring;
            if (g.n < 2) return;
            long tEnd = System.currentTimeMillis(), tStart = tEnd - 60_000;
            int i0 = Math.max(0, g.from(tStart) - 1);
            float max = Math.max(l.thr * 1.3f, 1);
            for (int i = i0; i < g.n; i++) max = Math.max(max, g.val(i, F_SCORE));
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(MainActivity.ORANGE);
            float yT = h - h * l.thr / max;
            c.drawLine(0, yT, w, yT, p);
            Path path = new Path();
            boolean first = true;
            for (int i = i0; i < g.n; i++) {
                float x = w * (g.time(i) - tStart) / 60_000f, y = h - h * g.val(i, F_SCORE) / max;
                if (first) { path.moveTo(Math.max(0, x), y); first = false; } else path.lineTo(x, y);
            }
            p.setStrokeWidth(3);
            p.setColor(MainActivity.ACC);
            c.drawPath(path, p);
        }
    }

    // ================================================================
    //  Level bar with tiny / motion markers
    // ================================================================
    static class LevelBar extends View {
        float v = 0, T = 1, tiny = 0.5f;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        LevelBar(Context c) { super(c); }
        void set(float value, float limit, float tinyL) { v = value; T = limit; tiny = tinyL; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2f, full = T * 3f;
            p.setColor(Color.rgb(40, 52, 66));
            c.drawRoundRect(0, 0, w, h, r, r, p);
            int col = v >= T * 2.5f ? MainActivity.RED : v >= T ? MainActivity.ORANGE : v >= tiny ? Color.rgb(120, 200, 255) : MainActivity.GREEN;
            p.setColor(col);
            c.drawRoundRect(0, 0, Math.max(h, w * Math.min(1, v / full)), h, r, r, p);
            p.setColor(Color.WHITE);
            c.drawRect(w * tiny / full - 1, 0, w * tiny / full + 1, h, p);
            c.drawRect(w * T / full - 2, 0, w * T / full + 2, h, p);
        }
    }

    // ================================================================
    //  Floor plan: board dots (draggable), link lines coloured by movement, likely spot
    // ================================================================
    static class RoomMap extends View {
        final RadarPage r;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        String dragging = null;

        RoomMap(Context c, RadarPage r) { super(c); this.r = r; }

        float[] pos(String id, int idx, int total) {
            String s = r.a.prefs.getString("pos_" + id, "");
            if (s.contains(",")) {
                String[] v = s.split(",");
                try { return new float[]{Float.parseFloat(v[0]), Float.parseFloat(v[1])}; } catch (Exception ignored) { }
            }
            double ang = 2 * Math.PI * idx / Math.max(total, 1) - Math.PI / 2;
            return new float[]{(float) (0.5 + 0.38 * Math.cos(ang)), (float) (0.5 + 0.38 * Math.sin(ang))};
        }

        Map<String, float[]> positions() {
            Map<String, float[]> m = new LinkedHashMap<>();
            List<String> ids = new ArrayList<>(r.selected);
            for (int i = 0; i < ids.size(); i++) m.put(ids.get(i), pos(ids.get(i), i, ids.size()));
            return m;
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float pad = r.a.dp(28);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(20, 27, 35));
            c.drawRoundRect(0, 0, w, h, r.a.dp(12), r.a.dp(12), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(Color.rgb(45, 58, 72));
            c.drawRect(pad / 2, pad / 2, w - pad / 2, h - pad / 2, p);

            Map<String, float[]> pos = positions();
            if (pos.size() < 2) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(MainActivity.DIM);
                p.setTextSize(r.a.dp(13));
                c.drawText("Pick 2 or more boards above", pad, h / 2f, p);
                return;
            }
            Map<String, Link> pair = new HashMap<>();
            long now = System.currentTimeMillis();
            for (Link l : r.links.values()) {
                if (now - l.last > 3000) continue;
                String k = l.tx.compareTo(l.rx) < 0 ? l.tx + "|" + l.rx : l.rx + "|" + l.tx;
                Link old = pair.get(k);
                if (old == null || l.ratio() > old.ratio()) pair.put(k, l);
            }
            float sx = 0, sy = 0, sw = 0, tiny = 0.45f;
            List<String> ids = new ArrayList<>(pos.keySet());
            for (int i = 0; i < ids.size(); i++) for (int j = i + 1; j < ids.size(); j++) {
                String k = ids.get(i).compareTo(ids.get(j)) < 0 ? ids.get(i) + "|" + ids.get(j) : ids.get(j) + "|" + ids.get(i);
                float[] A = pos.get(ids.get(i)), B = pos.get(ids.get(j));
                float ax = pad + A[0] * (w - 2 * pad), ay = pad + A[1] * (h - 2 * pad);
                float bx = pad + B[0] * (w - 2 * pad), by = pad + B[1] * (h - 2 * pad);
                Link l = pair.get(k);
                float ratio = l == null ? 0 : l.ratio();
                p.setStyle(Paint.Style.STROKE);
                p.setPathEffect(null);
                if (l == null || l.ignored) {
                    p.setColor(Color.rgb(70, 82, 96));
                    p.setStrokeWidth(r.a.dp(2));
                    p.setPathEffect(new DashPathEffect(new float[]{r.a.dp(6), r.a.dp(6)}, 0));
                } else {
                    p.setColor(ratio >= 2.5f ? MainActivity.RED : ratio >= 1 ? MainActivity.ORANGE : ratio >= tiny ? Color.rgb(120, 200, 255)
                            : l.fan ? Color.rgb(150, 120, 255) : MainActivity.GREEN);
                    p.setStrokeWidth(r.a.dp(ratio >= tiny ? 3 + (int) Math.min(5, ratio * 2) : 3));
                    if (ratio >= tiny) {
                        float wt = Math.min(ratio, 3f);
                        sx += (ax + bx) / 2 * wt; sy += (ay + by) / 2 * wt; sw += wt;
                    }
                }
                c.drawLine(ax, ay, bx, by, p);
                p.setPathEffect(null);
            }
            if (sw > 0 && r.running) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(90, 255, 120, 80));
                c.drawCircle(sx / sw, sy / sw, r.a.dp(34), p);
                p.setColor(Color.argb(200, 255, 140, 90));
                c.drawCircle(sx / sw, sy / sw, r.a.dp(10), p);
            }
            p.setTextSize(r.a.dp(12));
            for (Map.Entry<String, float[]> e : pos.entrySet()) {
                float x = pad + e.getValue()[0] * (w - 2 * pad), y = pad + e.getValue()[1] * (h - 2 * pad);
                p.setStyle(Paint.Style.FILL);
                p.setColor(MainActivity.BLUE);
                c.drawCircle(x, y, r.a.dp(12), p);
                p.setColor(MainActivity.TXT);
                String label = r.name(e.getKey());
                float tw = p.measureText(label);
                c.drawText(label, Math.max(2, Math.min(w - tw - 2, x - tw / 2)), y + r.a.dp(28), p);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            float pad = r.a.dp(28);
            int w = getWidth(), h = getHeight();
            float nx = (ev.getX() - pad) / (w - 2 * pad), ny = (ev.getY() - pad) / (h - 2 * pad);
            nx = Math.max(0, Math.min(1, nx));
            ny = Math.max(0, Math.min(1, ny));
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float bestD = r.a.dp(36);
                    dragging = null;
                    for (Map.Entry<String, float[]> e : positions().entrySet()) {
                        float x = pad + e.getValue()[0] * (w - 2 * pad), y = pad + e.getValue()[1] * (h - 2 * pad);
                        float d = (float) Math.hypot(x - ev.getX(), y - ev.getY());
                        if (d < bestD) { bestD = d; dragging = e.getKey(); }
                    }
                    if (dragging != null) getParent().requestDisallowInterceptTouchEvent(true);
                    return dragging != null;
                }
                case MotionEvent.ACTION_MOVE:
                    if (dragging != null) {
                        r.a.prefs.edit().putString("pos_" + dragging, nx + "," + ny).apply();
                        invalidate();
                    }
                    return dragging != null;
                default:
                    dragging = null;
                    return true;
            }
        }
    }
}
