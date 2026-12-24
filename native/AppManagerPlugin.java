package com.muminalmujahid.apvilo;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.app.DownloadManager;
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

import java.io.File;
import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Pattern;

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
}
