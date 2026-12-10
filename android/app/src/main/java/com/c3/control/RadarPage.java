package com.c3.control;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Wi-Fi radar page: selected boards ping each other, report CSI "wander"/"jitter"
 * every 0.5 s, and this page turns that into Still / Motion with a live graph.
 * Detection idea: rolling score vs. a calibrated baseline + threshold (as in ESPectre / esp-csi).
 */
class RadarPage {
    final MainActivity a;
    LinearLayout boardBox, linksBox;
    TextView tStatus, tBig, tEvents, tSens;
    LevelBar level;
    SeekBar sens;
    CheckBox cVib;
    final Set<String> selected = new LinkedHashSet<>();
    final Map<String, Link> links = new LinkedHashMap<>();
    final List<String> events = new ArrayList<>();
    int rate;
    boolean running = false, calibrating = false;
    long lastRefresh = 0, lastMotion = 0;
    String state = "STILL";
    String boardsSig = "";

    static class Link {
        TextView title, stats;
        GraphView graph;
        HeatView heat;
        float base = -1, dev = 0.002f, score = 0, thr = 0;
        long last = 0;
        final List<Float> calib = new ArrayList<>();
    }

    RadarPage(MainActivity a) { this.a = a; }

    View build() {
        rate = a.prefs.getInt("radarRate", 20);
        for (String s : a.prefs.getString("radarIds", "").split(",")) if (!s.isEmpty()) selected.add(s);

        LinearLayout p = a.vbox();
        p.setPadding(a.dp(12), 0, a.dp(12), a.dp(24));

        LinearLayout c1 = a.group(p, "Boards in the radar");
        c1.addView(a.text("Pick 2 or more boards. Put them 2-5 m apart with the area to watch between them.", 12, false, MainActivity.DIM));
        boardBox = a.vbox();
        c1.addView(boardBox);
        LinearLayout rates = a.row(
                a.pill("10 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(10)),
                a.pill("20 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(20)),
                a.pill("50 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(50)));
        c1.addView(rates);
        c1.addView(a.row(
                a.pill("▶ Start radar", MainActivity.GREEN, Color.BLACK, v -> start()),
                a.pill("■ Stop", MainActivity.RED, Color.BLACK, v -> stop())));
        tStatus = a.text("Radar off", 13, false, MainActivity.DIM);
        c1.addView(tStatus);

        LinearLayout c2 = a.group(p, "Room");
        tBig = a.text("—", 30, true, MainActivity.DIM);
        tBig.setGravity(Gravity.CENTER);
        c2.addView(tBig);
        level = new LevelBar(a);
        c2.addView(level, new LinearLayout.LayoutParams(-1, a.dp(18)));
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
        c2.addView(a.row(a.pill("Calibrate (empty room, 10 s)", MainActivity.BLUE, Color.WHITE, v -> calibrate())));
        cVib = a.check("Vibrate when motion starts", "radarVib", true);
        c2.addView(cVib);

        LinearLayout c3 = a.group(p, "Links (signal between boards)");
        c3.addView(a.text("Graph: blue = movement score, orange = threshold. Colour strip = Wi-Fi sub-channel strength over time.", 12, false, MainActivity.DIM));
        linksBox = a.vbox();
        c3.addView(linksBox);

        LinearLayout c4 = a.group(p, "Events");
        tEvents = a.text("-", 13, false, MainActivity.TXT);
        tEvents.setTypeface(Typeface.MONOSPACE);
        c4.addView(tEvents);

        return a.scrollOf(p);
    }

    int sensValue() { return a.prefs.getInt("radarSens", 6); }

    void showSens() { tSens.setText("Sensitivity: " + sensValue() + " / 10"); }

    void setRate(int r) {
        rate = r;
        a.prefs.edit().putInt("radarRate", r).apply();
        a.toast("Radar ping rate " + r + " per second" + (running ? " - press Start again to apply" : ""));
    }

    /** Rebuild the board check list when the set of boards changes. */
    void updateBoards(JSONObject st) {
        List<String[]> boards = new ArrayList<>();
        boards.add(new String[]{st.optString("id"), st.optString("nick"), "this board"});
        JSONArray pa = st.optJSONArray("peers");
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            JSONObject q = pa.optJSONObject(i);
            if (q == null || "lost".equals(q.optString("via"))) continue;
            boards.add(new String[]{q.optString("id"), q.optString("nick"), MainActivity.viaName(q.optString("via"))});
        }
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
            });
            boardBox.addView(cb);
        }
    }

    void start() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        if (selected.size() < 2) { a.toast("Pick at least 2 boards"); return; }
        a.send("RADAR on " + String.join(",", selected) + " " + rate);
        running = true;
        lastRefresh = System.currentTimeMillis();
        tStatus.setText("Starting radar on " + String.join(", ", selected) + "…");
        addEvent("radar started (" + String.join(", ", selected) + ", " + rate + " Hz)");
    }

    void stop() {
        if (a.connected()) a.send("RADAR off");
        running = false;
        tStatus.setText("Radar off");
        addEvent("radar stopped");
    }

    /** Called every 1.5 s: keep the radar alive and age the state. */
    void tick() {
        long now = System.currentTimeMillis();
        if (running && a.connected() && now - lastRefresh > 60_000) {
            lastRefresh = now;
            a.send("RADAR on " + String.join(",", selected) + " " + rate);
        }
        if (running) evaluate();
    }

    void onState(JSONObject o) {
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
        addEvent("calibrating - keep the room still");
        a.ui.postDelayed(() -> {
            calibrating = false;
            int done = 0;
            for (Link l : links.values()) {
                if (l.calib.size() < 5) continue;
                float m = 0, s = 0;
                for (float v : l.calib) m += v;
                m /= l.calib.size();
                for (float v : l.calib) s += (v - m) * (v - m);
                s = (float) Math.sqrt(s / l.calib.size());
                l.base = m;
                l.dev = Math.max(Math.max(s, m * 0.15f), 0.0005f);
                done++;
            }
            addEvent("calibration done (" + done + " links)");
            a.toast(done > 0 ? "Calibrated " + done + " links" : "Not enough data - is the radar running?");
        }, 10_000);
    }

    Link link(String key) {
        Link l = links.get(key);
        if (l != null) return l;
        l = new Link();
        LinearLayout box = a.vbox();
        box.setBackground(a.round(MainActivity.CARD2, 14));
        box.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, a.dp(6), 0, a.dp(6));
        box.setLayoutParams(lp);
        l.title = a.text(key, 14, true, MainActivity.TXT);
        l.stats = a.text("", 12, false, MainActivity.DIM);
        l.graph = new GraphView(a);
        l.heat = new HeatView(a);
        box.addView(l.title);
        box.addView(l.stats);
        box.addView(l.graph, new LinearLayout.LayoutParams(-1, a.dp(90)));
        box.addView(l.heat, new LinearLayout.LayoutParams(-1, a.dp(48)));
        linksBox.addView(box);
        links.put(key, l);
        return l;
    }

    void onData(JSONObject o) {
        String key = MainActivity.boardLabel(o.optString("tx"), "") + " → " + MainActivity.boardLabel(o.optString("rx"), "");
        Link l = link(key);
        int n = o.optInt("n");
        l.last = System.currentTimeMillis();
        if (n == 0) {
            l.stats.setText("no pings heard - same channel? board selected? (" + o.optString("tx") + " → " + o.optString("rx") + ")");
            return;
        }
        float w = (float) o.optDouble("w"), j = (float) o.optDouble("j");
        float score = w + j;
        l.score = score;
        if (calibrating) l.calib.add(score);
        if (l.base < 0) { l.base = score; l.dev = Math.max(score * 0.5f, 0.002f); }
        float k = 11 - sensValue();          // sensitivity 10 -> 1 x deviation, 1 -> 10 x
        l.thr = l.base + k * l.dev;
        if (!calibrating && score < l.thr) {   // slowly follow the quiet level
            l.base = l.base * 0.97f + score * 0.03f;
            l.dev = Math.max(l.dev * 0.97f + Math.abs(score - l.base) * 0.03f, 0.0005f);
        }
        l.graph.add(score, l.thr);
        JSONArray amp = o.optJSONArray("amp");
        if (amp != null) {
            float[] col = new float[amp.length()];
            for (int i = 0; i < col.length; i++) col[i] = (float) amp.optDouble(i);
            l.heat.add(col);
        }
        l.stats.setText(String.format(Locale.US, "%d pings/s · RSSI %.1f ±%.1f dBm · move %.4f (wander %.4f + jitter %.4f) · limit %.4f",
                n * 2, o.optDouble("rssi"), o.optDouble("rstd"), score, w, j, l.thr));
        l.title.setTextColor(score > l.thr ? MainActivity.ORANGE : MainActivity.TXT);
        evaluate();
    }

    void evaluate() {
        long now = System.currentTimeMillis();
        float best = 0;
        String bestLink = "";
        for (Map.Entry<String, Link> e : links.entrySet()) {
            Link l = e.getValue();
            if (now - l.last > 3000 || l.thr <= 0) continue;
            float r = l.score / l.thr;
            if (r > best) { best = r; bestLink = e.getKey(); }
        }
        level.set(Math.min(best / 2.5f, 1f), best >= 1 ? (best >= 2 ? MainActivity.RED : MainActivity.ORANGE) : MainActivity.GREEN);
        if (calibrating) return;
        String ns;
        if (best >= 2) ns = "STRONG MOTION";
        else if (best >= 1) ns = "MOTION";
        else ns = (now - lastMotion < 3000) ? state : "STILL";
        if (best >= 1) lastMotion = now;
        if (!ns.equals(state)) {
            if (state.equals("STILL") && !ns.equals("STILL")) {
                addEvent("motion on " + bestLink);
                if (cVib.isChecked()) vibrate();
            } else if (ns.equals("STILL")) addEvent("still");
            state = ns;
        }
        boolean live = running && !links.isEmpty();
        tBig.setText(live ? state : "—");
        tBig.setTextColor(!live ? MainActivity.DIM : state.equals("STILL") ? MainActivity.GREEN
                : state.equals("MOTION") ? MainActivity.ORANGE : MainActivity.RED);
    }

    void addEvent(String s) {
        events.add(0, new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s);
        while (events.size() > 40) events.remove(events.size() - 1);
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

    // ---------------- small drawing views ----------------
    static class LevelBar extends View {
        float v = 0;
        int color = MainActivity.GREEN;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        LevelBar(Context c) { super(c); }
        void set(float value, int col) { v = value; color = col; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            float r = getHeight() / 2f;
            p.setColor(Color.rgb(40, 52, 66));
            c.drawRoundRect(0, 0, getWidth(), getHeight(), r, r, p);
            p.setColor(color);
            c.drawRoundRect(0, 0, Math.max(getHeight(), getWidth() * v), getHeight(), r, r, p);
        }
    }

    static class GraphView extends View {
        static final int N = 120;
        final float[] val = new float[N], thr = new float[N];
        int count = 0;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        GraphView(Context c) { super(c); }
        void add(float v, float t) {
            System.arraycopy(val, 1, val, 0, N - 1);
            System.arraycopy(thr, 1, thr, 0, N - 1);
            val[N - 1] = v;
            thr[N - 1] = t;
            count = Math.min(N, count + 1);
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(20, 27, 35));
            c.drawRect(0, 0, w, h, p);
            if (count < 2) return;
            float max = 0.0005f;
            for (int i = N - count; i < N; i++) max = Math.max(max, Math.max(val[i], thr[i]));
            max *= 1.2f;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3);
            draw(c, thr, max, MainActivity.ORANGE, w, h);
            p.setStrokeWidth(4);
            draw(c, val, max, MainActivity.ACC, w, h);
        }
        void draw(Canvas c, float[] arr, float max, int color, int w, int h) {
            Path path = new Path();
            boolean first = true;
            for (int i = N - count; i < N; i++) {
                float x = w * i / (float) (N - 1), y = h - h * arr[i] / max;
                if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
            }
            p.setColor(color);
            c.drawPath(path, p);
        }
    }

    static class HeatView extends View {
        static final int N = 120;
        final float[][] cols = new float[N][];
        final Paint p = new Paint();
        HeatView(Context c) { super(c); }
        void add(float[] col) {
            System.arraycopy(cols, 1, cols, 0, N - 1);
            cols[N - 1] = col;
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            p.setColor(Color.rgb(20, 27, 35));
            c.drawRect(0, 0, w, h, p);
            float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
            for (float[] col : cols) if (col != null) for (float v : col) { min = Math.min(min, v); max = Math.max(max, v); }
            if (max <= min) return;
            float cw = w / (float) N;
            for (int i = 0; i < N; i++) {
                float[] col = cols[i];
                if (col == null) continue;
                float ch = h / (float) col.length;
                for (int k = 0; k < col.length; k++) {
                    p.setColor(heat((col[k] - min) / (max - min)));
                    c.drawRect(i * cw, h - (k + 1) * ch, (i + 1) * cw + 1, h - k * ch + 1, p);
                }
            }
        }
        static int heat(float t) {   // dark blue -> cyan -> yellow -> red
            t = Math.max(0, Math.min(1, t));
            if (t < 0.33f) return Color.rgb(10, (int) (40 + t * 3 * 160), (int) (90 + t * 3 * 140));
            if (t < 0.66f) { float u = (t - 0.33f) * 3; return Color.rgb((int) (u * 240), 200, (int) (230 - u * 200)); }
            float u = (t - 0.66f) * 3;
            return Color.rgb(250, (int) (200 - u * 160), 30);
        }
    }
}
