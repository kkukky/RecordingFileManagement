package com.kkukky.recordfiles;

import android.app.Activity;
import android.app.PendingIntent;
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

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.Scope;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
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


    // ---------- 구글 드라이브 백업 ----------
    private static final int RC_AUTH = 9001;
    private static final String DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String DRIVE_ROOT = "녹음파일정리";
    private volatile boolean dRunning = false;
    private volatile int dTotal = 0, dDone = 0, dFail = 0;
    private volatile String dMsg = "", dErr = "";
    private String pendingJson = "";

    private SharedPreferences sp() {
        return getSharedPreferences("prefs", Context.MODE_PRIVATE);
    }

    private void startBackup(String json) {
        if (dRunning) return;
        dRunning = true;
        dTotal = 0;
        dDone = 0;
        dFail = 0;
        dErr = "";
        dMsg = "구글 계정 확인 중…";
        pendingJson = json;
        try {
            AuthorizationRequest req = AuthorizationRequest.builder()
                    .setRequestedScopes(Collections.singletonList(new Scope(DRIVE_SCOPE))).build();
            Identity.getAuthorizationClient(this).authorize(req)
                    .addOnSuccessListener(r -> {
                        if (r.hasResolution()) {
                            try {
                                PendingIntent pi = r.getPendingIntent();
                                startIntentSenderForResult(pi.getIntentSender(), RC_AUTH, null, 0, 0, 0);
                            } catch (Exception e) {
                                failBackup("로그인 창을 열 수 없어요: " + e.getMessage());
                            }
                        } else {
                            runUpload(r.getAccessToken(), pendingJson);
                        }
                    })
                    .addOnFailureListener(e -> failBackup("구글 로그인 실패: " + e.getMessage()));
        } catch (Exception e) {
            failBackup("구글 로그인 실패: " + e.getMessage());
        }
    }

    private void failBackup(String m) {
        dErr = m;
        dMsg = "";
        dRunning = false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == RC_AUTH) {
            if (resultCode != RESULT_OK || data == null) {
                failBackup("구글 로그인을 취소했어요");
                return;
            }
            try {
                AuthorizationResult r = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data);
                runUpload(r.getAccessToken(), pendingJson);
            } catch (Exception e) {
                failBackup("구글 로그인 실패: " + e.getMessage());
            }
        }
    }

    private String http(String method, String url, String token, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            OutputStream o = c.getOutputStream();
            o.write(body.getBytes(Charset.forName("UTF-8")));
            o.close();
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String res = "";
        if (in != null) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            res = new String(bo.toByteArray(), Charset.forName("UTF-8"));
        }
        if (code >= 400) throw new IOException("드라이브 오류 " + code + " " + (res.length() > 120 ? res.substring(0, 120) : res));
        return res;
    }

    private String findId(String token, String name, String parent, boolean folder) throws Exception {
        String q = "name='" + name.replace("\\", "\\\\").replace("'", "\\'") + "' and trashed=false"
                + (folder ? " and mimeType='application/vnd.google-apps.folder'" : "")
                + (parent != null ? " and '" + parent + "' in parents" : " and 'root' in parents");
        String res = http("GET", "https://www.googleapis.com/drive/v3/files?fields=files(id)&pageSize=1&q="
                + URLEncoder.encode(q, "UTF-8"), token, null);
        JSONArray a = new JSONObject(res).getJSONArray("files");
        return a.length() > 0 ? a.getJSONObject(0).getString("id") : null;
    }

    private String ensureFolder(String token, String name, String parent, Map<String, String> cache, String key) throws Exception {
        String c = cache.get(key);
        if (c != null) return c;
        String id = findId(token, name, parent, true);
        if (id == null) {
            JSONObject m = new JSONObject();
            m.put("name", name);
            m.put("mimeType", "application/vnd.google-apps.folder");
            if (parent != null) m.put("parents", new JSONArray().put(parent));
            id = new JSONObject(http("POST", "https://www.googleapis.com/drive/v3/files?fields=id", token, m.toString())).getString("id");
        }
        cache.put(key, id);
        return id;
    }

    private String uploadFile(String token, File f, String parent) throws Exception {
        JSONObject m = new JSONObject();
        m.put("name", f.getName());
        m.put("parents", new JSONArray().put(parent));
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id").openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        c.setDoOutput(true);
        OutputStream o = c.getOutputStream();
        o.write(m.toString().getBytes(Charset.forName("UTF-8")));
        o.close();
        if (c.getResponseCode() >= 400) throw new IOException("업로드 시작 실패 " + c.getResponseCode());
        String loc = c.getHeaderField("Location");
        if (loc == null) throw new IOException("업로드 주소가 없어요");
        HttpURLConnection u = (HttpURLConnection) new URL(loc).openConnection();
        u.setRequestMethod("PUT");
        u.setDoOutput(true);
        u.setFixedLengthStreamingMode(f.length());
        u.setConnectTimeout(20000);
        u.setReadTimeout(120000);
        OutputStream out = u.getOutputStream();
        InputStream in = new FileInputStream(f);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        out.close();
        int code = u.getResponseCode();
        InputStream ri = code >= 400 ? u.getErrorStream() : u.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (ri != null) {
            byte[] b2 = new byte[4096];
            int k;
            while ((k = ri.read(b2)) > 0) bo.write(b2, 0, k);
            ri.close();
        }
        if (code >= 400) throw new IOException("업로드 실패 " + code);
        return new JSONObject(new String(bo.toByteArray(), Charset.forName("UTF-8"))).getString("id");
    }

    private void runUpload(final String token, final String json) {
        dMsg = "드라이브 폴더 준비 중…";
        new Thread(() -> {
            try {
                JSONArray items = new JSONArray(json);
                dTotal = items.length();
                Map<String, String> cache = new HashMap<>();
                String root = ensureFolder(token, DRIVE_ROOT, null, cache, "");
                sp().edit().putString("driveFolder", root).apply();
                JSONObject done = new JSONObject(sp().getString("drive", "{}"));
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.getJSONObject(i);
                    File f = new File(it.getString("p"));
                    String rel = it.optString("rel", "");
                    dMsg = f.getName();
                    try {
                        if (!f.exists()) throw new IOException("파일이 없어요");
                        String parent = root, key = "";
                        if (rel.length() > 0) {
                            for (String part : rel.split("/")) {
                                if (part.isEmpty()) continue;
                                key = key + "/" + part;
                                parent = ensureFolder(token, part, parent, cache, key);
                            }
                        }
                        String id = findId(token, f.getName(), parent, false);
                        if (id == null) id = uploadFile(token, f, parent);
                        done.put(f.getName(), id);
                        sp().edit().putString("drive", done.toString()).apply();
                    } catch (Exception e) {
                        dFail++;
                        dErr = f.getName() + " : " + e.getMessage();
                    }
                    dDone = i + 1;
                }
                dMsg = "";
            } catch (Exception e) {
                dErr = String.valueOf(e.getMessage());
            }
            dRunning = false;
        }).start();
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
        public String deleteFiles(String json) {
            int ok = 0;
            JSONArray fails = new JSONArray();
            try {
                JSONArray arr = new JSONArray(json);
                String root = Environment.getExternalStorageDirectory().getAbsolutePath() + "/Recordings/";
                for (int i = 0; i < arr.length(); i++) {
                    File f = new File(arr.getString(i));
                    if (!f.getAbsolutePath().startsWith(root)) {
                        fails.put(f.getName() + " : 녹음 폴더 밖의 파일이에요");
                    } else if (!f.exists() || f.delete()) {
                        ok++;
                    } else {
                        fails.put(f.getName() + " : 지울 수 없어요");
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
        public void driveBackup(String json) {
            runOnUiThread(() -> startBackup(json));
        }

        @JavascriptInterface
        public String driveState() {
            try {
                JSONObject o = new JSONObject();
                o.put("running", dRunning);
                o.put("total", dTotal);
                o.put("done", dDone);
                o.put("fail", dFail);
                o.put("msg", dMsg);
                o.put("err", dErr);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void openDriveFolder() {
            String id = sp().getString("driveFolder", "");
            if (id.isEmpty()) return;
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://drive.google.com/drive/folders/" + id)));
                } catch (Exception ignored) {
                }
            });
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
