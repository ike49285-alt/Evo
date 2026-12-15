package app.evo.terrarium;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Checks GitHub for a newer build of the app and installs it.
 *
 * Every build CI publishes is a release tagged "android-N", where N is also
 * the build's versionCode (see .github/workflows/android.yml), so "is there
 * something newer" is one request and one integer comparison.
 *
 * Installing always goes through Android's own installer, which asks the
 * player to confirm, and which refuses an APK not signed with the same key as
 * the installed app. That check is the real protection here; the package and
 * version checks below only catch a wrong or truncated download early, with a
 * clearer message.
 */
final class Updater {
    interface Listener {
        /** See UpdateState in src/native.ts for the states. */
        void onUpdate(String state, String detail);
    }

    private static final String TAG = "EvoUpdate";
    private static final String LATEST =
            "https://api.github.com/repos/ike49285-alt/Evo/releases/latest";
    private static final String TAG_PREFIX = "android-";
    private static final String APK_ASSET = "evo.apk";
    /** Automatic checks at most this often; a manual check always runs.
     * GitHub allows 60 unauthenticated requests an hour per address. */
    private static final long AUTO_INTERVAL_MS = 6L * 60 * 60 * 1000;

    private final Activity activity;
    private final Listener listener;
    private final SharedPreferences prefs;

    private volatile boolean busy;
    private volatile String apkUrl;
    private volatile long latestCode;
    private volatile String latestName;
    /** Set when the player was sent to allow installs; resumed in onResume. */
    private boolean waitingForPermission;

    Updater(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.prefs = activity.getSharedPreferences("updates", Context.MODE_PRIVATE);
        // What the last check found, so an update seen before a restart is
        // still offered while the next check waits out its interval.
        this.latestCode = prefs.getLong("latestCode", 0);
        this.latestName = prefs.getString("latestName", null);
        this.apkUrl = prefs.getString("latestUrl", null);
        clearOldDownloads();
    }

    long currentCode() {
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    String currentName() {
        try {
            String name = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0).versionName;
            return name != null ? name : "?";
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    // --- checking ---------------------------------------------------------

    /** Automatic checks stay silent unless there is an update; a manual one
     * also reports "none" and errors. */
    void check(final boolean manual) {
        if (busy) return;
        if (!manual) {
            long last = prefs.getLong("lastCheck", 0);
            if (System.currentTimeMillis() - last < AUTO_INTERVAL_MS) {
                // Too soon to ask GitHub again, but an update found earlier
                // is still worth showing.
                if (apkUrl != null && latestCode > currentCode()) {
                    listener.onUpdate("available", latestName);
                }
                return;
            }
        }
        busy = true;
        new Thread(() -> {
            try {
                JSONObject release = new JSONObject(get(LATEST));
                prefs.edit().putLong("lastCheck", System.currentTimeMillis()).apply();
                String tag = release.optString("tag_name", "");
                if (!tag.startsWith(TAG_PREFIX)) throw new IOException("unexpected release " + tag);
                long code = Long.parseLong(tag.substring(TAG_PREFIX.length()));
                String url = null;
                JSONArray assets = release.optJSONArray("assets");
                for (int i = 0; assets != null && i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (APK_ASSET.equals(a.optString("name"))) url = a.optString("browser_download_url");
                }
                if (url == null) throw new IOException("the newest release has no " + APK_ASSET);

                if (code > currentCode()) {
                    latestCode = code;
                    latestName = "1.0." + code;
                    apkUrl = url;
                    prefs.edit().putLong("latestCode", code).putString("latestName", latestName)
                            .putString("latestUrl", url).apply();
                    listener.onUpdate("available", latestName);
                } else if (manual) {
                    listener.onUpdate("none", "");
                }
            } catch (Exception e) {
                Log.w(TAG, "check", e);
                if (manual) listener.onUpdate("error", describe(e));
            } finally {
                busy = false;
            }
        }).start();
    }

    // --- installing -------------------------------------------------------

    void install() {
        if (busy) return;
        if (apkUrl == null) {
            check(true);
            return;
        }
        // Android 8+: installing needs the player's one-time permission for
        // this app. Send them to the switch, and carry on when they return.
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            waitingForPermission = true;
            listener.onUpdate("permission", "");
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception e) {
                waitingForPermission = false;
                listener.onUpdate("error", "could not open the setting to allow installs");
            }
            return;
        }
        download();
    }

    /** Called from the activity's onResume. */
    void onResume() {
        if (!waitingForPermission) {
            check(false);
            return;
        }
        waitingForPermission = false;
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            listener.onUpdate("error", "installs from Evo are still not allowed");
        } else {
            download();
        }
    }

    private void download() {
        busy = true;
        final String url = apkUrl;
        final long code = latestCode;
        new Thread(() -> {
            File dir = new File(activity.getCacheDir(), "updates");
            File apk = new File(dir, "evo-" + code + ".apk");
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no room for the download");
                listener.onUpdate("downloading", "");
                HttpURLConnection c = open(url);
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int lastPct = -1, n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct;
                                listener.onUpdate("downloading", String.valueOf(pct));
                            }
                        }
                    }
                } finally {
                    c.disconnect();
                }

                PackageInfo info = activity.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
                if (info == null) throw new IOException("the download is not a complete app");
                if (!activity.getPackageName().equals(info.packageName)) {
                    throw new IOException("the download is a different app");
                }
                long got = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
                if (got <= currentCode()) throw new IOException("the download is not newer than this build");

                Uri uri = FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".updates", apk);
                Intent intent = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.runOnUiThread(() -> {
                    try {
                        activity.startActivity(intent);
                        listener.onUpdate("installing", "");
                    } catch (Exception e) {
                        listener.onUpdate("error", "could not open the installer");
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "download", e);
                apk.delete();
                listener.onUpdate("error", describe(e));
            } finally {
                busy = false;
            }
        }).start();
    }

    /** Downloads from earlier updates are useless once installed. */
    private void clearOldDownloads() {
        File[] old = new File(activity.getCacheDir(), "updates").listFiles();
        if (old != null) for (File f : old) f.delete();
    }

    // --- http -------------------------------------------------------------

    private static HttpURLConnection open(String url) throws IOException {
        // Follows redirects itself: the APK link redirects to GitHub's file
        // host, and HttpURLConnection only follows those within one host
        // reliably on some Android versions.
        for (int hops = 0; hops < 5; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "Evo-Android");
            c.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream");
            int status = c.getResponseCode();
            if (status >= 300 && status < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                if (next == null || !next.startsWith("https://")) throw new IOException("bad redirect");
                url = next;
                continue;
            }
            if (status != 200) {
                c.disconnect();
                if (status == 403 || status == 429) throw new IOException("GitHub is rate-limiting; try again later");
                throw new IOException("GitHub answered " + status);
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            int n;
            while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    private static String describe(Exception e) {
        if (e instanceof java.net.UnknownHostException) return "no internet connection";
        if (e instanceof java.net.SocketTimeoutException) return "GitHub did not answer in time";
        String m = e.getMessage();
        return m != null ? m : e.getClass().getSimpleName();
    }
}
