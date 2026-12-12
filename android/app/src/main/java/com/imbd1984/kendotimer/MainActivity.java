package com.imbd1984.kendotimer;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.Iterator;

/** 화면은 앱 안에 넣은 웹 화면(assets/index.html), 소리는 Engine이 맡음. */
public class MainActivity extends Activity {
    private WebView web;
    private Engine engine;
    private boolean wantAudio = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(16, 26, 58));
        setContentView(web);
        immersive();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        engine = new Engine(this, json -> web.post(() -> web.evaluateJavascript("window.__appMsg&&window.__appMsg(" + json + ")", null)));
        web.addJavascriptInterface(new Bridge(), "KendoApp");
        web.loadUrl("file:///android_asset/index.html");

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    /** 웹 화면에서 부르는 함수들 (window.KendoApp) */
    final class Bridge {
        @JavascriptInterface public double now() { return Engine.now(); }

        @JavascriptInterface public boolean start() {
            wantAudio = true;
            if (!engine.hasPermission()) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1));
                return false;
            }
            return engine.start();
        }

        @JavascriptInterface public double beep(double at, double vol) { return engine.beep(at, vol); }

        @JavascriptInterface public void cancelBeep() { engine.cancelBeep(); }

        @JavascriptInterface public void config(String json) {
            try {
                JSONObject o = new JSONObject(json);
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = o.get(k);
                    double d = v instanceof Boolean ? (((Boolean) v) ? 1 : 0) : o.optDouble(k, Double.NaN);
                    if (!Double.isNaN(d)) engine.det.set(k, d);
                }
            } catch (Exception ignored) { }
        }

        @JavascriptInterface public String info() { return engine.info(); }

        @JavascriptInterface public void setRoute(String mic, String out) { engine.setRoute(mic, out); }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        boolean ok = r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED;
        web.evaluateJavascript("window.__appPerm&&window.__appPerm(" + ok + ")", null);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__appBack?window.__appBack():false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        web.evaluateJavascript("window.__appPause&&window.__appPause()", null);
        engine.stop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        immersive();
        if (wantAudio && engine.hasPermission()) engine.start();
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) immersive();
    }

    @Override
    protected void onDestroy() {
        engine.stop();
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }
}
