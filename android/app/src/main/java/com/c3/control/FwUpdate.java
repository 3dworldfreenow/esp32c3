package com.c3.control;

import android.app.AlertDialog;
import android.graphics.Color;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * Over-the-air firmware update, done entirely by the app:
 *  1. download the newest app-only firmware from the GitHub release (needs internet once),
 *  2. send it to the board over the Wi-Fi link (phone joined the board's hotspot),
 *     the board checks a SHA-256 checksum, installs it in its spare slot and restarts.
 * If anything goes wrong the board keeps running its old firmware.
 */
class FwUpdate {
    static final String BASE = "https://github.com/3dworldfreenow/esp32c3/releases/download/latest/";
    final MainActivity a;
    volatile boolean busy;          // while true no other commands go out on the Wi-Fi link
    String latest = "";
    AlertDialog dlg;
    ProgressBar bar;
    TextView tMsg;
    TextView tInfo, tSpread;
    final StringBuilder spreadLog = new StringBuilder();

    void spreadAll() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        JSONObject st = a.lastStatus;
        String cur = st != null ? st.optString("fw") : "?";
        a.confirm("Board " + a.myBoard + " (firmware " + cur + ") will send its firmware to every other board it hears, one by one.\n\n"
                + "Each board restarts when done. Takes ~1 min per board. Update this board first (step 2) if it is not the newest.", () -> {
            spreadLog.setLength(0);
            a.send("SPREAD all");
        });
    }

    FwUpdate(MainActivity a) { this.a = a; }

    File file() { return new File(a.getFilesDir(), "fw-app.bin"); }

    String dlVersion() { return file().exists() ? a.prefs.getString("fwDlVer", "") : ""; }

    /** settings card */
    void addTo(LinearLayout s) {
        LinearLayout g = a.group(s, "⬆  Firmware update (over the air)");
        g.addView(a.text("No USB needed: the app downloads the newest firmware, then sends it to your board over Wi-Fi. "
                + "The board checks it and keeps its old firmware if anything goes wrong.", 12, false, MainActivity.DIM));
        g.addView(a.row(a.pill("⬆ Update ALL boards (one tap)", MainActivity.GREEN, Color.BLACK, v -> updateAll())));
        tInfo = a.text("", 13, false, MainActivity.TXT);
        tInfo.setTypeface(android.graphics.Typeface.MONOSPACE);
        g.addView(tInfo);
        g.addView(a.text("Or step by step:", 12, true, MainActivity.DIM));
        g.addView(a.row(
                a.pill("1 · Download latest", MainActivity.CARD2, MainActivity.TXT, v -> download()),
                a.pill("2 · Install on board", MainActivity.BLUE, Color.WHITE, v -> install())));
        g.addView(a.row(a.pill("3 · Update all other boards", MainActivity.ORANGE, Color.BLACK, v -> spreadAll())));
        g.addView(a.text("Step 3: this board sends its own firmware to every other board it hears (Wi-Fi, one at a time, "
                + "each checks the fingerprint). Works by Bluetooth too. Boards already on the same version are skipped. "
                + "The other boards need version 3.19 or newer once.", 11, false, MainActivity.DIM));
        tSpread = a.text("", 12, false, MainActivity.ACC);
        g.addView(tSpread);
        g.addView(a.text("Step 2 needs the Wi-Fi link: join the board's hotspot C3-xxxx (password 12345678) and wait for \"Wi-Fi\" in the top bar. "
                + "One-time: boards flashed before version 3.19 need one last USB flash (new memory layout) - after that, updates are over the air.", 11, false, MainActivity.DIM));
        showInfo();
        checkOnline();
    }

    boolean pendingSpread, autoFlow;

    String newest() {   // the higher of: online now, downloaded in the app
        String d = dlVersion();
        if (d.isEmpty()) return latest;
        if (latest.isEmpty()) return d;
        return older(d, latest) ? latest : d;
    }

    static boolean older(String have, String want) {
        try {
            String[] h = have.split("\\."), x = want.split("\\.");
            for (int i = 0; i < Math.max(h.length, x.length); i++) {
                int hv = i < h.length ? Integer.parseInt(h[i]) : 0, xv = i < x.length ? Integer.parseInt(x[i]) : 0;
                if (hv != xv) return hv < xv;
            }
        } catch (Exception ignored) { }
        return false;
    }

    void checkOnline() {
        a.io.execute(() -> {   // newest version online (tiny file)
            try { latest = new String(get(BASE + "fw-version.txt"), "UTF-8").trim().split("\\s+")[0]; a.ui.post(this::showInfo); } catch (Exception ignored) { }
        });
    }

    void showInfo() {
        if (tInfo == null) return;
        JSONObject st = a.lastStatus;
        String nw = newest();
        StringBuilder b = new StringBuilder();
        b.append("Newest: ").append(nw.isEmpty() ? "? (tap Download)" : nw)
                .append(dlVersion().isEmpty() ? "" : "  · in app " + file().length() / 1024 + " KB").append("\n\n");
        if (st == null) b.append("Not connected to a board");
        else {
            String fw = st.optString("fw");
            b.append(String.format("%-6s %-6s %s  (this board, %s)\n", st.optString("id"), fw,
                    nw.isEmpty() ? "" : older(fw, nw) ? "⬆" : "✓", a.tcpUp ? "Wi-Fi" : "Bluetooth"));
            org.json.JSONArray pa = st.optJSONArray("peers");
            if (pa != null) for (int i = 0; i < pa.length(); i++) {
                JSONObject p = pa.optJSONObject(i);
                if (p == null) continue;
                String pf = p.optString("fw", "?");
                boolean lost = "lost".equals(p.optString("via"));
                b.append(String.format("%-6s %-6s %s  (%s)\n", p.optString("id"), pf,
                        lost ? "–" : pf.equals("?") ? "?" : nw.isEmpty() ? "" : older(pf, nw) ? "⬆" : "✓",
                        lost ? "not heard" : MainActivity.viaName(p.optString("via"))));
            }
            b.append("\n✓ up to date · ⬆ needs update · ? older firmware (shows after its update)");
        }
        tInfo.setText(b.toString());
        // after this board restarted on the new firmware, continue with the others
        if (pendingSpread && st != null && a.connected() && !nw.isEmpty() && !older(st.optString("fw"), nw)) {
            pendingSpread = false;
            a.send("SPREAD all");
            a.toast("This board is on " + st.optString("fw") + " - now updating the other boards");
        }
    }

    /** one tap: download if needed -> install on this board if needed -> this board updates the others */
    void updateAll() {
        if (!a.connected()) { a.toast("Connect to a board first"); return; }
        // the board has internet itself (3.25+): it downloads from GitHub - no phone internet or board Wi-Fi needed
        JSONObject st0 = a.lastStatus, net0 = st0 != null ? st0.optJSONObject("net") : null;
        if (net0 != null && net0.optInt("up") == 1 && !older(st0.optString("fw"), "3.25")) {
            String nw = newest();
            a.confirm("Board " + a.myBoard + " is online, so it downloads the newest firmware" + (nw.isEmpty() ? "" : " (" + nw + ")")
                    + " from the internet itself, installs it, then updates every other board.\n\n"
                    + "Works over Bluetooth too. ~5-10 min; boards restart.",
                    () -> a.send("OTAURL https://github.com/3dworldfreenow/esp32c3/releases/download/latest/C3_Control-app.bin spread"));
            return;
        }
        if (!file().exists() || (!latest.isEmpty() && older(dlVersion(), latest))) {
            autoFlow = true;
            download();
            return;
        }
        JSONObject st = a.lastStatus;
        String fw = st != null ? st.optString("fw") : "";
        if (older(fw, dlVersion())) {
            if (!a.tcpUp) {
                a.toast("Board " + a.myBoard + " needs " + dlVersion() + " first: join its Wi-Fi \"C3-" + a.myBoard + "\" (password 12345678), then tap again");
                return;
            }
            a.confirm("Update board " + a.myBoard + " (" + fw + " → " + dlVersion() + "), then it updates all other boards it hears?\n\n"
                    + "~1 min per board. Keep the phone near.", () -> { pendingSpread = true; begin(); });
            return;
        }
        a.confirm("Board " + a.myBoard + " already has " + fw + ". Send it to all other boards now?", () -> a.send("SPREAD all"));
    }

    // ---------------- download ----------------
    void download() {
        a.toast("Downloading firmware…");
        a.io.execute(() -> {
            try {
                String ver = new String(get(BASE + "fw-version.txt"), "UTF-8").trim().split("\\s+")[0];
                byte[] bin = get(BASE + "C3_Control-app.bin");
                if (bin.length < 100_000 || (bin[0] & 0xFF) != 0xE9) throw new Exception("file is not a firmware image");
                try (FileOutputStream o = new FileOutputStream(file())) { o.write(bin); }
                a.prefs.edit().putString("fwDlVer", ver).putString("fwDlSha", sha(bin)).apply();
                latest = ver;
                a.ui.post(() -> {
                    a.toast("Firmware " + ver + " downloaded (" + bin.length / 1024 + " KB)");
                    showInfo();
                    if (autoFlow) { autoFlow = false; updateAll(); }
                });
            } catch (Exception e) {
                a.ui.post(() -> { autoFlow = false; a.toast("Download failed: " + e.getMessage() + " - is the phone online?"); });
            }
        });
    }

    static byte[] get(String url) throws Exception {
        for (int hop = 0; hop < 5; hop++) {   // GitHub redirects to its file server
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { url = c.getHeaderField("Location"); c.disconnect(); continue; }
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return b.toByteArray();
            }
        }
        throw new Exception("too many redirects");
    }

    static String sha(byte[] b) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder s = new StringBuilder();
        for (byte x : h) s.append(String.format("%02x", x));
        return s.toString();
    }

    // ---------------- install ----------------
    void install() {
        if (!file().exists()) { a.toast("Download the firmware first (step 1)"); return; }
        if (!a.connected() || !a.tcpUp) { a.toast("Connect to the board over Wi-Fi first (join its hotspot C3-xxxx)"); return; }
        JSONObject st = a.lastStatus;
        String cur = st != null ? st.optString("fw") : "?";
        a.confirm("Install firmware " + dlVersion() + " on board " + a.myBoard + " (now " + cur + ")?\n\n"
                + "Takes about 20-60 s. Keep the phone near the board. The board restarts at the end.", this::begin);
    }

    void begin() {
        busy = true;
        LinearLayout box = a.vbox();
        box.setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(8));
        tMsg = a.text("Asking the board to get ready…", 14, false, MainActivity.TXT);
        box.addView(tMsg);
        bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        box.addView(bar);
        dlg = new AlertDialog.Builder(a).setTitle("⬆ Updating board " + a.myBoard).setView(box).setCancelable(false)
                .setNegativeButton("Hide", null).create();
        dlg.show();
        long size = file().length();
        String shaHex = a.prefs.getString("fwDlSha", "");
        a.io.execute(() -> a.tcpWrite("OTA " + size + " " + shaHex));
        a.ui.postDelayed(() -> { if (busy && bar.getProgress() == 0 && tMsg.getText().toString().startsWith("Asking")) fail("board did not answer - is it on firmware 3.19 with the OTA layout?"); }, 8000);
    }

    /** lines from the board; true = handled */
    boolean onLine(JSONObject o) {
        String t = o.optString("t");
        if (t.equals("spread")) {
            String m = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "  " + o.optString("msg");
            spreadLog.insert(0, m + "\n");
            if (spreadLog.length() > 1500) spreadLog.setLength(1500);
            if (tSpread != null) tSpread.setText(spreadLog.toString().trim());
            a.log("⬆ " + o.optString("msg"));
            if (o.optInt("busy") == 0) a.toast(o.optString("msg"));
            return true;
        }
        if (t.equals("ota")) {
            switch (o.optString("st")) {
                case "ready": stream(); break;
                case "prog": {
                    long got = o.optLong("got"), size = Math.max(1, o.optLong("size"));
                    if (bar != null) bar.setProgress((int) (got * 1000 / size));
                    if (tMsg != null) tMsg.setText(String.format(java.util.Locale.US, "Board installed %d of %d KB…", got / 1024, size / 1024));
                    break;
                }
                case "done":
                    busy = false;
                    if (bar != null) bar.setProgress(1000);
                    if (tMsg != null) tMsg.setText("✓ Update installed and checked. The board is restarting - it reconnects in ~10 s.");
                    a.log("⬆ Board " + a.myBoard + " updated to " + dlVersion());
                    if (dlg != null) dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setText("Close");
                    break;
            }
            return true;
        }
        if (busy && t.equals("err")) { fail(o.optString("msg")); return true; }
        return false;
    }

    void stream() {
        if (tMsg != null) tMsg.setText("Sending firmware…");
        a.io.execute(() -> {
            try (FileInputStream in = new FileInputStream(file())) {
                OutputStream out = a.tcpOut;
                if (out == null) throw new Exception("Wi-Fi link lost");
                byte[] buf = new byte[4096];
                long sent = 0, size = file().length();
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    sent += n;
                    final long s = sent;
                    if ((s & 0x7FFF) < 4096) a.ui.post(() -> { if (tMsg != null && bar != null && bar.getProgress() < 1000)
                        tMsg.setText(String.format(java.util.Locale.US, "Sending… %d of %d KB", s / 1024, size / 1024)); });
                }
                out.flush();
            } catch (Exception e) {
                a.ui.post(() -> fail(e.getMessage()));
            }
        });
    }

    void fail(String why) {
        if (!busy) return;
        busy = false;
        pendingSpread = false;
        if (tMsg != null) tMsg.setText("✗ Update failed: " + why + "\nThe board keeps its old firmware.");
        if (dlg != null) dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setText("Close");
        a.log("⬆ Update failed: " + why);
    }
}
