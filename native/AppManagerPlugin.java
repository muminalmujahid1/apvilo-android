package com.muminalmujahid.apvilo;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.database.Cursor;
import android.os.Environment;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

@CapacitorPlugin(name = "AppManager")
public class AppManagerPlugin extends Plugin {

    private static final Pattern PKG = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    private boolean validPackage(String pkg) {
        return pkg != null && PKG.matcher(pkg).matches();
    }

    /** getInstalled({ packages: [...] }) -> { results: { pkg: { installed, versionName } } } */
    @PluginMethod
    public void getInstalled(PluginCall call) {
        JSArray list = call.getArray("packages");
        JSObject results = new JSObject();
        PackageManager pm = getContext().getPackageManager();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                String pkg = list.optString(i, "");
                if (!validPackage(pkg)) continue;
                JSObject r = new JSObject();
                try {
                    PackageInfo info = pm.getPackageInfo(pkg, 0);
                    r.put("installed", true);
                    r.put("versionName", info.versionName == null ? "" : info.versionName);
                } catch (PackageManager.NameNotFoundException e) {
                    r.put("installed", false);
                }
                results.put(pkg, r);
            }
        }
        JSObject ret = new JSObject();
        ret.put("results", results);
        call.resolve(ret);
    }

    /** open({ packageName }) */
    @PluginMethod
    public void open(PluginCall call) {
        String pkg = call.getString("packageName");
        if (!validPackage(pkg)) { call.reject("Invalid package"); return; }
        Intent launch = getContext().getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) { call.reject("App not installed"); return; }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(launch);
        call.resolve();
    }

    /** uninstall({ packageName }) opens the system uninstall dialog */
    @PluginMethod
    public void uninstall(PluginCall call) {
        String pkg = call.getString("packageName");
        if (!validPackage(pkg)) { call.reject("Invalid package"); return; }
        Intent del = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
        del.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(del);
        call.resolve();
    }

    /*
     * Downloads are handled by Android's DownloadManager, so they keep going when
     * the screen is off or APVILO is closed. Each one is remembered by app id.
     */
    private DownloadManager downloads() {
        return (DownloadManager) getContext().getSystemService(Context.DOWNLOAD_SERVICE);
    }

    private SharedPreferences records() {
        return getContext().getSharedPreferences("apvilo_downloads", Context.MODE_PRIVATE);
    }

    private JSONObject record(String id) {
        try {
            String raw = records().getString(id, null);
            return raw == null ? null : new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private File apkFile(JSONObject rec) {
        return new File(getContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), rec.optString("file"));
    }

    /** Stops the download (if running), deletes the file and forgets it */
    private void forget(String id) {
        JSONObject rec = record(id);
        if (rec != null) {
            downloads().remove(rec.optLong("dm"));
            apkFile(rec).delete();
        }
        records().edit().remove(id).apply();
    }

    /** { status, percent } or null when Android no longer knows the download */
    private int[] query(long dmId) {
        try (Cursor c = downloads().query(new DownloadManager.Query().setFilterById(dmId))) {
            if (c == null || !c.moveToFirst()) return null;
            int status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            long done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
            long total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
            int percent = total > 0 ? (int) (done * 100 / total) : 0;
            return new int[] { status, percent };
        }
    }

    private String cleanId(PluginCall call) {
        return call.getString("id", "").replaceAll("[^A-Za-z0-9]", "");
    }

    private void openInstaller(PluginCall call, String id, JSONObject rec) {
        Context ctx = getContext();
        File file = apkFile(rec);
        if (!file.exists() || ctx.getPackageManager().getPackageArchiveInfo(file.getPath(), 0) == null) {
            forget(id);
            call.reject("The downloaded file is damaged", "BAD_FILE");
            return;
        }
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", file);
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(uri, "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(install);
        JSObject ret = new JSObject();
        ret.put("state", "installer");
        call.resolve(ret);
    }

    /**
     * install({ url, id, version, title })
     * Starts the background download, or opens the installer if it is already downloaded.
     */
    @PluginMethod
    public void install(PluginCall call) {
        String url = call.getString("url");
        String id = cleanId(call);
        String version = call.getString("version", "");
        String title = call.getString("title", "APVILO");
        if (url == null || !url.startsWith("https://") || id.isEmpty()) { call.reject("Invalid URL"); return; }

        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(settings);
            call.reject("Allow installs from this app first", "NEEDS_PERMISSION");
            return;
        }

        try {
            JSONObject rec = record(id);
            if (rec != null) {
                int[] state = query(rec.optLong("dm"));
                boolean same = url.equals(rec.optString("url")) && version.equals(rec.optString("version"));
                if (same && state != null && state[0] != DownloadManager.STATUS_FAILED) {
                    if (state[0] == DownloadManager.STATUS_SUCCESSFUL) { openInstaller(call, id, rec); return; }
                    JSObject ret = new JSObject();
                    ret.put("state", "downloading");
                    call.resolve(ret);
                    return;
                }
                forget(id);
            }

            String name = "apvilo-" + id + "-" + System.currentTimeMillis() + ".apk";
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setTitle(title);
            request.setDescription("APVILO");
            request.setMimeType("application/vnd.android.package-archive");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, name);
            long dmId = downloads().enqueue(request);

            JSONObject saved = new JSONObject();
            saved.put("dm", dmId);
            saved.put("url", url);
            saved.put("version", version);
            saved.put("file", name);
            records().edit().putString(id, saved.toString()).apply();

            JSObject ret = new JSObject();
            ret.put("state", "started");
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Download failed: " + e.getMessage());
        }
    }

    /** getDownloads() -> { items: { id: { state, percent, version } }, failed: [id] } */
    @PluginMethod
    public void getDownloads(PluginCall call) {
        JSObject items = new JSObject();
        JSArray failed = new JSArray();
        for (Map.Entry<String, ?> entry : new ArrayList<>(records().getAll().entrySet())) {
            String id = entry.getKey();
            JSONObject rec = record(id);
            int[] state = rec == null ? null : query(rec.optLong("dm"));
            if (state == null) { forget(id); continue; } // cancelled from the notification
            if (state[0] == DownloadManager.STATUS_FAILED) { forget(id); failed.put(id); continue; }
            JSObject item = new JSObject();
            item.put("state", state[0] == DownloadManager.STATUS_SUCCESSFUL ? "ready"
                    : state[0] == DownloadManager.STATUS_PAUSED ? "waiting" : "downloading");
            item.put("percent", state[1]);
            item.put("version", rec.optString("version"));
            items.put(id, item);
        }
        JSObject ret = new JSObject();
        ret.put("items", items);
        ret.put("failed", failed);
        call.resolve(ret);
    }

    /** cancelDownload({ id }) */
    @PluginMethod
    public void cancelDownload(PluginCall call) {
        forget(cleanId(call));
        call.resolve();
    }

    /* ---------- Settings ---------- */

    private static boolean notificationsOn(Context ctx) {
        if (Build.VERSION.SDK_INT < 24) return true;
        return ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).areNotificationsEnabled();
    }

    @Override
    public void load() {
        UpdateJob.schedule(getContext());
    }

    /** getSettings() -> { canInstall, notifications, version } */
    @PluginMethod
    public void getSettings(PluginCall call) {
        Context ctx = getContext();
        JSObject ret = new JSObject();
        ret.put("canInstall", Build.VERSION.SDK_INT < 26 || ctx.getPackageManager().canRequestPackageInstalls());
        ret.put("notifications", notificationsOn(ctx));
        ret.put("version", UpdateJob.installedVersion(ctx, ctx.getPackageName()));
        call.resolve(ret);
    }

    @PluginMethod
    public void openInstallSettings(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 26) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getContext().getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(settings);
        }
        call.resolve();
    }

    /** Shows Android's permission question, or the settings screen if it cannot be asked again */
    @PluginMethod
    public void enableNotifications(PluginCall call) {
        Context ctx = getContext();
        if (!notificationsOn(ctx)) {
            String permission = "android.permission.POST_NOTIFICATIONS";
            SharedPreferences prefs = UpdateJob.prefs(ctx);
            if (Build.VERSION.SDK_INT >= 33
                    && (!prefs.getBoolean("asked", false) || getActivity().shouldShowRequestPermissionRationale(permission))) {
                prefs.edit().putBoolean("asked", true).apply();
                getActivity().requestPermissions(new String[] { permission }, 4711);
            } else if (Build.VERSION.SDK_INT >= 26) {
                Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                settings.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
                settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(settings);
            }
        }
        call.resolve();
    }

    @PluginMethod
    public void setLanguage(PluginCall call) {
        UpdateJob.prefs(getContext()).edit().putString("lang", call.getString("lang", "en")).apply();
        call.resolve();
    }

    /* ---------- Update notifications, checked a few times a day ---------- */
    public static class UpdateJob extends JobService {

        private static final int JOB_ID = 4712;
        private static final String RELEASE =
                "https://api.github.com/repos/muminalmujahid1/apvilo-android/releases/latest";
        private static final String STORE = "https://muminappstore.muminalmujahid21.workers.dev/api/apps";

        static SharedPreferences prefs(Context ctx) {
            return ctx.getSharedPreferences("apvilo_updates", Context.MODE_PRIVATE);
        }

        static void schedule(Context ctx) {
            JobScheduler scheduler = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            for (JobInfo job : scheduler.getAllPendingJobs()) if (job.getId() == JOB_ID) return;
            scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(ctx, UpdateJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(6 * 60 * 60 * 1000L)
                    .setPersisted(true)
                    .build());
        }

        static String installedVersion(Context ctx, String pkg) {
            try {
                String v = ctx.getPackageManager().getPackageInfo(pkg, 0).versionName;
                return v == null ? "" : v;
            } catch (PackageManager.NameNotFoundException e) {
                return null;
            }
        }

        static boolean isNewer(String a, String b) {
            String[] x = a.split("[.+-]"), y = b.split("[.+-]");
            for (int i = 0; i < Math.max(x.length, y.length); i++) {
                long p = number(x, i), q = number(y, i);
                if (p != q) return p > q;
            }
            return false;
        }

        private static long number(String[] parts, int i) {
            if (i >= parts.length) return 0;
            String digits = parts[i].replaceFirst("[^0-9].*", "");
            return digits.isEmpty() || digits.length() > 18 ? 0 : Long.parseLong(digits);
        }

        private static String read(String address) throws Exception {
            HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(20000);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                StringBuilder body = new StringBuilder();
                for (String line; (line = in.readLine()) != null; ) body.append(line);
                return body.toString();
            } finally {
                c.disconnect();
            }
        }

        @Override
        public boolean onStartJob(final JobParameters params) {
            new Thread(() -> {
                Context ctx = getApplicationContext();
                if (notificationsOn(ctx)) {
                    try {
                        String tag = new JSONObject(read(RELEASE)).optString("tag_name");
                        if (tag.matches("apk-[0-9]+")) check(ctx, ctx.getPackageName(), "APVILO", "1.0." + tag.substring(4));
                    } catch (Exception ignored) { }
                    try {
                        JSONArray apps = new JSONObject(read(STORE)).getJSONArray("apps");
                        for (int i = 0; i < apps.length(); i++) {
                            JSONObject app = apps.getJSONObject(i);
                            String pkg = app.isNull("package_name") ? "" : app.optString("package_name");
                            if (pkg.isEmpty() && app.optInt("id") == 7) pkg = "com.davetchat.app";
                            if (!pkg.isEmpty() && !app.isNull("download_url")) {
                                check(ctx, pkg, app.optString("name"), app.optString("version"));
                            }
                        }
                    } catch (Exception ignored) { }
                }
                jobFinished(params, false);
            }).start();
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            return true;
        }

        /** One notification for each new version of an installed app */
        private void check(Context ctx, String pkg, String name, String latest) {
            String installed = installedVersion(ctx, pkg);
            if (installed == null || !isNewer(latest, installed)) return;
            if (latest.equals(prefs(ctx).getString(pkg, ""))) return;

            NotificationManager manager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(new NotificationChannel("updates", "Updates",
                        NotificationManager.IMPORTANCE_DEFAULT));
                builder = new Notification.Builder(ctx, "updates");
            } else {
                builder = new Notification.Builder(ctx);
            }
            boolean bangla = "bn".equals(prefs(ctx).getString("lang", "en"));
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(name)
                    .setContentText(bangla ? "নতুন আপডেট এসেছে (v" + latest + ")" : "Update available (v" + latest + ")")
                    .setContentIntent(PendingIntent.getActivity(ctx, 0, open, flags))
                    .setAutoCancel(true);
            manager.notify(pkg.hashCode(), builder.build());
            prefs(ctx).edit().putString(pkg, latest).apply();
        }
    }
}
