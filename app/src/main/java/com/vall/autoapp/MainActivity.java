package com.vall.autoapp;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setFitsSystemWindows(true);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);

        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "VallAndroid");
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void toast(final String m) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, m, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private boolean accessibilityEnabled() {
        if (AutoAccessibilityService.instance != null) return true;
        try {
            String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String full = getPackageName() + "/" + AutoAccessibilityService.class.getName();
            String shortName = getPackageName() + "/.AutoAccessibilityService";
            TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
            sp.setString(enabled);
            while (sp.hasNext()) {
                String item = sp.next();
                if (item.equalsIgnoreCase(full) || item.equalsIgnoreCase(shortName)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public class Bridge {

        @JavascriptInterface
        public String getLaunchableApps() {
            try {
                PackageManager pm = getPackageManager();
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> list = pm.queryIntentActivities(i, 0);

                List<String[]> apps = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                for (ResolveInfo ri : list) {
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(getPackageName()) || !seen.add(pkg)) continue;
                    String name = String.valueOf(ri.loadLabel(pm));
                    apps.add(new String[]{name, pkg});
                }
                Collections.sort(apps, new Comparator<String[]>() {
                    @Override
                    public int compare(String[] a, String[] b) {
                        int c = a[0].compareToIgnoreCase(b[0]);
                        return c != 0 ? c : a[1].compareToIgnoreCase(b[1]);
                    }
                });

                JSONArray arr = new JSONArray();
                for (String[] a : apps) {
                    JSONObject o = new JSONObject();
                    o.put("name", a[0]);
                    o.put("package", a[1]);
                    arr.put(o);
                }
                return arr.toString();
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void openApp(final String pkg) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent it = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (it == null) {
                        Toast.makeText(MainActivity.this, "Aplikasi tidak ditemukan atau tidak bisa dibuka.", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(it);
                }
            });
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                }
            });
        }

        @JavascriptInterface
        public boolean isAccessibilityEnabled() {
            return accessibilityEnabled();
        }

        /** json: {packages:[...], timeout, gap, x, y, tol, tapX, tapY} */
        @JavascriptInterface
        public void startAuto(final String json) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    AutoAccessibilityService s = AutoAccessibilityService.instance;
                    if (s == null) {
                        toast("Aktifkan Accessibility VALL AUTO APP terlebih dahulu.");
                        return;
                    }
                    if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(MainActivity.this)) {
                        toast("Izinkan Tampil di atas aplikasi lain, lalu mulai otomatisasi lagi.");
                        Intent it = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(it);
                        return;
                    }
                    s.requestStart(json);
                }
            });
        }

        @JavascriptInterface
        public void stopAuto() {
            AutoAccessibilityService s = AutoAccessibilityService.instance;
            if (s != null) s.requestStop();
        }

        @JavascriptInterface
        public void calibrate(final int x, final int y, final int delaySec) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    AutoAccessibilityService s = AutoAccessibilityService.instance;
                    if (s == null) {
                        toast("Aktifkan Accessibility VALL AUTO APP terlebih dahulu.");
                        return;
                    }
                    s.requestCalibrate(x, y, delaySec);
                }
            });
        }

        @JavascriptInterface
        public String getSavedColor() {
            return AutoAccessibilityService.savedColorHex(MainActivity.this);
        }

        @JavascriptInterface
        public String getStatus() {
            return AutoAccessibilityService.statusText();
        }

        @JavascriptInterface
        public String getLog() {
            return AutoAccessibilityService.logText();
        }
    }
}
