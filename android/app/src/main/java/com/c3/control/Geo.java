package com.c3.control;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Phone GPS + compass, distance/direction maths, the small offline map and the Aim view.
 * Boards have no GPS: each phone tells its board where it is, boards pass it on.
 */
public class Geo implements LocationListener, SensorEventListener {
    public double lat, lon;
    public float acc = 999;
    public long fixAt;
    public String source = "";
    public boolean fix;
    public float heading;          // degrees from north the phone's top points to
    public boolean hasCompass;
    public Runnable onChange;

    private LocationManager lm;
    private SensorManager sm;
    private final float[] rot = new float[9], ori = new float[3];

    public String providers = "";

    @SuppressLint("MissingPermission")
    public void start(Context c) {
        lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        StringBuilder used = new StringBuilder();
        if (lm != null) {
            // fused (Android 12+, same source Google Maps uses), GPS, network (Wi-Fi/cell) and passive
            // (reuses fixes other apps like Google Maps already got). Each one separately: if one is refused
            // (e.g. only "approximate" location allowed), the others still work.
            List<String> list = new ArrayList<>();
            if (android.os.Build.VERSION.SDK_INT >= 31) list.add("fused");
            list.add(LocationManager.GPS_PROVIDER);
            list.add(LocationManager.NETWORK_PROVIDER);
            list.add(LocationManager.PASSIVE_PROVIDER);
            for (String pr : list) {
                try {
                    if (!lm.getAllProviders().contains(pr)) continue;
                    lm.requestLocationUpdates(pr, 2000, 0, this, Looper.getMainLooper());
                    used.append(used.length() > 0 ? ", " : "").append(pr);
                    Location l = lm.getLastKnownLocation(pr);
                    if (l != null && (!fix || l.getAccuracy() < acc)) onLocationChanged(l);
                } catch (Exception ignored) { }
            }
        }
        providers = used.toString();
        sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        if (sm != null) {
            Sensor s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (s != null) { sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI); hasCompass = true; }
        }
    }

    public void stop() {
        try { if (lm != null) lm.removeUpdates(this); } catch (Exception ignored) { }
        if (sm != null) sm.unregisterListener(this);
    }

    @Override public void onLocationChanged(Location l) {
        // keep GPS over a rougher network fix
        long now = System.currentTimeMillis();
        if (fix && l.getAccuracy() > acc * 3 && now - fixAt < 15000) return;   // keep a good recent fix
        lat = l.getLatitude(); lon = l.getLongitude(); acc = l.getAccuracy(); fix = true; fixAt = now;
        source = l.getProvider();
        if (onChange != null) onChange.run();
    }
    @Override public void onStatusChanged(String p, int s, Bundle b) { }
    @Override public void onProviderEnabled(String p) { }
    @Override public void onProviderDisabled(String p) { }

    @Override public void onSensorChanged(SensorEvent e) {
        SensorManager.getRotationMatrixFromVector(rot, e.values);
        SensorManager.getOrientation(rot, ori);
        float h = (float) Math.toDegrees(ori[0]);
        heading = (h + 360) % 360;
    }
    @Override public void onAccuracyChanged(Sensor s, int a) { }

    // ---------- maths ----------
    public static double dist(double la1, double lo1, double la2, double lo2) {
        double R = 6371000, p1 = Math.toRadians(la1), p2 = Math.toRadians(la2);
        double dp = p2 - p1, dl = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static double bearing(double la1, double lo1, double la2, double lo2) {
        double p1 = Math.toRadians(la1), p2 = Math.toRadians(la2), dl = Math.toRadians(lo2 - lo1);
        double y = Math.sin(dl) * Math.cos(p2), x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static String fmtDist(double m) {
        return m < 1000 ? Math.round(m) + " m" : String.format(java.util.Locale.US, "%.2f km", m / 1000);
    }

    public static String compass(double deg) {
        String[] d = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return d[(int) Math.round(((deg % 360) + 360) % 360 / 45.0) % 8];
    }

    static int rssiColor(int r) {
        if (r == 0) return 0xFF7A8794;
        if (r >= -85) return 0xFF34C759;
        if (r >= -97) return 0xFFFF9F0A;
        return 0xFFFF453A;
    }

    // ---------- small offline map ----------
    public static class Pt {
        public String id; public double lat, lon; public int rssi;
        public Pt(String id, double lat, double lon, int rssi) { this.id = id; this.lat = lat; this.lon = lon; this.rssi = rssi; }
    }

    /** Your board in the middle, others at their real distance and direction, rings, turns with the compass. */
    public static class MapView extends View {
        public String meId = "";
        public double meLat, meLon;
        public boolean meKnown, rotate = true;
        public final List<Pt> pts = new ArrayList<>();
        public Geo geo;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dens;

        public MapView(Context c) {
            super(c);
            dens = c.getResources().getDisplayMetrics().density;
            postDelayed(tick, 300);
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() { invalidate(); postDelayed(this, 300); }
        };

        static double niceStep(double max) {
            double[] steps = {100, 200, 250, 500, 1000, 2000, 2500, 5000, 10000, 20000, 50000};
            for (double s : steps) if (max / s <= 3) return s;
            return 100000;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2, R = Math.min(w, h) / 2 - 18 * dens;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF0E141B);
            c.drawRoundRect(0, 0, w, h, 16 * dens, 16 * dens, p);
            p.setTextSize(12 * dens);
            if (!meKnown) {
                p.setColor(0xFF9AA5B1);
                p.setTextAlign(Paint.Align.CENTER);
                c.drawText("Waiting for this board's location (phone GPS)…", cx, cy, p);
                return;
            }
            double maxD = 300;
            for (Pt q : pts) maxD = Math.max(maxD, dist(meLat, meLon, q.lat, q.lon));
            double step = niceStep(maxD * 1.1);
            double scale = R / (step * 3);
            float rotDeg = (rotate && geo != null && geo.hasCompass) ? -geo.heading : 0;

            // rings
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1 * dens);
            p.setTextAlign(Paint.Align.LEFT);
            for (int i = 1; i <= 3; i++) {
                float r = (float) (step * i * scale);
                p.setColor(0xFF2A3644);
                c.drawCircle(cx, cy, r, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF6B7785);
                c.drawText(fmtDist(step * i), cx + 4 * dens, cy - r + 13 * dens, p);
                p.setStyle(Paint.Style.STROKE);
            }
            // north marker
            c.save();
            c.rotate(rotDeg, cx, cy);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFFF453A);
            Path n = new Path();
            n.moveTo(cx, cy - R - 12 * dens); n.lineTo(cx - 6 * dens, cy - R); n.lineTo(cx + 6 * dens, cy - R); n.close();
            c.drawPath(n, p);
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(Color.WHITE);
            p.setFakeBoldText(true);
            c.drawText("N", cx, cy - R + 14 * dens, p);
            p.setFakeBoldText(false);

            // other boards
            for (Pt q : pts) {
                double d = dist(meLat, meLon, q.lat, q.lon), b = Math.toRadians(bearing(meLat, meLon, q.lat, q.lon));
                float x = cx + (float) (Math.sin(b) * d * scale), y = cy - (float) (Math.cos(b) * d * scale);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(0x553A8DFF);
                p.setStrokeWidth(2 * dens);
                c.drawLine(cx, cy, x, y, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(rssiColor(q.rssi));
                c.drawCircle(x, y, 8 * dens, p);
                c.save();
                c.rotate(-rotDeg, x, y);   // keep labels upright
                p.setColor(Color.WHITE);
                p.setTextAlign(Paint.Align.CENTER);
                c.drawText(q.id + " · " + fmtDist(d) + (q.rssi != 0 ? " · " + q.rssi : ""), x, y - 13 * dens, p);
                c.restore();
            }
            c.restore();
            // me
            p.setColor(0xFF3A8DFF);
            c.drawCircle(cx, cy, 9 * dens, p);
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.CENTER);
            c.drawText(meId + " (you)", cx, cy + 24 * dens, p);
            if (rotate && geo != null && geo.hasCompass) {
                p.setColor(0xFF9AA5B1);
                p.setTextAlign(Paint.Align.LEFT);
                c.drawText("▲ = where your phone points", 10 * dens, h - 10 * dens, p);
            }
        }
    }

    // ---------- Aim view ----------
    /** Big signal number, arrow to the other board, best value, beep that rises with signal. */
    public static class AimView extends View {
        public String target = "";
        public int rssi, best = -200;
        public String link = "";
        public float bestHeading = -1;
        public double targetBearing = -1, targetDist = -1;
        public long lastAt;
        public Geo geo;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float dens;

        public AimView(Context c) {
            super(c);
            dens = c.getResources().getDisplayMetrics().density;
            postDelayed(tick, 150);
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() { invalidate(); postDelayed(this, 150); }
        };

        public void reading(String lk, int r) {
            rssi = r; link = lk; lastAt = System.currentTimeMillis();
            if (r > best) { best = r; if (geo != null && geo.hasCompass) bestHeading = geo.heading; }
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2;
            p.setTextAlign(Paint.Align.CENTER);
            boolean fresh = System.currentTimeMillis() - lastAt < 3000;
            p.setColor(fresh ? rssiColor(rssi) : 0xFF7A8794);
            p.setFakeBoldText(true);
            p.setTextSize(72 * dens);
            c.drawText(lastAt == 0 ? "…" : rssi + "", cx, 90 * dens, p);
            p.setFakeBoldText(false);
            p.setTextSize(15 * dens);
            p.setColor(0xFFB8C2CC);
            c.drawText("dBm from " + target + (link.length() > 0 ? " · " + linkName(link) : "") + (fresh ? "" : " · waiting…"), cx, 118 * dens, p);
            p.setColor(0xFF34C759);
            c.drawText(best > -200 ? "Best: " + best + " dBm" + (bestHeading >= 0 ? " at " + Math.round(bestHeading) + "° " + compass(bestHeading) : "") : "", cx, 144 * dens, p);

            // arrow to the other board (needs both locations + compass)
            float acy = 150 * dens + (h - 150 * dens) / 2, ar = Math.min(w, h - 150 * dens) / 2 - 20 * dens;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * dens);
            p.setColor(0xFF2A3644);
            c.drawCircle(cx, acy, ar, p);
            p.setStyle(Paint.Style.FILL);
            if (targetBearing >= 0 && geo != null && geo.hasCompass) {
                float rel = (float) (targetBearing - geo.heading);
                c.save();
                c.rotate(rel, cx, acy);
                p.setColor(0xFF3A8DFF);
                Path a = new Path();
                a.moveTo(cx, acy - ar + 6 * dens); a.lineTo(cx - 22 * dens, acy - ar + 50 * dens); a.lineTo(cx + 22 * dens, acy - ar + 50 * dens); a.close();
                c.drawPath(a, p);
                p.setStrokeWidth(6 * dens);
                c.drawLine(cx, acy - ar + 40 * dens, cx, acy + ar * 0.3f, p);
                c.restore();
                p.setColor(Color.WHITE);
                p.setTextSize(14 * dens);
                float off = ((rel % 360) + 540) % 360 - 180;
                c.drawText(Math.abs(off) < 8 ? "✓ pointing at " + target : (off > 0 ? "turn right " : "turn left ") + Math.round(Math.abs(off)) + "°", cx, acy + ar * 0.55f, p);
                c.drawText(fmtDist(targetDist) + " · " + Math.round(targetBearing) + "° " + compass(targetBearing), cx, acy + ar * 0.55f + 20 * dens, p);
            } else {
                p.setColor(0xFF9AA5B1);
                p.setTextSize(13 * dens);
                c.drawText("No location for both boards - aim by the number", cx, acy, p);
                c.drawText("Turn slowly, stop where it is highest", cx, acy + 20 * dens, p);
            }
        }

        static String linkName(String c) {
            switch (c) { case "bt": return "BT LR"; case "en": return "ESP-NOW"; case "lr": return "ESP-NOW LR"; default: return c; }
        }
    }

    // ---------- beep that rises with signal ----------
    public static class Beeper {
        private volatile boolean run;
        public volatile int rssi = -110;
        public volatile long lastAt;

        public void start() {
            if (run) return;
            run = true;
            new Thread(() -> {
                int sr = 22050;
                while (run) {
                    boolean fresh = System.currentTimeMillis() - lastAt < 3000;
                    if (!fresh) { sleep(200); continue; }
                    // -110 dBm -> 300 Hz, -50 dBm -> 1800 Hz; stronger = faster beeps too
                    float t = Math.max(0, Math.min(1, (rssi + 110) / 60f));
                    double f = 300 + t * 1500;
                    int ms = 70, n = sr * ms / 1000;
                    short[] buf = new short[n];
                    for (int i = 0; i < n; i++) {
                        double env = Math.min(1, Math.min(i, n - i) / (sr * 0.005));
                        buf[i] = (short) (Math.sin(2 * Math.PI * f * i / sr) * 9000 * env);
                    }
                    try {
                        @SuppressWarnings("deprecation")
                        AudioTrack at = new AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                                AudioFormat.ENCODING_PCM_16BIT, n * 2, AudioTrack.MODE_STATIC);
                        at.write(buf, 0, n);
                        at.play();
                        sleep(ms + 10);
                        at.release();
                    } catch (Exception ignored) { }
                    sleep((long) (500 - t * 400));
                }
            }).start();
        }

        public void stop() { run = false; }

        private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
    }
}
