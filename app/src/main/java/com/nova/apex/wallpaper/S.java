package com.nova.apex.wallpaper;

import android.app.KeyguardManager;
import android.app.Presentation;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.service.wallpaper.WallpaperService;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class S extends WallpaperService {
    // Wallpaper pages currently running, so the background assistant can animate them
    static final java.util.Set<WebView> walls = new java.util.HashSet<>();

    // Runs JS on every wallpaper page (main thread only)
    static void toWalls(String code) {
        for (WebView w : walls) w.evaluateJavascript(code, null);
    }

    @Override
    public Engine onCreateEngine() {
        return new E();
    }

    class E extends Engine {
        private final Handler h = new Handler(Looper.getMainLooper());
        private WebView v;
        private VirtualDisplay vd;
        private Presentation pres;
        private boolean vis = false;
        private boolean fallback = false;
        private int w = 1080, ht = 2400;
        private final Runnable drawLoop = this::drawFrame;

        // Lock screen -> home: tells the page when the phone is locked or was just unlocked,
        // so the cards and clock can animate in as you unlock (no duplicate clock on the lock screen)
        private final BroadcastReceiver lockRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_USER_PRESENT.equals(i.getAction())) sendLock(false, true);
                else if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) sendLock(true, false);
            }
        };
        private boolean lockRxOn = false;

        private boolean isLocked() {
            try {
                KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                return km != null && km.isKeyguardLocked();
            } catch (Exception e) {
                return false;
            }
        }

        private void sendLock(boolean locked, boolean animate) {
            if (v == null) return;
            v.evaluateJavascript("window.setLock&&setLock(" + locked + "," + animate + ")", null);
        }

        @Override
        public void onCreate(SurfaceHolder sh) {
            super.onCreate(sh);
            setTouchEventsEnabled(true);
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(Intent.ACTION_USER_PRESENT);
                f.addAction(Intent.ACTION_SCREEN_OFF);
                registerReceiver(lockRx, f);
                lockRxOn = true;
            } catch (Exception ignored) {
            }
        }

        private WebView makeWebView(Context c) {
            WebView wv = new WebView(c);
            WebSettings s = wv.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setAllowFileAccess(true);
            wv.setWebViewClient(new WebViewClient());
            wv.setBackgroundColor(Color.parseColor("#060913"));
            wv.addJavascriptInterface(new Object() {
                @JavascriptInterface
                public void openAssistant() {
                    try {
                        Intent i = new Intent(S.this, M.class)
                                .setAction(M.ACTION_TALK)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        startActivity(i);
                    } catch (Exception ignored) {
                    }
                }

                // Shift strip on the wallpaper: reads only if Calendar was already allowed in the app
                @JavascriptInterface
                public String getShifts(int days, String work, String off, String wknd) {
                    return Cal.shifts(S.this, days, work, off, wknd);
                }

                @JavascriptInterface
                public String calendarStatus() {
                    return Cal.allowed(S.this) ? "granted" : "ask";
                }

                // Weather card: reads the phone's rough location only if it was already allowed in the app
                @JavascriptInterface
                public String getLocation() {
                    return Loc.last(S.this);
                }

                // Crew PC heartbeat and upload check on the wallpaper: read-only GET of the two
                // Google Drive files Colin linked in DASH, and his channel's public uploads feed. Only those hosts are allowed.
                @JavascriptInterface
                public void crewGet(String id, String url) {
                    new Thread(() -> {
                        int status = 0;
                        String out = "";
                        java.net.HttpURLConnection conn = null;
                        try {
                            java.net.URL u = new java.net.URL(url);
                            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.US);
                            if (!"https".equals(u.getProtocol()) || !(host.equals("drive.usercontent.google.com") || host.equals("drive.google.com") || host.equals("docs.google.com") || host.equals("www.youtube.com")))
                                throw new IllegalArgumentException("only Google Drive links");
                            conn = (java.net.HttpURLConnection) u.openConnection();
                            conn.setConnectTimeout(15000);
                            conn.setReadTimeout(30000);
                            status = conn.getResponseCode();
                            java.io.InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                            if (in != null) {
                                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0 && bo.size() < 512 * 1024) bo.write(buf, 0, n);
                                in.close();
                                out = new String(bo.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                            }
                        } catch (Exception e) {
                            out = String.valueOf(e.getMessage());
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                        final String js = "window.onHttp&&onHttp(" + org.json.JSONObject.quote(id) + "," + status + "," + org.json.JSONObject.quote(out) + ")";
                        h.post(() -> { if (walls.contains(wv)) wv.evaluateJavascript(js, null); });
                    }).start();
                }
            }, "Android");
            wv.loadUrl("file:///android_asset/a.html?mode=wallpaper");
            walls.add(wv);
            return wv;
        }

        // Draw the page straight onto the wallpaper surface through a private virtual display.
        // This uses the GPU and is much smoother than copying the page by hand every frame.
        private void setup(SurfaceHolder sh) {
            if (fallback) {
                layoutFallback();
                return;
            }
            int dpi = getResources().getDisplayMetrics().densityDpi;
            try {
                if (vd == null) {
                    DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                    vd = dm.createVirtualDisplay("NovaApexWallpaper", w, ht, dpi, sh.getSurface(), 0);
                    pres = new Presentation(S.this, vd.getDisplay(), android.R.style.Theme_DeviceDefault_NoActionBar);
                    if (pres.getWindow() != null) pres.getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
                    v = makeWebView(pres.getContext());
                    pres.setContentView(v);
                    pres.show();
                } else {
                    vd.setSurface(sh.getSurface());
                    vd.resize(w, ht, dpi);
                }
            } catch (Exception e) {
                // Some phones don't allow this; fall back to the slower copy method
                releasePresentation();
                fallback = true;
                v = makeWebView(S.this);
                layoutFallback();
                if (vis) startDrawLoop();
            }
        }

        private void releasePresentation() {
            try {
                if (pres != null) pres.dismiss();
            } catch (Exception ignored) {
            }
            pres = null;
            if (vd != null) vd.release();
            vd = null;
            if (v != null) {
                walls.remove(v);
                v.destroy();
            }
            v = null;
        }

        private void layoutFallback() {
            if (v == null) return;
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(ht, View.MeasureSpec.EXACTLY));
            v.layout(0, 0, w, ht);
        }

        private void startDrawLoop() {
            h.removeCallbacks(drawLoop);
            h.post(drawLoop);
        }

        private void drawFrame() {
            if (!vis || !fallback || v == null) return;
            SurfaceHolder sh = getSurfaceHolder();
            Canvas c = null;
            try {
                c = sh.lockCanvas();
                if (c != null) v.draw(c);
            } catch (Exception ignored) {
            } finally {
                if (c != null) {
                    try {
                        sh.unlockCanvasAndPost(c);
                    } catch (Exception ignored) {
                    }
                }
            }
            h.postDelayed(drawLoop, 33);
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder sh, int format, int width, int height) {
            super.onSurfaceChanged(sh, format, width, height);
            w = width;
            ht = height;
            setup(sh);
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder sh) {
            h.removeCallbacks(drawLoop);
            if (vd != null) vd.setSurface(null);
            super.onSurfaceDestroyed(sh);
        }

        @Override
        public void onVisibilityChanged(boolean b) {
            vis = b;
            if (v == null) return;
            if (b) {
                v.onResume();
                v.evaluateJavascript("window.syncConfig&&syncConfig();window.setPaused&&setPaused(false)", null);
                sendLock(isLocked(), false);
                if (fallback) startDrawLoop();
            } else {
                // Stop animating while hidden so the wallpaper doesn't drain the battery
                v.evaluateJavascript("window.setPaused&&setPaused(true)", null);
                h.removeCallbacks(drawLoop);
                v.onPause();
            }
        }

        @Override
        public void onTouchEvent(MotionEvent e) {
            if (v != null) v.dispatchTouchEvent(e);
        }

        @Override
        public void onDestroy() {
            h.removeCallbacks(drawLoop);
            if (lockRxOn) {
                try { unregisterReceiver(lockRx); } catch (Exception ignored) { }
                lockRxOn = false;
            }
            releasePresentation();
            super.onDestroy();
        }
    }
}
