package com.nova.apex.wallpaper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

// Automatic updates: checks GitHub for a newer "Nova Apex build N" every few hours (and soon after
// Colin leaves the app), downloads it and installs it with no tap where Android allows that
// (Android 12+, once Nova installed itself). Never while Nova is on screen. It uses JobScheduler only:
// no alarms, no wake-ups at set times, nothing that could touch the phone's alarm clock.
public class U extends JobService {
    static final String PREFS = "nova_upd";
    static final String RELEASES = "https://api.github.com/repos/ckwebb2187/Nova-Dashboard/releases/latest";
    static final String ACTION_RESULT = "com.nova.apex.wallpaper.AUTO_UPDATE_RESULT";
    private static final int JOB_PERIODIC = 4242;
    private static final int JOB_SOON = 4243;

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean auto(Context c) {
        return prefs(c).getBoolean("auto", true);
    }

    static void setAuto(Context c, boolean on) {
        prefs(c).edit().putBoolean("auto", on).apply();
        schedule(c);
    }

    // Every 3 hours, on any network, kept across restarts
    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            if (!auto(c)) {
                js.cancel(JOB_PERIODIC);
                js.cancel(JOB_SOON);
                return;
            }
            for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_PERIODIC) return;
            js.schedule(new JobInfo.Builder(JOB_PERIODIC, new ComponentName(c, U.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(3 * 60 * 60 * 1000L)
                    .setPersisted(true)
                    .build());
        } catch (Exception ignored) {
        }
    }

    // A one-time check shortly after Colin leaves the app, at most every 20 minutes
    static void soon(Context c) {
        try {
            if (!auto(c)) return;
            long last = prefs(c).getLong("checked", 0);
            if (System.currentTimeMillis() - last < 20 * 60 * 1000L) return;
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            js.schedule(new JobInfo.Builder(JOB_SOON, new ComponentName(c, U.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(15 * 1000L)
                    .setOverrideDeadline(10 * 60 * 1000L)
                    .build());
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!auto(this)) return false;
        new Thread(() -> {
            try {
                check(this);
            } catch (Exception ignored) {
            }
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    static long myCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "NovaApex");
        try {
            if (c.getResponseCode() != 200) throw new Exception("GitHub " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    static void check(Context ctx) throws Exception {
        if (L.appVisible) return;   // never pull the app out from under him; the next check gets it
        SharedPreferences p = prefs(ctx);
        p.edit().putLong("checked", System.currentTimeMillis()).apply();
        JSONObject rel = new JSONObject(get(RELEASES));
        long code = 0;
        try { code = Long.parseLong(rel.optString("tag_name", "").replaceAll("\\D", "")); } catch (Exception ignored) { }
        if (code <= myCode(ctx)) return;
        String url = null;
        JSONArray assets = rel.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.optString("name", "").toLowerCase().endsWith(".apk")) { url = a.optString("browser_download_url", null); break; }
        }
        if (url == null || !url.startsWith("https://github.com/")) return;
        // One try per build every 6 hours, so a refused install doesn't loop
        if (p.getLong("tried", 0) == code && System.currentTimeMillis() - p.getLong("triedAt", 0) < 6 * 60 * 60 * 1000L) return;
        p.edit().putLong("tried", code).putLong("triedAt", System.currentTimeMillis()).apply();

        File apk = new File(ctx.getCacheDir(), "auto-update.apk");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        try {
            if (c.getResponseCode() >= 400) throw new Exception("Download failed");
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
        if (L.appVisible) return;
        install(ctx, apk, code);
    }

    static void install(Context ctx, File apk, long code) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int sid = pi.createSession(params);
        try (PackageInstaller.Session session = pi.openSession(sid)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("nova", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            Intent done = new Intent(ctx, UR.class).setAction(ACTION_RESULT).putExtra("code", code);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getBroadcast(ctx, sid, done, flags).getIntentSender());
        }
    }

    // Quiet notices only: no sound, no vibration, never at a set time
    static void notice(Context c, int id, String title, String text, PendingIntent tap) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel("nova_update", "App updates", NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, "nova_update") : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(title).setContentText(text).setAutoCancel(true);
            if (tap != null) b.setContentIntent(tap);
            nm.notify(id, b.build());
        } catch (Exception ignored) {
        }
    }

    // Install result for automatic updates
    public static class UR extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            long code = i.getLongExtra("code", 0);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // Android wants one tap (older Android, or Nova wasn't the app that installed itself last time)
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) return;
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent tap = PendingIntent.getActivity(c, 46, confirm, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                notice(c, 46, "Nova build " + code + " is ready", "Tap once to install. After that, updates install by themselves.", tap);
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                prefs(c).edit().putLong("installed", code).putLong("installedAt", System.currentTimeMillis()).apply();
                notice(c, 46, "Nova updated to build " + code, "Installed by itself in the background.", null);
            }
        }
    }
}
