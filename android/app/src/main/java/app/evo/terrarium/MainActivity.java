package app.evo.terrarium;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Evo as an Android app: the web game, bundled into the APK and shown in a
 * WebView, plus a small bridge (EvoNative) that gives it what a browser
 * could not — a save file that no storage quota limits and no browser
 * clears. The page side of the bridge is src/native.ts.
 */
public class MainActivity extends Activity {
    private static final String TAG = "Evo";
    private static final String ORIGIN_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ORIGIN_HOST + "/assets/www/index.html";
    private static final String SAVE_FILE = "evo-save.json";

    private static final int REQ_SAVE_FILE = 1;
    private static final int REQ_OPEN_FILE = 2;

    private WebView webView;
    private boolean resumed;
    private Updater updater;

    // One file picker at a time; the page disables its buttons while waiting.
    private String pendingId;
    private String pendingText;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0A0F0D);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // The game is served from the APK's assets through the asset loader
        // below, over a fake https origin. Direct file:// access stays off:
        // ES modules refuse to load from file://, and it is not needed.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportZoom(false);

        final WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assets.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (ORIGIN_HOST.equals(url.getHost())) return false;
                // Anything else (a link in the README, say) opens in the
                // phone's browser rather than replacing the game.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (ActivityNotFoundException ignored) {
                }
                return true;
            }
        });

        // A WebChromeClient is what makes alert()/confirm() show at all in a
        // WebView; the console hook puts page errors into logcat.
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });

        updater = new Updater(this, (state, detail) -> {
            final String js = "window.__evoNative && window.__evoNative.onUpdate && window.__evoNative.onUpdate("
                    + JSONObject.quote(state) + "," + JSONObject.quote(detail) + ")";
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript(js, null);
            });
        });

        webView.addJavascriptInterface(new Bridge(), "EvoNative");

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }
    }

    // --- lifecycle --------------------------------------------------------
    //
    // Going to the background is the last moment the app is sure to get:
    // after it, Android may kill the process without any page event firing.
    // So save there, and only then pause the page's timers, which stops the
    // simulation burning battery while nobody is watching it.

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (webView == null) return;
        webView.evaluateJavascript(
                "window.__evoNative && window.__evoNative.onPause && window.__evoNative.onPause()",
                ignored -> {
                    // The save runs first; this callback comes after it. If the
                    // app was reopened in between, leave it running.
                    if (resumed || webView == null) return;
                    webView.onPause();
                    webView.pauseTimers();
                });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (webView == null) return;
        webView.resumeTimers();
        webView.onResume();
        webView.evaluateJavascript(
                "window.__evoNative && window.__evoNative.onResume && window.__evoNative.onResume()", null);
        // Checks GitHub at most every few hours, or carries on an update the
        // player just allowed in Settings.
        if (updater != null) updater.onResume();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    /** Back sends the app to the background instead of closing it, so an
     * accidental press does not end the session (the run itself is saved
     * either way). */
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // --- file pickers -----------------------------------------------------

    private void startSaveFile(String id, String filename, String text) {
        if (pendingId != null) {
            deliver(id, "failed", "A file picker is already open.");
            return;
        }
        pendingId = id;
        pendingText = text;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, filename);
        launch(intent, REQ_SAVE_FILE);
    }

    private void startOpenFile(String id) {
        if (pendingId != null) {
            deliver(id, "failed", "A file picker is already open.");
            return;
        }
        pendingId = id;
        pendingText = null;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Not just application/json: a run that went through Drive or a
        // messaging app often comes back as text/plain or octet-stream.
        intent.setType("*/*");
        launch(intent, REQ_OPEN_FILE);
    }

    @SuppressWarnings("deprecation")
    private void launch(Intent intent, int requestCode) {
        try {
            startActivityForResult(intent, requestCode);
        } catch (ActivityNotFoundException e) {
            String id = pendingId;
            pendingId = null;
            pendingText = null;
            deliver(id, "failed", "This phone has no file picker.");
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SAVE_FILE && requestCode != REQ_OPEN_FILE) return;

        final String id = pendingId;
        final String text = pendingText;
        pendingId = null;
        pendingText = null;
        if (id == null) return;

        final Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        if (uri == null) {
            deliver(id, "declined", "");
            return;
        }
        // Off the UI thread: a run can be several megabytes, and the target
        // may be a cloud provider.
        new Thread(() -> {
            try {
                if (requestCode == REQ_SAVE_FILE) {
                    try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) throw new IOException("The chosen location could not be opened.");
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                    deliver(id, "saved", "");
                } else {
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException("The chosen file could not be opened.");
                        deliver(id, "opened", readAll(in));
                    }
                }
            } catch (Exception e) {
                deliver(id, "failed", String.valueOf(e.getMessage()));
            }
        }).start();
    }

    /** Answers a picker request on the page (see fileResult in native.ts). */
    private void deliver(String id, String status, String payload) {
        final String js = "window.__evoNative && window.__evoNative.fileResult("
                + JSONObject.quote(id) + "," + JSONObject.quote(status) + ","
                + JSONObject.quote(payload) + ")";
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[64 * 1024];
        int n;
        while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    // --- the bridge -------------------------------------------------------

    /** Called from the page on a WebView background thread. Each method
     * blocks until done and returns its result, which is what lets the
     * page's saveGame()/loadGame() stay synchronous. */
    private class Bridge {
        private final Object lock = new Object();

        private File saveTarget() {
            return new File(getFilesDir(), SAVE_FILE);
        }

        @JavascriptInterface
        public String readSave() {
            synchronized (lock) {
                File f = saveTarget();
                if (!f.exists()) return null;
                try (InputStream in = new FileInputStream(f)) {
                    return readAll(in);
                } catch (IOException e) {
                    Log.w(TAG, "readSave", e);
                    return null;
                }
            }
        }

        /** Writes to a temporary file, flushes it to disk, then renames it
         * over the real one. Rename is atomic, so being killed mid-write
         * leaves the previous save intact rather than half a new one. */
        @JavascriptInterface
        public String writeSave(String json) {
            synchronized (lock) {
                File target = saveTarget();
                File tmp = new File(getFilesDir(), SAVE_FILE + ".tmp");
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                try {
                    if (getFilesDir().getUsableSpace() < bytes.length + 1024 * 1024) {
                        return "nospace:not enough free space";
                    }
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        out.write(bytes);
                        out.getFD().sync();
                    }
                    if (!tmp.renameTo(target)) {
                        tmp.delete();
                        return "error:could not replace the old save";
                    }
                    return "";
                } catch (IOException e) {
                    tmp.delete();
                    String msg = String.valueOf(e.getMessage());
                    if (msg.contains("ENOSPC") || msg.toLowerCase().contains("no space")) {
                        return "nospace:" + msg;
                    }
                    return "error:" + msg;
                }
            }
        }

        @JavascriptInterface
        public void clearSave() {
            synchronized (lock) {
                saveTarget().delete();
            }
        }

        @JavascriptInterface
        public void saveFile(String id, String filename, String text) {
            runOnUiThread(() -> startSaveFile(id, filename, text));
        }

        @JavascriptInterface
        public void openFile(String id) {
            runOnUiThread(() -> startOpenFile(id));
        }

        @JavascriptInterface
        public String appVersion() {
            return updater.currentName();
        }

        @JavascriptInterface
        public void checkForUpdate(boolean manual) {
            updater.check(manual);
        }

        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(() -> updater.install());
        }
    }
}
