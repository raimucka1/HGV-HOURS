package io.github.raimucka1.hgvhours;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

/*
 * Watches the phone's GPS while you are on Other work or Driving, also when the
 * app is closed. Same rules as inside the app: about 15 seconds moving switches
 * Other work to Driving, about 90 seconds stopped switches Driving back to Other
 * work. It never touches a break, POA, a rest or being switched off.
 *
 * It does not change the log itself. It only notes "Driving from 10:02" or
 * "Other work from 11:15"; the app puts those into the log as soon as it is
 * open (straight away if it is open already).
 */
public class DriveService extends Service implements LocationListener {
    static final String PREFS = "hgv_native";
    private static final String CHANNEL = "driving";
    private static final int NOTE_ID = 1;
    private static final long START_CONFIRM_MS = 15_000;
    private static final long STOP_CONFIRM_MS = 90_000;
    private static final long MAX_GAP_MS = 30_000;
    private static final Object LOCK = new Object();

    static volatile boolean running = false;
    static volatile double speedKmh = 0;
    /* Set by the app screen while it exists, so a switch reaches the log at once. */
    static volatile Runnable listener = null;

    private LocationManager lm;
    private Location lastLoc;
    private double ema = -1;
    private long lastT = 0, resumeMs = 0, stillMs = 0, movingSince = 0, stillSince = 0;
    private String shown = null;

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isWork(String status) {
        return "other_work".equals(status) || "driving".equals(status);
    }

    /* The app tells us what you are doing now; start or stop watching to match. */
    static void configure(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            boolean enabled = o.optBoolean("enabled", true);
            String status = o.optString("status", "off");
            float thr = (float) o.optDouble("thresholdMps", 1.34);
            long until = o.optLong("until", 0);
            SharedPreferences p = prefs(c);
            synchronized (LOCK) {
                // Switches the app has not collected yet come first: it collects
                // them and then sends its status again.
                boolean pending = new JSONArray(p.getString("events", "[]")).length() > 0;
                String keep = pending ? p.getString("status", status) : status;
                if (p.getBoolean("enabled", !enabled) != enabled || p.getFloat("thr", -1f) != thr
                        || p.getLong("until", -1) != until || !keep.equals(p.getString("status", ""))) {
                    p.edit().putBoolean("enabled", enabled).putFloat("thr", thr)
                            .putLong("until", until).putString("status", keep).commit();
                }
                status = keep;
            }
            boolean watch = enabled && isWork(status)
                    && (until == 0 || until > System.currentTimeMillis())
                    && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            Intent i = new Intent(c, DriveService.class);
            if (watch && !running) {
                c.startForegroundService(i);
            } else if (!watch && running) {
                c.stopService(i);
            }
        } catch (Exception e) {
            // never let this break the app screen
        }
    }

    /* Hands over the switches noted so far, and forgets them. */
    static String takeEvents(Context c) {
        synchronized (LOCK) {
            SharedPreferences p = prefs(c);
            String s = p.getString("events", "[]");
            if (!"[]".equals(s)) {
                p.edit().putString("events", "[]").commit();
            }
            return s;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String status = prefs(this).getString("status", "other_work");
        try {
            Notification n = note(status);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTE_ID, n);
            }
            shown = status;
        } catch (Exception e) {
            // not allowed right now (for example restarted by the phone in the background)
            stopSelf();
            return START_NOT_STICKY;
        }
        if (lm == null) {
            try {
                lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
                running = true;
            } catch (Exception e) {
                // no location permission, or no GPS on this phone
                lm = null;
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (lm != null) {
            try {
                lm.removeUpdates(this);
            } catch (Exception e) {
                // already gone
            }
        }
        lm = null;
        running = false;
        speedKmh = 0;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onLocationChanged(Location loc) {
        long t = System.currentTimeMillis();
        SharedPreferences p = prefs(this);
        String status = p.getString("status", "off");
        long until = p.getLong("until", 0);
        if (!p.getBoolean("enabled", true) || !isWork(status) || (until > 0 && t >= until)) {
            stopSelf(); // switched off, on a break or rest, or a booked rest has begun
            return;
        }
        if (!status.equals(shown)) {
            showNote(status); // changed in the app
            resumeMs = 0;
            stillMs = 0;
            movingSince = 0;
            stillSince = 0;
        }
        double raw;
        if (loc.hasSpeed()) {
            raw = loc.getSpeed();
        } else if (lastLoc != null && t > lastT) {
            raw = loc.distanceTo(lastLoc) / ((t - lastT) / 1000.0);
        } else {
            raw = 0;
        }
        lastLoc = loc;
        ema = ema < 0 ? raw : ema * 0.7 + raw * 0.3;
        speedKmh = Math.max(0, ema * 3.6);
        long dt = lastT > 0 ? Math.min(t - lastT, MAX_GAP_MS) : 0;
        lastT = t;
        double thr = Math.max(p.getFloat("thr", 1.34f), 0.15f);
        if (ema >= thr) {
            // moving: Driving from the moment movement began, once it lasts
            stillMs = 0;
            stillSince = 0;
            if (movingSince == 0) movingSince = t;
            resumeMs += dt;
            if ("other_work".equals(status) && resumeMs >= START_CONFIRM_MS) {
                record("other_work", "driving", movingSince);
            }
        } else {
            // stopped: back to Other work from the moment it stopped, once it lasts
            resumeMs = 0;
            movingSince = 0;
            if ("driving".equals(status)) {
                if (stillSince == 0) stillSince = t;
                stillMs += dt;
                if (stillMs >= STOP_CONFIRM_MS) {
                    record("driving", "other_work", stillSince);
                }
            }
        }
    }

    private void record(String from, String to, long at) {
        synchronized (LOCK) {
            SharedPreferences p = prefs(this);
            try {
                JSONArray q = new JSONArray(p.getString("events", "[]"));
                JSONObject ev = new JSONObject();
                ev.put("from", from);
                ev.put("to", to);
                ev.put("at", at);
                q.put(ev);
                p.edit().putString("events", q.toString()).putString("status", to).commit();
            } catch (Exception e) {
                return;
            }
        }
        resumeMs = 0;
        stillMs = 0;
        movingSince = 0;
        stillSince = 0;
        showNote(to);
        Runnable r = listener;
        if (r != null) r.run();
    }

    private void showNote(String status) {
        shown = status;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.notify(NOTE_ID, note(status));
        } catch (Exception e) {
            // notifications turned off: detection carries on anyway
        }
    }

    private Notification note(String status) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Driving detection", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while HGV Hours is watching for driving");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text = "driving".equals(status)
                ? "Driving — switches to Other work when you stop"
                : "Other work — switches to Driving when you move off";
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle("HGV Hours")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    // Older phones call these; nothing to do.
    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }
}
