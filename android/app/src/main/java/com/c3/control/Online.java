package com.c3.control;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ☁ Online: use the boards through the online server (iot.opirsys.com) from anywhere.
 * The board with internet reports every minute; the app reads that report and queues commands
 * that the board runs at its next report (every 5 s for 2 minutes after a command).
 */
class Online {
    final MainActivity a;
    final ExecutorService ex = Executors.newSingleThreadExecutor();
    volatile boolean on;
    long lastEv = -1;
    String ago = "", gw = "", err = "";
    Runnable timer;
    long fastUntil;

    Online(MainActivity a) { this.a = a; }

    String base() { return a.prefs.getString("srvUrl", "https://iot.opirsys.com").replaceAll("/+$", ""); }
    String key() { return a.prefs.getString("srvKey", ""); }

    void toggle() { if (on) stop(); else start(); }

    void start() {
        if (key().isEmpty()) { a.toast("Set the server and key first: 🌐 Net → 3 · Online server"); return; }
        on = true;
        a.onlineUp = true;
        lastEv = -1; ago = ""; err = "";
        a.state("☁ Online · connecting to " + base().replace("https://", "") + "…");
        a.log("☁ Online mode: boards through " + base());
        timer = new Runnable() {
            @Override public void run() {
                if (!on) return;
                poll();
                a.ui.postDelayed(this, System.currentTimeMillis() < fastUntil ? 4000 : 10000);
            }
        };
        a.ui.post(timer);
        a.onlineChanged();
    }

    void stop() {
        if (!on) return;
        on = false;
        a.onlineUp = false;
        if (timer != null) a.ui.removeCallbacks(timer);
        a.log("☁ Online mode off");
        a.onlineChanged();
    }

    String label() {
        if (!err.isEmpty()) return "☁ Online · ✗ " + err;
        if (gw.isEmpty()) return "☁ Online · waiting for the first report";
        return "☁ Online · board " + gw + " · report " + ago;
    }

    String http(String method, String path, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestMethod(method);
        c.setRequestProperty("X-C3-Key", key());
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while (in != null && (r = in.read(buf)) > 0) bo.write(buf, 0, r);
        String txt = bo.toString("UTF-8");
        if (code != 200) {
            String m = txt;
            try { m = new JSONObject(txt).optString("error", txt); } catch (Exception ignored) { }
            throw new Exception("server " + code + ": " + m.substring(0, Math.min(80, m.length())));
        }
        return txt;
    }

    void poll() {
        ex.execute(() -> {
            try {
                JSONObject s = new JSONObject(http("GET", "/api/v1/c3/state", null));
                a.ui.post(() -> { if (on) apply(s); });
            } catch (Exception e) {
                a.ui.post(() -> { if (!on) return; err = e.getMessage() == null ? "no connection" : e.getMessage(); a.state(label()); });
            }
        });
    }

    /** turn the server's view into what a board would send the app */
    void apply(JSONObject s) {
        err = "";
        JSONArray bs = s.optJSONArray("boards");
        JSONObject g = null;
        if (bs != null) for (int i = 0; i < bs.length(); i++) {
            JSONObject b = bs.optJSONObject(i);
            if (b != null && "internet".equals(b.optString("via")) && (g == null || b.optBoolean("online"))) g = b;
        }
        if (g == null) {
            gw = "";
            a.state(label());
            return;
        }
        gw = g.optString("id");
        ago = g.optString("ago");
        try {
            JSONObject st = new JSONObject();
            st.put("t", "st");
            st.put("id", gw);
            st.put("nick", g.optString("nick"));
            st.put("fw", g.optString("fw"));
            for (String k : new String[]{"temp", "heap", "up", "ch", "net"}) if (g.has(k)) st.put(k, g.opt(k));
            if (g.has("lat") && !g.isNull("lat")) { st.put("la", g.opt("lat")); st.put("lo", g.opt("lon")); }
            if (g.has("pname") && !g.isNull("pname")) st.put("pn", g.optString("pname"));
            st.put("key", Long.parseLong(a.prefs.getString("key", "8989").replaceAll("\\D", "0")));
            st.put("users", new JSONArray());
            st.put("online", 1);
            JSONArray peers = new JSONArray();
            for (int i = 0; i < bs.length(); i++) {
                JSONObject b = bs.optJSONObject(i);
                if (b == null || b == g) continue;
                JSONObject p = new JSONObject();
                p.put("id", b.optString("id"));
                p.put("nick", b.optString("nick"));
                p.put("fw", b.optString("fw"));
                p.put("via", b.optBoolean("online") ? b.optString("via", "espnow") : "lost");
                p.put("rssi", b.optInt("rssi"));
                p.put("age", b.optBoolean("online") ? 5 : 9999);
                if (b.has("lat") && !b.isNull("lat")) { p.put("la", b.opt("lat")); p.put("lo", b.opt("lon")); }
                if (b.has("pname") && !b.isNull("pname")) p.put("pn", b.optString("pname"));
                if (b.optInt("gw") == 1) { p.put("gw", 1); p.put("gwok", 1); }
                peers.put(p);
            }
            st.put("peers", peers);
            a.handleLine(st.toString(), "online");
        } catch (Exception e) {
            a.log("☁ " + e.getMessage());
        }
        // board messages since last time (chat, replies, update progress) - oldest first
        JSONArray ev = s.optJSONArray("events");
        long max = lastEv;
        if (ev != null) for (int i = ev.length() - 1; i >= 0; i--) {
            JSONObject e = ev.optJSONObject(i);
            if (e == null) continue;
            long id = e.optLong("id");
            if (id > max) max = id;
            if (lastEv < 0 || id <= lastEv) continue;   // first look: don't replay old messages
            JSONObject d = e.optJSONObject("data");
            if (d != null) a.handleLine(d.toString(), "online");
        }
        lastEv = Math.max(max, 0);
        a.state(label());
    }

    /** a command for the board, through the server */
    void command(String c) {
        fastUntil = System.currentTimeMillis() + 150000;
        ex.execute(() -> {
            try {
                http("POST", "/api/v1/c3/command", new JSONObject().put("cmd", c).toString());
                a.ui.post(() -> a.toast("☁ Sent - board " + (gw.isEmpty() ? "" : gw + " ") + "runs it at its next report (≤ 1 min)"));
            } catch (Exception e) {
                a.ui.post(() -> a.toast("☁ " + e.getMessage()));
            }
        });
    }
}
