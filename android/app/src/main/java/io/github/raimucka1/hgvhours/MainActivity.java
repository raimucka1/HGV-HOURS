package io.github.raimucka1.hgvhours;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/*
 * The app screen: the same HGV Hours page as the website, built into the app
 * (so it also starts with no signal), plus a small bridge the page uses for the
 * phone's GPS service and for saving and opening files.
 */
public class MainActivity extends Activity {
    /* Fixed address the page lives at inside the app. Your log is stored under
       it, so it must never change. */
    static final String HOST = "appassets.androidplatform.net";
    private static final int REQ_PERMS = 1;
    private static final int REQ_SAVE = 2;
    private static final int REQ_OPEN = 3;

    private WebView web;
    private String pendingSave;
    private final Runnable changed = this::pageChanged;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF14171A);
        web = new WebView(this);
        web.setBackgroundColor(0xFF14171A);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            // keep the page clear of the status bar, the navigation bar and the keyboard
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null; // fonts etc. come from the internet as normal
                String path = u.getPath();
                if (path == null || path.length() <= 1) path = "/index.html";
                try {
                    InputStream in = getAssets().open(path.substring(1));
                    return new WebResourceResponse(mime(path), "UTF-8", in);
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                            new HashMap<>(), new ByteArrayInputStream(new byte[0]));
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u)); // other links open in the browser
                } catch (Exception e) {
                    // nothing to open it with
                }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "HGVNative");
        DriveService.listener = changed;
        web.loadUrl("https://" + HOST + "/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        pageChanged(); // collect anything the GPS noted while the app was closed
    }

    @Override
    protected void onDestroy() {
        if (DriveService.listener == changed) DriveService.listener = null;
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /* Tell the page to collect GPS switches and look at permissions again. */
    private void pageChanged() {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript("window.__hgvNativeChanged && window.__hgvNativeChanged()", null);
            }
        });
    }

    private static String mime(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermissions() {
        List<String> want = new ArrayList<>();
        want.add(Manifest.permission.ACCESS_FINE_LOCATION);
        want.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(want.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // noted only once answered, so the card doesn't say "Open settings" while the question is still showing
        DriveService.prefs(this).edit().putBoolean("asked", true).apply();
        pageChanged();
    }

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    /* Saving: the phone asks where to put the file (Downloads, Drive...). */
    private void startSave(String name, String mime, String text) {
        pendingSave = text;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_SAVE);
        } catch (Exception e) {
            pendingSave = null;
            toast("Saving files isn't available on this phone");
        }
    }

    private void startOpen() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_OPEN);
        } catch (Exception e) {
            toast("Opening files isn't available on this phone");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
        if (requestCode == REQ_SAVE) {
            String text = pendingSave;
            pendingSave = null;
            if (uri == null || text == null) return;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                toast("Saved");
            } catch (Exception e) {
                toast("Could not save the file");
            }
        } else if (requestCode == REQ_OPEN && uri != null) {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[65536];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 50_000_000) throw new Exception("too big");
                }
                String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                if (web != null) {
                    web.evaluateJavascript("window.__hgvNativeFile && window.__hgvNativeFile(" + JSONObject.quote(text) + ")", null);
                }
            } catch (Exception e) {
                toast("Could not read that file");
            }
        }
    }

    /* What the page can call. These run on a background thread. */
    private class Bridge {
        @JavascriptInterface
        public String info() {
            try {
                SharedPreferences p = DriveService.prefs(MainActivity.this);
                JSONObject o = new JSONObject();
                o.put("location", hasLocation());
                o.put("notifications", Build.VERSION.SDK_INT < 33
                        || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
                o.put("running", DriveService.running);
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                o.put("gpsOn", lm == null || lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
                o.put("speedKmh", DriveService.speedKmh);
                // after "Don't allow" twice the phone stops asking; then only Settings works
                o.put("canAsk", !p.getBoolean("asked", false)
                        || shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION));
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String takeEvents() {
            return DriveService.takeEvents(MainActivity.this);
        }

        @JavascriptInterface
        public void setTracking(String json) {
            DriveService.configure(MainActivity.this, json);
        }

        @JavascriptInterface
        public void requestPermissions() {
            runOnUiThread(MainActivity.this::askPermissions);
        }

        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", getPackageName(), null)));
                } catch (Exception e) {
                    toast("Open your phone's Settings, then Apps, then HGV Hours");
                }
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String mime, String text) {
            runOnUiThread(() -> startSave(name, mime, text));
        }

        @JavascriptInterface
        public void openFile() {
            runOnUiThread(MainActivity.this::startOpen);
        }
    }
}
