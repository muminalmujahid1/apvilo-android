package com.muminalmujahid.apvilo;

import android.content.Context;
import android.content.Intent;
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

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Pattern;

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

    /** install({ url, id }) downloads the APK (https only) and opens the system installer */
    @PluginMethod
    public void install(final PluginCall call) {
        final String url = call.getString("url");
        final String id = call.getString("id", "app");
        if (url == null || !url.startsWith("https://")) { call.reject("Invalid URL"); return; }

        final Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(settings);
            call.reject("Allow installs from this app first", "NEEDS_PERMISSION");
            return;
        }

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                if (code != 200) { call.reject("Download failed (" + code + ")"); return; }

                long total = conn.getContentLengthLong();
                File dir = new File(ctx.getCacheDir(), "apk");
                dir.mkdirs();
                File out = new File(dir, "apvilo-" + id.replaceAll("[^A-Za-z0-9]", "") + ".apk");

                int last = -1;
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[32768];
                    long done = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        os.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int p = (int) (done * 100 / total);
                            if (p != last) {
                                last = p;
                                JSObject ev = new JSObject();
                                ev.put("id", id);
                                ev.put("percent", p);
                                notifyListeners("downloadProgress", ev);
                            }
                        }
                    }
                }
                if (out.length() == 0) { call.reject("Empty file"); return; }

                Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", out);
                Intent install = new Intent(Intent.ACTION_VIEW);
                install.setDataAndType(uri, "application/vnd.android.package-archive");
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(install);
                call.resolve();
            } catch (Exception e) {
                call.reject("Download failed: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }
}
