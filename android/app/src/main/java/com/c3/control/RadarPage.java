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
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Wi-Fi radar page.
 * Selected boards ping each other and report CSI "wander" + "jitter" every 0.5 s per link.
 * This page turns that into:
 *  - Still / Motion / Strong motion with a calibrated, self-adjusting threshold
 *  - activity label (walking / small movement)
 *  - steady-background learning, so a fan or machine does not keep it on MOTION
 *  - a room map: boards as dots, links glow where movement crosses them
 *  - an experimental breathing-rate estimate when the room is still
 */
class RadarPage {
    final MainActivity a;
    LinearLayout boardBox, linksBox;
    TextView tStatus, tBig, tActivity, tBreath, tEvents, tSens;
    LevelBar level;
    RoomMap map;
    SeekBar sens;
    CheckBox cVib;
    final Set<String> selected = new LinkedHashSet<>();
    final Map<String, Link> links = new LinkedHashMap<>();
    final Map<String, String> nicks = new HashMap<>();
    final List<String> events = new ArrayList<>();
    int rate;
    boolean running = false, calibrating = false;
    long lastRefresh = 0, lastMotion = 0;
    String state = "STILL";
    String boardsSig = "";

    static final int HIST = 120;      // 60 s of reports (2 per second)

    static class Link {
        String key, tx, rx;
        TextView title, stats;
        GraphView graph;
        HeatView heat;
        float base = -1, dev = 0.002f, score = 0, thr = 0;
        long last = 0, aboveSince = 0;
        boolean fan = false, ignored = false;
        int belowCount = 0;
        final float[] hist = new float[HIST];
        int histN = 0;
        final float[][] amps = new float[HIST][];
        final List<Float> calib = new ArrayList<>();

        void push(float v, float[] amp) {
            System.arraycopy(hist, 1, hist, 0, HIST - 1);
            hist[HIST - 1] = v;
            System.arraycopy(amps, 1, amps, 0, HIST - 1);
            amps[HIST - 1] = amp;
            histN = Math.min(HIST, histN + 1);
        }

        /** mean and std of the last n scores */
        float[] stats(int n) {
            n = Math.min(n, histN);
            if (n == 0) return new float[]{0, 0};
            float m = 0, s = 0;
            for (int i = HIST - n; i < HIST; i++) m += hist[i];
            m /= n;
            for (int i = HIST - n; i < HIST; i++) s += (hist[i] - m) * (hist[i] - m);
            return new float[]{m, (float) Math.sqrt(s / n)};
        }

        float ratio() { return thr > 0 ? score / thr : 0; }
    }

    RadarPage(MainActivity a) { this.a = a; }

    // ================================================================
    //  UI
    // ================================================================
    View build() {
        rate = a.prefs.getInt("radarRate", 20);
        for (String s : a.prefs.getString("radarIds", "").split(",")) if (!s.isEmpty()) selected.add(s);

        LinearLayout p = a.vbox();
        p.setPadding(a.dp(12), 0, a.dp(12), a.dp(24));

        LinearLayout c1 = a.group(p, "Boards in the radar");
        c1.addView(a.text("Pick 2 or more boards. Put them 2-5 m apart with the area to watch between them, away from fans.", 12, false, MainActivity.DIM));
        boardBox = a.vbox();
        c1.addView(boardBox);
        c1.addView(a.row(
                a.pill("10 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(10)),
                a.pill("20 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(20)),
                a.pill("50 Hz", MainActivity.CARD2, MainActivity.TXT, v -> setRate(50))));
        c1.addView(a.row(
                a.pill("▶ Start radar", MainActivity.GREEN, Color.BLACK, v -> start()),
                a.pill("■ Stop", MainActivity.RED, Color.BLACK, v -> stop())));
        tStatus = a.text("Radar off", 13, false, MainActivity.DIM);
        c1.addView(tStatus);

        LinearLayout c2 = a.group(p, "Room");
        tBig = a.text("—", 30, true, MainActivity.DIM);
        tBig.setGravity(Gravity.CENTER);
        c2.addView(tBig);
        tActivity = a.text("", 14, false, MainActivity.TXT);
        tActivity.setGravity(Gravity.CENTER);
        c2.addView(tActivity);
        level = new LevelBar(a);
        c2.addView(level, new LinearLayout.LayoutParams(-1, a.dp(18)));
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
        c2.addView(a.row(a.pill("Calibrate (10 s, room empty)", MainActivity.BLUE, Color.WHITE, v -> calibrate())));
        c2.addView(a.text("If a fan or AC is normally on, keep it on while calibrating.", 12, false, MainActivity.DIM));
        cVib = a.check("Vibrate when motion starts", "radarVib", true);
        c2.addView(cVib);

        LinearLayout cm = a.group(p, "Room map");
        cm.addView(a.text("Drag the dots to where your boards really are. Lines glow where movement crosses them; the circle is the likely spot.", 12, false, MainActivity.DIM));
        map = new RoomMap(a, this);
        cm.addView(map, new LinearLayout.LayoutParams(-1, a.dp(280)));

        LinearLayout c3 = a.group(p, "Links (signal between boards)");
        c3.addView(a.text("Graph: blue = movement score, orange = limit. Colour strip = Wi-Fi sub-channel strength over time (stripes = movement).", 12, false, MainActivity.DIM));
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
        a.toast("Ping rate " + r + " per second" + (running ? " - press Start again to apply" : ""));
    }

    String name(String id) {
        String n = nicks.get(id);
        return n == null || n.isEmpty() || n.equals(id) ? id : n;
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
        tActivity.setText("keep the room still for 10 s");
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
                l.fan = false;
                l.aboveSince = 0;
                done++;
            }
            addEvent("calibration done (" + done + " links)");
            a.toast(done > 0 ? "Calibrated " + done + " links" : "Not enough data - is the radar running?");
        }, 10_000);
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
        l.graph = new GraphView(a);
        l.heat = new HeatView(a);
        box.addView(l.title);
        box.addView(l.stats);
        box.addView(l.graph, new LinearLayout.LayoutParams(-1, a.dp(90)));
        box.addView(l.heat, new LinearLayout.LayoutParams(-1, a.dp(70)));
        final Link fl = l;
        box.addView(a.row(a.pill(l.ignored ? "Use this link" : "Ignore link (fan nearby)", MainActivity.CARD, MainActivity.TXT, v -> {
            fl.ignored = !fl.ignored;
            a.prefs.edit().putBoolean("ign_" + fl.key, fl.ignored).apply();
            ((android.widget.Button) v).setText(fl.ignored ? "Use this link" : "Ignore link (fan nearby)");
            addEvent((fl.ignored ? "ignoring " : "using ") + fl.key);
            evaluate();
        })));
        linksBox.addView(box);
        links.put(key, l);
        return l;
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
        float w = (float) o.optDouble("w"), j = (float) o.optDouble("j");
        float score = w + j;
        l.score = score;
        JSONArray amp = o.optJSONArray("amp");
        float[] col = null;
        if (amp != null) {
            col = new float[amp.length()];
            for (int i = 0; i < col.length; i++) col[i] = (float) amp.optDouble(i);
            l.heat.add(col);
        }
        l.push(score, col);
        if (calibrating) l.calib.add(score);
        if (l.base < 0) { l.base = score; l.dev = Math.max(score * 0.5f, 0.002f); }
        float k = 11 - sensValue();          // sensitivity 10 -> 1 x deviation, 1 -> 10 x
        l.thr = l.base + k * l.dev;

        if (!calibrating) {
            if (score < l.thr) {
                l.aboveSince = 0;
                l.base = l.base * 0.97f + score * 0.03f;       // follow the quiet level slowly
                l.dev = Math.max(l.dev * 0.97f + Math.abs(score - l.base) * 0.03f, 0.0005f);
            } else if (l.aboveSince == 0) {
                l.aboveSince = now;
            } else if (now - l.aboveSince > 60_000) {
                // raised for a minute: if it is steady it is a fan / machine, not a person
                float[] ms = l.stats(60);
                if (ms[0] > 0 && ms[1] / ms[0] < 0.3f) {
                    l.base = ms[0];
                    l.dev = Math.max(Math.max(ms[1], ms[0] * 0.15f), 0.0005f);
                    if (!l.fan) addEvent("⚙ steady background on " + l.key + " (fan / machine?) - learned");
                    l.fan = true;
                }
                l.aboveSince = 0;
            }
            // fan switched off: signal stays well below the learned background
            if (l.fan && score < l.base * 0.5f) {
                if (++l.belowCount >= 20) {
                    l.fan = false;
                    l.base = l.stats(20)[0];
                    l.belowCount = 0;
                    addEvent("⚙ fan / machine stopped on " + l.key);
                }
            } else l.belowCount = 0;
        }
        l.thr = l.base + k * l.dev;
        l.graph.add(score, l.thr);
        l.stats.setText(String.format(Locale.US, "%d pings/s · RSSI %.1f ±%.1f dBm · move %.4f · limit %.4f%s%s",
                n * 2, o.optDouble("rssi"), o.optDouble("rstd"), score, l.thr,
                l.fan ? " · ⚙ fan/machine" : "", l.ignored ? " · ignored" : ""));
        l.title.setText(name(l.tx) + " → " + name(l.rx));
        l.title.setTextColor(l.ignored ? MainActivity.DIM : score > l.thr ? MainActivity.ORANGE : MainActivity.TXT);
        evaluate();
    }

    // ================================================================
    //  Room state, activity, breathing
    // ================================================================
    List<Link> liveLinks() {
        List<Link> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Link l : links.values()) if (!l.ignored && now - l.last < 3000 && l.thr > 0) out.add(l);
        return out;
    }

    void evaluate() {
        long now = System.currentTimeMillis();
        List<Link> live = liveLinks();
        float best = 0;
        Link bestL = null;
        boolean anyFan = false;
        for (Link l : live) {
            if (l.ratio() > best) { best = l.ratio(); bestL = l; }
            anyFan |= l.fan;
        }
        level.set(Math.min(best / 2.5f, 1f), best >= 1 ? (best >= 2 ? MainActivity.RED : MainActivity.ORANGE) : MainActivity.GREEN);
        map.invalidate();
        if (calibrating) return;

        String ns;
        if (best >= 2) ns = "STRONG MOTION";
        else if (best >= 1) ns = "MOTION";
        else ns = (now - lastMotion < 3000) ? state : "STILL";
        if (best >= 1) lastMotion = now;
        if (!ns.equals(state)) {
            if (state.equals("STILL") && !ns.equals("STILL")) {
                addEvent("motion on " + (bestL != null ? name(bestL.tx) + " → " + name(bestL.rx) : "?"));
                if (cVib.isChecked()) vibrate();
            } else if (ns.equals("STILL")) addEvent("still");
            state = ns;
        }
        boolean on = running && !live.isEmpty();
        tBig.setText(on ? state : "—");
        tBig.setTextColor(!on ? MainActivity.DIM : state.equals("STILL") ? MainActivity.GREEN
                : state.equals("MOTION") ? MainActivity.ORANGE : MainActivity.RED);

        // activity label from the last 5 s of the strongest link
        String act = "";
        if (on && bestL != null && !state.equals("STILL")) {
            float m = 0, s = 0;
            int n = Math.min(10, bestL.histN);
            float[] r = new float[n];
            for (int i = 0; i < n; i++) { r[i] = bestL.hist[HIST - n + i] / Math.max(bestL.thr, 1e-6f); m += r[i]; }
            if (n > 0) m /= n;
            for (int i = 0; i < n; i++) s += (r[i] - m) * (r[i] - m);
            s = n > 0 ? (float) Math.sqrt(s / n) : 0;
            act = (m >= 1.8f || s >= 0.6f) ? "🚶 walking / big movement" : "🪑 small movement (sitting, typing, hands)";
        } else if (on) {
            act = anyFan ? "⚙ fan / machine running - no person movement" : "empty or very still";
        }
        tActivity.setText(act);

        // breathing (experimental): only when the room is still
        String br = "";
        if (on && state.equals("STILL")) {
            for (Link l : live) {
                if (l.fan) continue;
                float bpm = breathing(l);
                if (bpm > 0) { br = String.format(Locale.US, "🫁 breathing ~%.0f /min on %s → %s (experimental)", bpm, name(l.tx), name(l.rx)); break; }
            }
        }
        tBreath.setText(br);
    }

    /** Look for a slow, regular wave (6-30 per minute) in the sub-channel that varies most. 0 = none found. */
    float breathing(Link l) {
        int n = Math.min(l.histN, 80);              // up to 40 s at 2 samples/s
        if (n < 60) return 0;
        int bands = 0;
        for (int i = HIST - n; i < HIST; i++) if (l.amps[i] == null) return 0; else bands = l.amps[i].length;
        if (bands == 0) return 0;
        int bestBand = 0;
        float bestVar = 0;
        for (int b = 0; b < bands; b++) {
            float m = 0, v = 0;
            for (int i = HIST - n; i < HIST; i++) m += l.amps[i][b];
            m /= n;
            for (int i = HIST - n; i < HIST; i++) v += (l.amps[i][b] - m) * (l.amps[i][b] - m);
            if (v > bestVar) { bestVar = v; bestBand = b; }
        }
        float[] x = new float[n];
        float m = 0;
        for (int i = 0; i < n; i++) { x[i] = l.amps[HIST - n + i][bestBand]; m += x[i]; }
        m /= n;
        for (int i = 0; i < n; i++) x[i] -= m;
        // power spectrum 0.1-0.5 Hz, sample rate 2 Hz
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
        if (cnt == 0 || bestP < 3.5f * (sumP / cnt)) return 0;   // no clear peak
        return bestF * 60;
    }

    void addEvent(String s) {
        events.add(0, new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s);
        while (events.size() > 50) events.remove(events.size() - 1);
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
    //  Drawing views
    // ================================================================
    /** Floor plan: board dots (draggable), link lines coloured by movement, likely spot. */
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
            c.drawRect(pad / 2, pad / 2, w - pad / 2, h - pad / 2, p);   // room outline

            Map<String, float[]> pos = positions();
            if (pos.size() < 2) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(MainActivity.DIM);
                p.setTextSize(r.a.dp(13));
                c.drawText("Pick 2 or more boards above", pad, h / 2f, p);
                return;
            }
            // merge both directions of a pair: take the stronger one
            Map<String, Link> pair = new HashMap<>();
            long now = System.currentTimeMillis();
            for (Link l : r.links.values()) {
                if (now - l.last > 3000) continue;
                String k = l.tx.compareTo(l.rx) < 0 ? l.tx + "|" + l.rx : l.rx + "|" + l.tx;
                Link old = pair.get(k);
                if (old == null || l.ratio() > old.ratio()) pair.put(k, l);
            }
            float sx = 0, sy = 0, sw = 0;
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
                    p.setColor(ratio >= 2 ? MainActivity.RED : ratio >= 1 ? MainActivity.ORANGE : l.fan ? Color.rgb(150, 120, 255) : MainActivity.GREEN);
                    p.setStrokeWidth(r.a.dp(ratio >= 1 ? 3 + (int) Math.min(5, ratio * 2) : 3));
                    if (ratio >= 1) {
                        float wt = Math.min(ratio - 1 + 0.2f, 3f);
                        sx += (ax + bx) / 2 * wt; sy += (ay + by) / 2 * wt; sw += wt;
                    }
                }
                c.drawLine(ax, ay, bx, by, p);
                p.setPathEffect(null);
            }
            // likely spot of movement
            if (sw > 0 && r.running) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(90, 255, 120, 80));
                c.drawCircle(sx / sw, sy / sw, r.a.dp(34), p);
                p.setColor(Color.argb(200, 255, 140, 90));
                c.drawCircle(sx / sw, sy / sw, r.a.dp(10), p);
            }
            // board dots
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
        static int heat(float t) {
            t = Math.max(0, Math.min(1, t));
            if (t < 0.33f) return Color.rgb(10, (int) (40 + t * 3 * 160), (int) (90 + t * 3 * 140));
            if (t < 0.66f) { float u = (t - 0.33f) * 3; return Color.rgb((int) (u * 240), 200, (int) (230 - u * 200)); }
            float u = (t - 0.66f) * 3;
            return Color.rgb(250, (int) (200 - u * 160), 30);
        }
    }
}
