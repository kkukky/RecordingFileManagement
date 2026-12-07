package com.kkukky.recordfiles;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * 화면(UI)은 assets/index.html 이 맡고,
 * 이 클래스는 파일 읽기 · 옮기기 · 재생 같은 폰 기능만 담당해요.
 */
public class MainActivity extends Activity {

    private WebView web;
    private MediaPlayer player;
    private volatile boolean playing = false;
    private volatile int posMs = 0;
    private volatile int durMs = 0;
    private volatile String playerPath = "";
    private float speed = 1.0f;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            try {
                posMs = player.getCurrentPosition();
                playing = player.isPlaying();
            } catch (Exception ignored) {
            }
            ui.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setBackgroundColor(Color.parseColor("#F5F6F2"));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.evaluateJavascript("window.onResumeApp && window.onResumeApp()", null);
        }
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript(
                "(function(){try{return window.onBack?window.onBack():false}catch(e){return false}})()",
                value -> {
                    if (!"true".equals(value)) {
                        finish();
                    }
                });
    }

    @Override
    protected void onDestroy() {
        releasePlayer();
        super.onDestroy();
    }

    private void releasePlayer() {
        ui.removeCallbacks(ticker);
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        playing = false;
        posMs = 0;
        durMs = 0;
        playerPath = "";
    }

    private File uniqueFile(File f) {
        if (!f.exists()) return f;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File c = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return f;
    }

    private void copyFile(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        OutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            out.close();
        }
        dst.setLastModified(src.lastModified());
    }

    private void walk(File dir, JSONArray out, int depth) throws Exception {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (depth < 6) walk(f, out, depth + 1);
            } else {
                JSONObject o = new JSONObject();
                o.put("p", f.getAbsolutePath());
                o.put("s", f.length());
                o.put("m", f.lastModified());
                out.put(o);
            }
        }
    }

    private long readDuration(String path) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(path);
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** JavaScript 에서 부르는 기능들 */
    public class Bridge {

        @JavascriptInterface
        public String rootPath() {
            return Environment.getExternalStorageDirectory().getAbsolutePath() + "/Recordings";
        }

        @JavascriptInterface
        public boolean hasAccess() {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return true;
        }

        @JavascriptInterface
        public void openAccessSettings() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public String version() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                JSONObject o = new JSONObject();
                o.put("name", pi.versionName);
                o.put("code", pi.getLongVersionCode());
                return o.toString();
            } catch (Exception e) {
                return "{\"name\":\"?\",\"code\":0}";
            }
        }

        @JavascriptInterface
        public String scan(String rootPath) {
            JSONArray out = new JSONArray();
            try {
                walk(new File(rootPath), out, 0);
            } catch (Throwable ignored) {
            }
            return out.toString();
        }

        @JavascriptInterface
        public String applyMoves(String json) {
            int ok = 0;
            JSONArray fails = new JSONArray();
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.getJSONObject(i);
                    File src = new File(m.getString("from"));
                    File dst = new File(m.getString("to"));
                    try {
                        if (!src.exists()) throw new IOException("원본이 없어요");
                        if (src.getAbsolutePath().equals(dst.getAbsolutePath())) {
                            ok++;
                            continue;
                        }
                        File parent = dst.getParentFile();
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw new IOException("폴더를 만들 수 없어요");
                        }
                        dst = uniqueFile(dst);
                        if (!src.renameTo(dst)) {
                            copyFile(src, dst);
                            if (dst.length() == src.length()) {
                                src.delete();
                            } else {
                                dst.delete();
                                throw new IOException("복사가 덜 됐어요");
                            }
                        }
                        ok++;
                    } catch (Exception e) {
                        fails.put(src.getName() + " : " + e.getMessage());
                    }
                }
            } catch (Exception e) {
                fails.put(String.valueOf(e.getMessage()));
            }
            try {
                JSONObject r = new JSONObject();
                r.put("ok", ok);
                r.put("fail", fails);
                return r.toString();
            } catch (Exception e) {
                return "{\"ok\":0,\"fail\":[]}";
            }
        }

        @JavascriptInterface
        public String readText(String path, int maxChars) {
            try {
                File f = new File(path);
                InputStream in = new FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    int limit = Math.max(1, maxChars) * 3;
                    while ((n = in.read(buf)) > 0 && bo.size() < limit) {
                        bo.write(buf, 0, n);
                    }
                } finally {
                    in.close();
                }
                byte[] bytes = bo.toByteArray();
                String s = new String(bytes, Charset.forName("UTF-8"));
                int bad = 0;
                for (int i = 0; i < s.length(); i++) {
                    if (s.charAt(i) == '�') bad++;
                }
                if (bad > 5) {
                    try {
                        s = new String(bytes, Charset.forName("x-windows-949"));
                    } catch (Exception ignored) {
                    }
                }
                if (s.length() > 0 && s.charAt(0) == '﻿') s = s.substring(1);
                if (s.length() > maxChars) s = s.substring(0, maxChars);
                return s;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void requestDurations(final String jsonPaths) {
            new Thread(() -> {
                try {
                    JSONArray a = new JSONArray(jsonPaths);
                    for (int i = 0; i < a.length(); i++) {
                        String p = a.getString(i);
                        long d = readDuration(p);
                        final String js = "window.onDuration&&window.onDuration(" + JSONObject.quote(p) + "," + d + ")";
                        runOnUiThread(() -> web.evaluateJavascript(js, null));
                    }
                } catch (Exception ignored) {
                }
            }).start();
        }

        @JavascriptInterface
        public String getPref(String key) {
            SharedPreferences sp = getSharedPreferences("prefs", Context.MODE_PRIVATE);
            return sp.getString(key, "");
        }

        @JavascriptInterface
        public void setPref(String key, String value) {
            getSharedPreferences("prefs", Context.MODE_PRIVATE).edit().putString(key, value).apply();
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("text", text));
                    Toast.makeText(MainActivity.this, "복사했어요", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void playerLoad(final String path) {
            runOnUiThread(() -> {
                try {
                    releasePlayer();
                    player = new MediaPlayer();
                    player.setDataSource(path);
                    player.prepare();
                    durMs = player.getDuration();
                    posMs = 0;
                    playing = false;
                    playerPath = path;
                    player.setOnCompletionListener(mp -> {
                        playing = false;
                        posMs = 0;
                        try {
                            mp.seekTo(0);
                        } catch (Exception ignored) {
                        }
                    });
                    ui.post(ticker);
                } catch (Exception e) {
                    releasePlayer();
                    Toast.makeText(MainActivity.this, "재생할 수 없는 파일이에요", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void playerToggle() {
            runOnUiThread(() -> {
                if (player == null) return;
                try {
                    if (player.isPlaying()) {
                        player.pause();
                        playing = false;
                    } else {
                        player.start();
                        try {
                            player.setPlaybackParams(new PlaybackParams().setSpeed(speed));
                        } catch (Exception ignored) {
                        }
                        playing = true;
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void playerSeek(final int ms) {
            runOnUiThread(() -> {
                if (player == null) return;
                try {
                    player.seekTo(Math.max(0, Math.min(ms, durMs)));
                    posMs = ms;
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void playerSpeed(final float v) {
            runOnUiThread(() -> {
                speed = v;
                if (player != null) {
                    try {
                        if (player.isPlaying()) {
                            player.setPlaybackParams(new PlaybackParams().setSpeed(speed));
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void playerStop() {
            runOnUiThread(() -> releasePlayer());
        }

        @JavascriptInterface
        public String playerState() {
            try {
                JSONObject o = new JSONObject();
                o.put("path", playerPath);
                o.put("pos", posMs);
                o.put("dur", durMs);
                o.put("playing", playing);
                o.put("speed", speed);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }
    }
}
