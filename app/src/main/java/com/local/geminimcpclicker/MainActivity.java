package com.local.geminimcpclicker;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private WebView webView;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private volatile boolean rootGranted = false;
    private volatile boolean geminiAlive = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0B0D12"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new NativeBridge(), "Android");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");

        refreshSystemChecks();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSystemChecks();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdownNow();
    }

    private void refreshSystemChecks() {
        bg.execute(() -> {
            rootGranted = checkRootSilent();
            if (rootGranted) {
                geminiAlive = GeminiMcpClickerService.isGeminiAliveNow();
                AppState.lastGeminiAlive = geminiAlive;
            } else {
                geminiAlive = false;
            }
            pushStateToJs();
        });
    }

    private boolean checkRootSilent() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void pushStateToJs() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window.renderState && window.renderState();", null);
            }
        });
    }

    private class NativeBridge {

        @JavascriptInterface
        public String getState() {
            try {
                JSONObject o = new JSONObject();
                o.put("enabled", AppState.isEnabled(MainActivity.this));
                o.put("accessibilityOn", AppState.isAccessibilityEnabled(MainActivity.this));
                o.put("serviceRunning", AppState.serviceRunning);
                o.put("rootGranted", rootGranted);
                o.put("geminiAlive", geminiAlive || AppState.lastGeminiAlive);
                o.put("clickCount", AppState.getClickCount(MainActivity.this));
                o.put("tapsPerBurst", AppState.getTapsPerBurst(MainActivity.this));
                JSONArray logs = new JSONArray();
                for (String line : AppState.getLogs()) {
                    logs.put(line);
                }
                o.put("logs", logs);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void setEnabled(boolean enabled) {
            AppState.setEnabled(MainActivity.this, enabled);
            if (enabled && rootGranted && !AppState.isAccessibilityEnabled(MainActivity.this)) {
                enableAccessibilityViaRoot();
            } else {
                pushStateToJs();
            }
        }

        @JavascriptInterface
        public void setTapsPerBurst(int count) {
            AppState.setTapsPerBurst(MainActivity.this, count);
            pushStateToJs();
        }

        @JavascriptInterface
        public void refresh() {
            refreshSystemChecks();
        }

        @JavascriptInterface
        public void requestRoot() {
            bg.execute(() -> {
                rootGranted = checkRootSilent();
                AppState.log(rootGranted ? "Root подтверждён" : "Root не выдан");
                if (rootGranted) {
                    geminiAlive = GeminiMcpClickerService.isGeminiAliveNow();
                }
                pushStateToJs();
            });
        }

        @JavascriptInterface
        public void enableAccessibilityViaRoot() {
            bg.execute(() -> {
                String svc = getPackageName() + "/.GeminiMcpClickerService";
                String cmd = "CUR=$(settings get secure enabled_accessibility_services); "
                    + "echo \"$CUR\" | grep -q \"" + svc + "\" || { "
                    + "[ \"$CUR\" = \"null\" ] || [ -z \"$CUR\" ] && NEW=\"" + svc + "\" || NEW=\"$CUR:" + svc + "\"; "
                    + "settings put secure enabled_accessibility_services \"$NEW\"; }; "
                    + "settings put secure accessibility_enabled 1";
                boolean ok = false;
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                    ok = p.waitFor() == 0;
                } catch (Exception ignored) {}

                if (ok) {
                    rootGranted = true;
                    AppState.log("Служба Accessibility включена через Root");
                    try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                    pushStateToJs();
                } else {
                    AppState.log("Нет Root — открываю системные настройки");
                    openAccessibilitySettings();
                }
            });
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void clearLogs() {
            AppState.clearLogs();
            pushStateToJs();
        }
    }
}
