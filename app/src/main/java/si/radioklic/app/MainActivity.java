package si.radioklic.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Prikaže vmesnik (assets/index.html) in ga poveže s storitvijo RadioService. */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";     // Googlov naslov, rezerviran za vsebino aplikacij
    private static final int PICK = 1, SAVE = 2;

    private final Handler h = new Handler(Looper.getMainLooper());
    // Strani v oknih (vreme, radar ...) žetona ne poznajo, zato ne morejo upravljati radia
    private final String token = UUID.randomUUID().toString();
    private WebView web;
    private FrameLayout root;
    private ValueCallback<Uri[]> picker;
    private String toSave;

    @SuppressLint("SetJavaScriptEnabled")
    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        web = new WebView(this);
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        // Android 15 riše pod sistemskima vrsticama in tipkovnico: odmakni vsebino
        root.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in.consumeSystemWindowInsets();
        });
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        barve(RadioService.prefs(this).getBoolean("temna", false));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "RadioKlicNative");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                if (r.isForMainFrame() && "/index.html".equals(u.getPath())) return page();
                return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                if (!r.isForMainFrame() || HOST.equals(r.getUrl().getHost())) return false;
                external(r.getUrl());
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picker != null) picker.onReceiveValue(null);
                picker = cb;
                try {
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK);
                } catch (ActivityNotFoundException e) { picker = null; return false; }
                return true;
            }
        });
        web.loadUrl("https://" + HOST + "/index.html");
    }

    /** Ozadje in sistemski vrstici v barvi izbrane teme. */
    @SuppressWarnings("deprecation")
    private void barve(boolean temna) {
        int bg = temna ? 0xFF14181D : 0xFFFBFAF7, spodaj = temna ? 0xFF1C2128 : 0xFFF1EEE7;
        root.setBackgroundColor(bg);
        web.setBackgroundColor(bg);
        getWindow().setStatusBarColor(bg);
        // Android 7 zna v spodnji vrstici samo svetle gumbe
        getWindow().setNavigationBarColor(Build.VERSION.SDK_INT >= 26 || temna ? spodaj : 0xFF000000);
        getWindow().getDecorView().setSystemUiVisibility(temna ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private WebResourceResponse page() {
        try (InputStream in = getAssets().open("index.html")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            String html = new String(o.toByteArray(), StandardCharsets.UTF_8);
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            html = html.replaceFirst("<head>", "<head><script>window.RKN={t:'" + token + "',v:'" + v + "'}</script>");
            return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { return null; }
    }

    private void external(Uri u) {
        String s = String.valueOf(u.getScheme());
        if (!s.equals("https") && !s.equals("http") && !s.equals("mailto")) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW, u)); }
        catch (ActivityNotFoundException e) { Toast.makeText(this, RadioService.t(this, "Ni aplikacije za to povezavo", "No app can open this link"), Toast.LENGTH_SHORT).show(); }
    }

    private void state(JSONObject o) { if (web != null) web.evaluateJavascript("window.natState&&natState(" + o + ")", null); }
    private void sync() { if (RadioService.self != null) RadioService.self.emit(); else state(RadioService.idle(this)); }

    @Override protected void onStart() { super.onStart(); web.onResume(); RadioService.listener = this::state; sync(); }
    @Override protected void onStop() { RadioService.listener = null; web.onPause(); super.onStop(); }
    @Override protected void onDestroy() { if (web != null) { web.destroy(); web = null; } super.onDestroy(); }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        web.evaluateJavascript("window.natBack?natBack():false", r -> { if (!"true".equals(r)) moveTaskToBack(true); });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        Uri u = res == RESULT_OK && d != null ? d.getData() : null;
        if (req == PICK && picker != null) {
            picker.onReceiveValue(u == null ? null : new Uri[]{u});
            picker = null;
        } else if (req == SAVE && toSave != null) {
            if (u != null) {
                try (OutputStream o = getContentResolver().openOutputStream(u, "wt")) {
                    o.write(toSave.getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, RadioService.t(this, "Shranjeno", "Saved"), Toast.LENGTH_SHORT).show();
                } catch (IOException | RuntimeException e) { Toast.makeText(this, RadioService.t(this, "Shranjevanje ni uspelo", "Saving failed"), Toast.LENGTH_LONG).show(); }
            }
            toSave = null;
        }
    }

    /** Ukazi iz vmesnika. */
    private class Bridge {
        @JavascriptInterface
        public void call(String t, String cmd, String json) {
            if (!token.equals(t)) return;
            h.post(() -> { try { run(cmd, new JSONObject(json)); } catch (JSONException ignored) { } });
        }
    }

    private void run(String cmd, JSONObject o) throws JSONException {
        if (isFinishing() || web == null) return;
        RadioService r = RadioService.self;
        switch (cmd) {
            case "play":
                RadioService.send(this, RadioService.PLAY, o.toString());
                // Enkrat vprašaj za obvestila: brez njih po daljši pavzi ni gumba na zaklenjenem zaslonu
                if (Build.VERSION.SDK_INT >= 33 && !RadioService.prefs(this).getBoolean("vprasan", false)) {
                    RadioService.prefs(this).edit().putBoolean("vprasan", true).apply();
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
                }
                break;
            case "stop": if (r != null) r.stopRadio(); break;
            case "timer": if (r != null) r.setTimer(o.optInt("min"), o.optBoolean("fade", true)); break;
            case "vol":
                if (r != null) r.setVolume(o.optDouble("v", 0.5));
                else {
                    AudioManager a = (AudioManager) getSystemService(AUDIO_SERVICE);
                    try { a.setStreamVolume(AudioManager.STREAM_MUSIC, (int) Math.round(o.optDouble("v", 0.5) * a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0); }
                    catch (SecurityException ignored) { }
                }
                break;
            case "cfg":
                RadioService.prefs(this).edit().putBoolean("dvig", o.optBoolean("on")).putInt("dvigPct", o.optInt("pct", 30))
                        .putString("besede", o.optString("kw")).putInt("staro", o.optInt("stale", 90)).putInt("naZaslonu", o.optInt("n", 9)).putBoolean("en", o.optBoolean("en")).apply();
                if (r != null) r.checkBoost();
                break;
            case "stations":
                RadioService.shrani(this, o.getJSONArray("a").toString());
                break;
            case "export":
                toSave = o.getString("text");
                try {
                    startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/json").putExtra(Intent.EXTRA_TITLE, o.getString("name")), SAVE);
                } catch (ActivityNotFoundException e) { toSave = null; }
                break;
            case "tema":
                RadioService.prefs(this).edit().putBoolean("temna", o.optBoolean("dark")).apply();
                barve(o.optBoolean("dark"));
                break;
            case "sync": sync(); break;
            default:
        }
    }
}
