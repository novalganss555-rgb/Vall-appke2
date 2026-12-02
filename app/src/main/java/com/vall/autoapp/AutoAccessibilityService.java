package com.vall.autoapp;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.annotation.TargetApi;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Alur otomatis:
 * buka aplikasi 1 -> pantau layar persetujuan -> terdeteksi tercentang -> Home -> jeda
 * -> buka aplikasi 2 -> ... -> sampai semua aplikasi selesai.
 *
 * Dua putaran (Android 11+): (1) buka tiap aplikasi sampai layar loading terdeteksi, lalu ke Home;
 *  (2) ulang dari aplikasi pertama sampai layar Create Character terdeteksi, lalu ketuk Okay.
 * Deteksi:
 *  screenshot dibandingkan dengan gambar layar Create Character (assets/template.jpg) memakai
 *  korelasi silang ternormalisasi pada grid kecil. Area yang berubah-ubah (nama karakter,
 *  bendera/ikon pilihan, ikon melayang) tidak ikut dihitung.
 */
public class AutoAccessibilityService extends AccessibilityService {

    static final String PREFS = "vall_prefs";
    static final String KEY_HAS_COLOR = "has_color";
    static final String KEY_COLOR = "color";

    static volatile AutoAccessibilityService instance;

    private static final List<String> LOGS = new ArrayList<>();
    private static volatile String statusText = "BERHENTI";

    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean running = false;
    private int generation = 0;
    private int phase = 0; // 0 = menunggu persetujuan, 1 = terdeteksi, 2 = selesai untuk aplikasi ini
    private final List<String> queue = new ArrayList<>();
    private int index = 0;

    private int timeoutSec = 0;
    private int gapSec = 5;
    private int probeX = 0;
    private int probeY = 0;
    private int tol = 40;
    private int holdMs = 300;                  // putaran 1: tunggu setelah loading terdeteksi sebelum ganti aplikasi
    private boolean closeApp = true;         // putaran 2: tutup aplikasi setelah Okay diketuk
    private int okayMs = 1500;               // putaran 2: tunggu setelah Okay sebelum Home/tutup
    private int tapX = 0;
    private int tapY = 0;
    private boolean timerMode = false;       // mode timer: buka N detik -> Home -> berikutnya (tanpa deteksi gambar)
    private int openMs = 10000;              // mode timer: lama aplikasi dibuka
    private boolean loopMode = false;        // mode timer: ulangi terus

    private static final int WIN = 30;       // radius area pencarian untuk kalibrasi lama
    private static final int DIAMOND = 12;   // radius belah ketupat bagian dalam kotak centang (piksel)
    private int minMatch = 85;               // minimal kemiripan (%) dengan gambar template

    private static final int GW = 96;        // lebar grid perbandingan
    private static final int GH = 44;        // tinggi grid perbandingan
    private static final String TEMPLATE_LOADING = "template_loading.jpg";   // putaran 1: layar loading
    private static final String TEMPLATE_CREATE = "template_create.jpg";     // putaran 2: layar Create Character
    private float[] tplLoad = null;
    private float[] tplCreate = null;
    private int stage = 1;   // 1 = lewati semua aplikasi sampai loading, 2 = ulang dari aplikasi pertama sampai Create Character

    private boolean hasColor = false;
    private int targetColor = 0;

    private long appStartMs = 0;
    private int hits = 0;
    private boolean shotBusy = false;
    private int shotW = 0;
    private int shotH = 0;
    private int retries = 0;

    private static final int MAX_RETRY = 3;           // ulang buka aplikasi yang sama jika layar tidak muncul
    private static final float OKAY_FX = 0.7244f;     // posisi tombol Okay (rasio lebar layar)
    private static final float OKAY_FY = 0.7148f;     // posisi tombol Okay (rasio tinggi layar)

    private WindowManager wm;
    private TextView floatingStop;
    private WindowManager.LayoutParams floatingParams;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        loadColor();
        addLog("Accessibility terhubung");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // tidak dipakai; pemantauan dilakukan lewat polling
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        stopInternal("Accessibility diputus");
        instance = null;
        return super.onUnbind(intent);
    }

    // ------------------------------------------------------------------ API untuk MainActivity

    static String statusText() {
        return statusText;
    }

    static synchronized String logText() {
        if (LOGS.isEmpty()) return "Belum ada aktivitas.";
        StringBuilder sb = new StringBuilder();
        for (int i = LOGS.size() - 1; i >= 0; i--) {
            sb.append(LOGS.get(i));
            if (i > 0) sb.append('\n');
        }
        return sb.toString();
    }

    static String savedColorHex(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean(KEY_HAS_COLOR, false)) return "";
        int col = p.getInt(KEY_COLOR, 0);
        return String.format(Locale.US, "#%06X", col & 0xFFFFFF);
    }

    void requestStart(final String json) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                begin(json);
            }
        });
    }

    void requestStop() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                stopInternal("Otomatisasi dihentikan");
            }
        });
    }

    void requestCalibrate(final int x, final int y, final int delaySec) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            toast("Ambil warna butuh Android 11 ke atas.");
            return;
        }
        if (x <= 0 || y <= 0) {
            toast("Isi titik ceklis X dan Y dulu.");
            return;
        }
        final int d = Math.max(3, Math.min(30, delaySec));
        toast("Buka layar persetujuan (sudah tercentang) dalam " + d + " detik");
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                takeShot(-1, true, x, y);
            }
        }, d * 1000L);
    }

    // ------------------------------------------------------------------ alur utama

    private void begin(String json) {
        List<String> pkgs = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(json);
            JSONArray a = o.getJSONArray("packages");
            for (int i = 0; i < a.length(); i++) pkgs.add(a.getString(i));
            int to = o.optInt("timeout", 0);
            timeoutSec = to <= 0 ? 0 : clamp(to, 10, 3600);
            gapSec = clamp(o.optInt("gap", 5), 2, 600);
            probeX = Math.max(0, o.optInt("x", 0));
            probeY = Math.max(0, o.optInt("y", 0));
            tol = clamp(o.optInt("tol", 40), 5, 150);
            minMatch = clamp(o.optInt("min", 85), 50, 99);
            holdMs = clamp(o.optInt("holdMs", 300), 0, 60000);
            closeApp = o.optBoolean("closeApp", true);
            okayMs = clamp(o.optInt("okayMs", 1500), 0, 60000);
            tapX = Math.max(0, o.optInt("tapX", 0));
            tapY = Math.max(0, o.optInt("tapY", 0));
            timerMode = "timer".equals(o.optString("mode", "detect"));
            openMs = clamp(o.optInt("openSec", 10), 1, 3600) * 1000;
            loopMode = o.optBoolean("loop", false);
        } catch (Exception e) {
            toast("Konfigurasi tidak valid.");
            return;
        }
        if (pkgs.isEmpty()) {
            toast("Pilih minimal satu aplikasi.");
            return;
        }

        handler.removeCallbacksAndMessages(null);
        generation++;
        queue.clear();
        queue.addAll(pkgs);
        index = 0;
        retries = 0;
        stage = 1;
        running = true;
        loadColor();
        if (!timerMode && !loadTemplate()) {
            running = false;
            toast("Gagal memuat gambar template.");
            return;
        }

        if (timerMode) {
            addLog("Mulai MODE TIMER: " + queue.size() + " aplikasi, buka " + (openMs / 1000) + " dtk, jeda Home " + gapSec + " dtk, loop " + (loopMode ? "ya" : "tidak"));
        } else addLog("Mulai (tunggu setelah loading " + holdMs + " ms): " + queue.size() + " aplikasi, batas " + (timeoutSec > 0 ? timeoutSec + " dtk" : "tanpa batas") + ", jeda " + gapSec + " dtk"
                + ", deteksi gambar aktif (min " + minMatch + "%)");
        toast("Otomatisasi dimulai.");
        showFloating();
        openCurrent();
    }

    private void openCurrent() {
        if (!running) return;
        final int gen = generation;

        if (index >= queue.size()) {
            if (timerMode) {
                if (loopMode) {
                    index = 0;
                    retries = 0;
                    addLog("Loop: ulang dari aplikasi pertama");
                } else {
                    addLog("Selesai: semua aplikasi sudah diproses");
                    toast("Selesai, semua aplikasi sudah diproses.");
                    finishRun();
                    return;
                }
            } else if (stage == 1) {
                stage = 2;
                index = 0;
                retries = 0;
                addLog("Putaran 2: ulang dari aplikasi pertama sampai Create Character, lalu ketuk Okay");
            } else {
                addLog("Selesai: semua aplikasi sudah diproses");
                toast("Selesai, semua aplikasi sudah diproses.");
                finishRun();
                return;
            }
        }

        final String pkg = queue.get(index);
        Intent it = getPackageManager().getLaunchIntentForPackage(pkg);
        if (it == null) {
            addLog("Dilewati (tidak bisa dibuka): " + pkg);
            index++;
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (gen == generation) openCurrent();
                }
            }, 500);
            return;
        }
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(it);
        } catch (Exception e) {
            addLog("Gagal membuka " + pkg + ": " + e.getMessage());
            index++;
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (gen == generation) openCurrent();
                }
            }, 500);
            return;
        }

        phase = 0;
        hits = 0;
        shotBusy = false;
        appStartMs = SystemClock.elapsedRealtime();
        setStatus("PUTARAN " + stage + " · " + (index + 1) + "/" + queue.size());
        addLog("Membuka [putaran " + stage + "] (" + (index + 1) + "/" + queue.size() + ") " + pkg);

        if (timerMode) {
            setStatus("TIMER · " + (index + 1) + "/" + queue.size());
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (running && gen == generation) goHomeThenNext(gen);
                }
            }, openMs);
            return;
        }

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                poll(gen);
            }
        }, 1000);
    }

    private void poll(final int gen) {
        if (!running || gen != generation || phase != 0) return;

        long elapsed = (SystemClock.elapsedRealtime() - appStartMs) / 1000;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !shotBusy) {
            shotBusy = true;
            takeShot(gen, false, probeX, probeY);
        }

        if (timeoutSec > 0 && elapsed >= timeoutSec) {
            if (retries < MAX_RETRY) {
                retries++;
                addLog("Batas waktu habis, ulang dari awal (" + retries + "/" + MAX_RETRY + "): " + queue.get(index));
                phase = 2;
                performGlobalAction(GLOBAL_ACTION_HOME);
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (running && gen == generation) openCurrent();
                    }
                }, 1500);
            } else {
                addLog("Layar tidak muncul (putaran " + stage + "), lanjut: " + queue.get(index));
                goHomeThenNext(gen);
            }
            return;
        }

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                poll(gen);
            }
        }, 500);
    }

    private void onDetected(final int gen, String how) {
        if (phase != 0) return;
        phase = 1;
        addLog((stage == 1 ? "Layar loading terdeteksi (" : "Layar Create Character terdeteksi (") + how + ")");
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running || gen != generation) return;
                long wait = holdMs;
                if (stage == 2) {
                    wait = okayMs;
                    int x = tapX;
                    int y = tapY;
                    if (x <= 0 || y <= 0) {
                        x = Math.round(shotW * OKAY_FX);
                        y = Math.round(shotH * OKAY_FY);
                    }
                    if (x > 0 && y > 0) {
                        tap(x, y);
                        addLog("Ketuk tombol Okay (" + x + "," + y + ")");
                    }
                }
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (running && gen == generation) goHomeThenNext(gen);
                    }
                }, wait);
            }
        }, 200);
    }

    private void goHomeThenNext(final int gen) {
        phase = 2;
        final String closePkg = ((stage == 2 || timerMode) && closeApp && index < queue.size()) ? queue.get(index) : null;
        performGlobalAction(GLOBAL_ACTION_HOME);
        addLog("Kembali ke Home");
        if (closePkg != null) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    closeApplication(closePkg);
                }
            }, 700);
        }
        index++;
        retries = 0;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (running && gen == generation) openCurrent();
            }
        }, gapSec * 1000L);
    }

    /** Tutup proses aplikasi (sudah di background setelah Home) supaya tidak membuat HP lag. */
    private void closeApplication(String pkg) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                am.killBackgroundProcesses(pkg);
                addLog("Aplikasi ditutup: " + pkg);
            }
        } catch (Throwable e) {
            addLog("Gagal menutup " + pkg + ": " + e.getMessage());
        }
    }

    private void finishRun() {
        running = false;
        generation++;
        handler.removeCallbacksAndMessages(null);
        hideFloating();
        setStatus("BERHENTI");
    }

    private void stopInternal(String reason) {
        boolean was = running;
        running = false;
        generation++;
        handler.removeCallbacksAndMessages(null);
        hideFloating();
        setStatus("BERHENTI");
        if (was) {
            addLog(reason);
            toast(reason + ".");
        }
    }

    // ------------------------------------------------------------------ deteksi

    private boolean nodeCheckedInTarget() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root == null || index >= queue.size()) return false;
            CharSequence p = root.getPackageName();
            if (p == null || !p.toString().equals(queue.get(index))) return false;
            return hasChecked(root, 0);
        } catch (Throwable t) {
            return false;
        } finally {
            if (root != null) root.recycle();
        }
    }

    private boolean hasChecked(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 40) return false;
        if (n.isCheckable() && n.isChecked()) return true;
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo child = n.getChild(i);
            boolean r = hasChecked(child, depth + 1);
            if (child != null) child.recycle();
            if (r) return true;
        }
        return false;
    }

    @TargetApi(30)
    private void takeShot(final int gen, final boolean calibrate, final int x, final int y) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    int value = 0;
                    boolean ok = false;
                    try {
                        HardwareBuffer hb = result.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (hw != null) {
                            Bitmap bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                            hw.recycle();
                            if (bmp != null) {
                                shotW = bmp.getWidth();
                                shotH = bmp.getHeight();
                                value = calibrate ? pickMarkColor(bmp, x, y) : matchTemplate(bmp);
                                bmp.recycle();
                                ok = true;
                            }
                        }
                        hb.close();
                    } catch (Throwable ignored) {
                    }
                    onShot(gen, calibrate, ok, value);
                }

                @Override
                public void onFailure(int errorCode) {
                    onShot(gen, calibrate, false, 0);
                }
            });
        } catch (Throwable t) {
            onShot(gen, calibrate, false, 0);
        }
    }

    private void onShot(int gen, boolean calibrate, boolean ok, int value) {
        if (calibrate) {
            if (!ok) {
                toast("Gagal mengambil screenshot.");
                return;
            }
            if (value == 0) {
                toast("Warna centang tidak ditemukan di sekitar titik. Pastikan kotak sudah tercentang.");
                return;
            }
            SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
            ed.putBoolean(KEY_HAS_COLOR, true).putInt(KEY_COLOR, value & 0xFFFFFF).apply();
            hasColor = true;
            targetColor = value & 0xFFFFFF;
            String hex = String.format(Locale.US, "#%06X", targetColor);
            addLog("Warna centang tersimpan: " + hex);
            toast("Warna centang tersimpan: " + hex);
            return;
        }

        shotBusy = false;
        if (!running || gen != generation || phase != 0 || !ok) return;

        // value = kemiripan layar dengan gambar template (0-100)
        hits = value >= minMatch ? hits + 1 : 0;
        if (hits >= 2) onDetected(gen, "gambar terdeteksi, kemiripan " + value + "%");
    }

    /** Piksel paling "berwarna" (saturasi tinggi) di sekitar titik = tanda centang. 0 jika tidak ada. */
    private static int pickMarkColor(Bitmap b, int x, int y) {
        float[] hsv = new float[3];
        float bestScore = 0f;
        int best = 0;
        for (int dy = -WIN; dy <= WIN; dy++) {
            for (int dx = -WIN; dx <= WIN; dx++) {
                int px = x + dx;
                int py = y + dy;
                if (px < 0 || py < 0 || px >= b.getWidth() || py >= b.getHeight()) continue;
                int c = b.getPixel(px, py);
                Color.colorToHSV(c, hsv);
                float score = hsv[1] * hsv[2];
                if (hsv[2] > 0.35f && score > bestScore) {
                    bestScore = score;
                    best = c;
                }
            }
        }
        return bestScore >= 0.5f ? (0xFF000000 | (best & 0xFFFFFF)) : 0;
    }

    /**
     * Hitung piksel terang (biru muda/putih) di dalam kotak centang yang berbentuk belah ketupat.
     * Bagian dalam kotak yang kosong gelap/abu; tanda centang ✓ terang, jadi jumlahnya melonjak.
     */
    private static int countBright(Bitmap b, int x, int y) {
        int n = 0;
        for (int dy = -DIAMOND; dy <= DIAMOND; dy++) {
            for (int dx = -DIAMOND; dx <= DIAMOND; dx++) {
                if (Math.abs(dx) + Math.abs(dy) > DIAMOND) continue;
                int px = x + dx;
                int py = y + dy;
                if (px < 0 || py < 0 || px >= b.getWidth() || py >= b.getHeight()) continue;
                int c = b.getPixel(px, py);
                if (Color.green(c) > 175 && Color.blue(c) > 205) n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ pencocokan gambar

    /** Muat kedua gambar template dari assets dan ubah jadi grid abu-abu GW x GH. */
    private boolean loadTemplate() {
        if (tplLoad == null) tplLoad = loadGrid(TEMPLATE_LOADING);
        if (tplCreate == null) tplCreate = loadGrid(TEMPLATE_CREATE);
        return tplLoad != null && tplCreate != null;
    }

    private float[] loadGrid(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            Bitmap t = BitmapFactory.decodeStream(in);
            if (t == null) return null;
            float[] g = toGrid(t);
            t.recycle();
            return g;
        } catch (Throwable e) {
            addLog("Template gagal dimuat (" + name + "): " + e.getMessage());
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Rata-rata kecerahan per sel (box average), hasil array GW*GH. */
    private static float[] toGrid(Bitmap b) {
        int w = b.getWidth();
        int h = b.getHeight();
        if (w < GW || h < GH) return null;
        float[] sum = new float[GW * GH];
        int[] cnt = new int[GW * GH];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            int gy = Math.min(GH - 1, (int) ((long) y * GH / h));
            b.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int gx = Math.min(GW - 1, (int) ((long) x * GW / w));
                int c = row[x];
                float g = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c);
                sum[gy * GW + gx] += g;
                cnt[gy * GW + gx]++;
            }
        }
        for (int i = 0; i < sum.length; i++) sum[i] = cnt[i] > 0 ? sum[i] / cnt[i] : 0f;
        return sum;
    }

    /**
     * Area yang diabaikan.
     * Putaran 1 (loading): teks versi/Role, ikon melayang, bar progres + teks bawah.
     * Putaran 2 (Create Character): ikon melayang, kolom nama karakter, bendera/ikon pilihan.
     */
    private static boolean masked(int gx, int gy, boolean loading) {
        float fx = (gx + 0.5f) / GW;
        float fy = (gy + 0.5f) / GH;
        if (loading) {
            return (fy < 0.08f && fx > 0.45f) || (fx > 0.92f && fy < 0.30f) || fy > 0.82f;
        }
        if (fx > 0.92f && fy < 0.25f) return true;
        if (fx > 0.55f && fx < 0.90f && fy > 0.33f && fy < 0.50f) return true;
        return fx > 0.55f && fx < 0.90f && fy > 0.52f && fy < 0.62f;
    }

    /** Kemiripan screenshot dengan template (0-100), korelasi silang ternormalisasi. */
    private int matchTemplate(Bitmap b) {
        float[] a = toGrid(b);
        boolean loading = stage == 1;
        float[] t = loading ? tplLoad : tplCreate;
        if (a == null || t == null) return 0;
        double ma = 0, mt = 0;
        int n = 0;
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                if (masked(gx, gy, loading)) continue;
                ma += a[gy * GW + gx];
                mt += t[gy * GW + gx];
                n++;
            }
        }
        if (n == 0) return 0;
        ma /= n;
        mt /= n;
        double sab = 0, saa = 0, sbb = 0;
        for (int gy = 0; gy < GH; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                if (masked(gx, gy, loading)) continue;
                double da = a[gy * GW + gx] - ma;
                double dt = t[gy * GW + gx] - mt;
                sab += da * dt;
                saa += da * da;
                sbb += dt * dt;
            }
        }
        double den = Math.sqrt(saa * sbb);
        if (den < 1e-6) return 0;
        int pct = (int) Math.round(sab / den * 100.0);
        return Math.max(0, Math.min(100, pct));
    }

    private static boolean colorClose(int a, int b, int t) {
        return Math.abs(Color.red(a) - Color.red(b)) <= t
                && Math.abs(Color.green(a) - Color.green(b)) <= t
                && Math.abs(Color.blue(a) - Color.blue(b)) <= t;
    }

    private void tap(int x, int y) {
        try {
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(new GestureDescription.StrokeDescription(p, 0, 80));
            dispatchGesture(b.build(), null, null);
        } catch (Throwable t) {
            addLog("Gagal mengetuk: " + t.getMessage());
        }
    }

    private void loadColor() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        hasColor = p.getBoolean(KEY_HAS_COLOR, false);
        targetColor = p.getInt(KEY_COLOR, 0) & 0xFFFFFF;
    }

    // ------------------------------------------------------------------ tombol STOP melayang

    private void showFloating() {
        if (floatingStop != null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;
        try {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            floatingStop = new TextView(this);
            floatingStop.setText("■ STOP");
            floatingStop.setTextColor(Color.WHITE);
            floatingStop.setTextSize(13);
            floatingStop.setGravity(Gravity.CENTER);
            floatingStop.setContentDescription("Hentikan VALL AUTO APP");
            floatingStop.setPadding(dp(14), dp(10), dp(14), dp(10));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xDDA72D48);
            bg.setCornerRadius(dp(22));
            floatingStop.setBackground(bg);

            int type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            floatingParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            floatingParams.gravity = Gravity.TOP | Gravity.START;
            floatingParams.x = dp(12);
            floatingParams.y = dp(120);

            floatingStop.setOnTouchListener(new View.OnTouchListener() {
                int startX, startY;
                float touchX, touchY;
                boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            startX = floatingParams.x;
                            startY = floatingParams.y;
                            touchX = e.getRawX();
                            touchY = e.getRawY();
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = e.getRawX() - touchX;
                            float dy = e.getRawY() - touchY;
                            if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true;
                            floatingParams.x = startX + (int) dx;
                            floatingParams.y = startY + (int) dy;
                            try {
                                wm.updateViewLayout(floatingStop, floatingParams);
                            } catch (Exception ex) {
                                // abaikan
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!moved) stopInternal("Otomatisasi dihentikan");
                            return true;
                        default:
                            return false;
                    }
                }
            });
            wm.addView(floatingStop, floatingParams);
        } catch (Throwable t) {
            floatingStop = null;
            addLog("Tombol STOP melayang gagal: " + t.getMessage());
        }
    }

    private void updateFloating() {
        if (floatingStop != null) {
            floatingStop.setText("■ STOP " + Math.min(index + 1, queue.size()) + "/" + queue.size());
        }
    }

    private void hideFloating() {
        if (floatingStop != null && wm != null) {
            try {
                wm.removeView(floatingStop);
            } catch (Exception ignored) {
            }
        }
        floatingStop = null;
    }

    // ------------------------------------------------------------------ util

    private void setStatus(String s) {
        statusText = s;
        updateFloating();
    }

    private static synchronized void addLog(String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", new Locale("id", "ID")).format(new Date());
        LOGS.add(t + " — " + msg);
        while (LOGS.size() > 80) LOGS.remove(0);
    }

    private void toast(final String m) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(getApplicationContext(), m, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
