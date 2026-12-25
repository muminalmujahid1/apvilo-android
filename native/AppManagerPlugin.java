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
import android.content.BroadcastReceiver;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.widget.Toast;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
        PackageInfo info = file.exists()
                ? ctx.getPackageManager().getPackageArchiveInfo(file.getPath(), 0) : null;
        if (info == null) {
            forget(id);
            call.reject("The downloaded file is damaged", "BAD_FILE");
            return;
        }
        // The APK must be the app that the store listing names
        String expected = call.getString("packageName", "");
        if (!expected.isEmpty() && !expected.equals(info.packageName)) {
            forget(id);
            call.reject("The downloaded file is a different app", "BAD_FILE");
            return;
        }
        try {
            // Through a session APVILO becomes the app's installer, so later updates can be automatic.
            // APVILO itself always asks first, because updating it closes the screen.
            commit(ctx, file, info.packageName, call.getString("title", "APVILO"),
                    false, !info.packageName.equals(ctx.getPackageName()));
        } catch (Exception e) {
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", file);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(install);
        }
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
            if (UpdateJob.prefs(ctx).getBoolean("downloadWifi", false)) request.setAllowedOverMetered(false);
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

    static volatile boolean visible = false;

    @Override
    public void load() {
        try { UpdateJob.schedule(getContext()); } catch (Exception ignored) { }
    }

    @Override
    protected void handleOnResume() {
        visible = true;
    }

    @Override
    protected void handleOnPause() {
        visible = false;
    }

    /** getSettings() -> { canInstall, notifications, version } */
    @PluginMethod
    public void getSettings(PluginCall call) {
        Context ctx = getContext();
        JSObject ret = new JSObject();
        ret.put("canInstall", Build.VERSION.SDK_INT < 26 || ctx.getPackageManager().canRequestPackageInstalls());
        ret.put("notifications", notificationsOn(ctx));
        ret.put("version", UpdateJob.installedVersion(ctx, ctx.getPackageName()));
        SharedPreferences prefs = UpdateJob.prefs(ctx);
        ret.put("autoUpdate", prefs.getBoolean("autoUpdate", true));
        ret.put("autoWifi", prefs.getBoolean("autoWifi", true));
        ret.put("downloadWifi", prefs.getBoolean("downloadWifi", false));
        ret.put("notify", prefs.getBoolean("notify", true));
        ret.put("autoSupported", Build.VERSION.SDK_INT >= 31);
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

    /** setOption({ name, value }) for the on/off switches in Settings */
    @PluginMethod
    public void setOption(PluginCall call) {
        String name = call.getString("name", "");
        if (name.matches("autoUpdate|autoWifi|downloadWifi|notify")) {
            UpdateJob.prefs(getContext()).edit().putBoolean(name, "1".equals(call.getString("value"))).apply();
        }
        call.resolve();
    }

    @PluginMethod
    public void clearDownloads(PluginCall call) {
        for (String id : new ArrayList<>(records().getAll().keySet())) forget(id);
        call.resolve();
    }

    @PluginMethod
    public void setLanguage(PluginCall call) {
        UpdateJob.prefs(getContext()).edit().putString("lang", call.getString("lang", "en")).apply();
        call.resolve();
    }

    /* ---------- Installing ---------- */

    static void commit(Context ctx, File apk, String pkg, String label, boolean auto, boolean quiet) throws IOException {
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(pkg);
        // Android 12+: no question for apps that APVILO installed itself
        if (quiet && Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("app.apk", 0, apk.length())) {
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
                session.fsync(out);
            }
            Intent result = new Intent(ctx, InstallReceiver.class);
            result.putExtra("label", label);
            result.putExtra("auto", auto);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 : 0); // mutable
            session.commit(PendingIntent.getBroadcast(ctx, sessionId, result, flags).getIntentSender());
        } catch (IOException | RuntimeException e) {
            installer.abandonSession(sessionId);
            throw e;
        }
    }

    public static class InstallReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String label = intent.getStringExtra("label");
            boolean auto = intent.getBooleanExtra("auto", false);
            boolean bangla = "bn".equals(UpdateJob.prefs(ctx).getString("lang", "en"));

            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) return;
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (!auto && visible) ctx.startActivity(confirm);
                else UpdateJob.post(ctx, label, bangla ? "ইনস্টল করতে এখানে চাপুন" : "Tap to finish installing", confirm);
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                if (auto) UpdateJob.post(ctx, label, bangla ? "আপডেট হয়ে গেছে" : "Updated", null);
            } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                String reason = status == PackageInstaller.STATUS_FAILURE_CONFLICT
                        ? (bangla ? "পুরোনো অ্যাপটি মুছে আবার ইনস্টল করুন" : "Uninstall the old app, then install again")
                        : (bangla ? "ইনস্টল হয়নি" : "Could not install");
                if (!auto && visible) Toast.makeText(ctx, reason, Toast.LENGTH_LONG).show();
                else UpdateJob.post(ctx, label, reason, null);
            }
        }
    }

    /* ---------- Automatic updates and notifications, checked a few times a day ---------- */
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
                SharedPreferences settings = prefs(ctx);
                if (settings.getBoolean("autoUpdate", true) || settings.getBoolean("notify", true)) {
                    try {
                        String tag = new JSONObject(read(RELEASE)).optString("tag_name");
                        if (tag.matches("apk-[0-9]+")) check(ctx, ctx.getPackageName(), "APVILO", "1.0." + tag.substring(4),
                                "https://github.com/muminalmujahid1/apvilo-android/releases/download/" + tag + "/apvilo.apk");
                    } catch (Exception ignored) { }
                    try {
                        JSONArray apps = new JSONObject(read(STORE)).getJSONArray("apps");
                        for (int i = 0; i < apps.length(); i++) {
                            JSONObject app = apps.getJSONObject(i);
                            String pkg = app.isNull("package_name") ? "" : app.optString("package_name");
                            if (pkg.isEmpty() && app.optInt("id") == 7) pkg = "com.davetchat.app";
                            if (!pkg.isEmpty() && !app.isNull("download_url")) {
                                check(ctx, pkg, app.optString("name"), app.optString("version"), app.optString("download_url"));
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

        /** Updates an installed app automatically, or tells the user about the new version */
        private void check(Context ctx, String pkg, String name, String latest, String url) {
            String installed = installedVersion(ctx, pkg);
            if (installed == null || !isNewer(latest, installed)) return;
            SharedPreferences settings = prefs(ctx);
            boolean self = pkg.equals(ctx.getPackageName());

            boolean auto = Build.VERSION.SDK_INT >= 31
                    && settings.getBoolean("autoUpdate", true)
                    && ctx.getPackageManager().canRequestPackageInstalls()
                    && url.startsWith("https://")
                    && !(self && visible)
                    && !(settings.getBoolean("autoWifi", true)
                        && ((ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE)).isActiveNetworkMetered());
            if (auto) {
                if (latest.equals(settings.getString("tried:" + pkg, ""))) return;
                File file = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "auto-" + pkg + ".apk");
                try {
                    download(url, file);
                    PackageInfo info = ctx.getPackageManager().getPackageArchiveInfo(file.getPath(), 0);
                    // only the same app, and only if the file really is newer
                    if (info != null && pkg.equals(info.packageName) && info.versionName != null
                            && isNewer(info.versionName, installed)) {
                        settings.edit().putString("tried:" + pkg, latest).apply();
                        commit(ctx, file, pkg, name, true, true);
                        return;
                    }
                } catch (Exception ignored) {
                    return; // try again at the next check
                } finally {
                    file.delete();
                }
            }

            if (!settings.getBoolean("notify", true) || latest.equals(settings.getString(pkg, ""))) return;
            boolean bangla = "bn".equals(settings.getString("lang", "en"));
            post(ctx, name, bangla ? "নতুন আপডেট এসেছে (v" + latest + ")" : "Update available (v" + latest + ")", null);
            settings.edit().putString(pkg, latest).apply();
        }

        private static void download(String address, File file) throws Exception {
            HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
            } finally {
                c.disconnect();
            }
        }

        /** Shows a notification; tapping it opens "target", or APVILO when target is null */
        static void post(Context ctx, String title, String text, Intent target) {
            if (!notificationsOn(ctx)) return;
            NotificationManager manager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(new NotificationChannel("updates", "Updates",
                        NotificationManager.IMPORTANCE_DEFAULT));
                builder = new Notification.Builder(ctx, "updates");
            } else {
                builder = new Notification.Builder(ctx);
            }
            Intent open = target != null ? target
                    : ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            int id = String.valueOf(title).hashCode();
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(PendingIntent.getActivity(ctx, id, open, flags))
                    .setAutoCancel(true);
            manager.notify(id, builder.build());
        }
    }
}
