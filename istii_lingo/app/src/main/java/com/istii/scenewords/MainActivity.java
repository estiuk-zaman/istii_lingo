package com.istii.scenewords;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.HapticFeedbackConstants;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.WindowManager;
import android.widget.Toast;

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
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_EXPORT = 1;
    private static final int REQ_IMPORT = 2;
    private static final int REQ_SUBTITLE = 4;
    private static final int MAX_SUBTITLE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_IMPORT_BYTES = 40 * 1024 * 1024;

    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile String sharedText = "";
    private String pendingExport = "";
    private volatile String openTab = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) pendingExport = readExportCache();
        else readShared(getIntent());

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int r = tts.setLanguage(Locale.US);
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
                // Tells the page when a line has finished, for shadowing.
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) { }

                    @Override
                    public void onDone(String id) { spoken(id, true); }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onError(String id) { spoken(id, false); }
                });
            }
        });

        web = new WebView(this);
        web.setBackgroundColor(0xFF0D0B1C);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // Only the bundled page may load; it alone gets access to the bridge.
        web.setWebViewClient(new WebViewClient() {
            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) { return true; }

            // Android 7+ calls this one. No @Override so it also compiles against older SDKs.
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
        });
        // Without this, confirm() dialogs (delete, replace) are silently cancelled.
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        readShared(intent);
        js("window.onOpen && window.onOpen(); window.onShared && window.onShared()");
    }

    private void readShared(Intent i) {
        if (i == null) return;
        // Reopening from Recents replays the old intent; don't act on it twice.
        if ((i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        if ("review".equals(i.getStringExtra("open"))) openTab = "review";
        CharSequence t = null;
        if (Intent.ACTION_SEND.equals(i.getAction())) t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        else if (Intent.ACTION_PROCESS_TEXT.equals(i.getAction())) t = i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        if (t != null) sharedText = t.toString();
    }

    private void js(String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private void keepScreenOn(boolean on) {
        runOnUiThread(() -> {
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    private void spoken(String id, boolean ok) {
        js("window.onSpoken && window.onSpoken(" + JSONObject.quote(id) + "," + ok + ")");
    }

    private void toast(String m) {
        runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false",
                handled -> { if (!"true".equals(handled)) moveTaskToBack(true); });
    }

    @Override
    protected void onPause() {
        js("window.onPause && window.onPause()");
        if (tts != null) tts.stop();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        js("window.onResume && window.onResume()");
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] permissions, int[] results) {
        if (req == 3 && results.length > 0 && results[0] != PackageManager.PERMISSION_GRANTED) {
            js("window.onNotificationsDenied()");
        }
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("restored", true);
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > max) throw new IOException("File too large");
        }
        return out.toByteArray();
    }

    private static void writeAtomic(File target, String text) throws IOException {
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        }
        if (!tmp.renameTo(target)) throw new IOException("Save failed");
    }

    private String readExportCache() {
        try (FileInputStream in = new FileInputStream(new File(getCacheDir(), "export.json"))) {
            return new String(readAll(in, MAX_IMPORT_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            if (req == REQ_EXPORT) {
                if (pendingExport.isEmpty()) throw new IOException("Nothing to export");
                try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) {
                    o.write(pendingExport.getBytes(StandardCharsets.UTF_8));
                }
                toast("Backup saved");
            } else if (req == REQ_IMPORT) {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    String text = new String(readAll(in, MAX_IMPORT_BYTES), StandardCharsets.UTF_8);
                    js("window.onImport(" + JSONObject.quote(text) + ")");
                }
            } else if (req == REQ_SUBTITLE) {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    String text = decode(readAll(in, MAX_SUBTITLE_BYTES));
                    js("window.onSubtitle(" + JSONObject.quote(fileName(uri)) + "," + JSONObject.quote(text) + ")");
                }
            }
        } catch (Exception e) {
            toast("Failed: " + e.getMessage());
        }
    }

    /** Subtitle files come in several encodings. */
    private static String decode(byte[] b) {
        if (b.length >= 2 && (b[0] == (byte) 0xFF && b[1] == (byte) 0xFE || b[0] == (byte) 0xFE && b[1] == (byte) 0xFF)) {
            return new String(b, StandardCharsets.UTF_16);
        }
        try {
            String s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (CharacterCodingException e) {
            return new String(b, Charset.forName("windows-1252"));
        }
    }

    private String fileName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {
            // The name is only a convenience; the user can type it.
        }
        return "";
    }

    private SharedPreferences prefs() { return getSharedPreferences("secret", MODE_PRIVATE); }

    public class Bridge {
        @JavascriptInterface
        public String load() {
            File f = new File(getFilesDir(), "data.json");
            if (!f.exists()) return "";
            try (FileInputStream in = new FileInputStream(f)) {
                return new String(readAll(in, Integer.MAX_VALUE), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "!error";
            }
        }

        @JavascriptInterface
        public boolean save(String json) {
            try {
                writeAtomic(new File(getFilesDir(), "data.json"), json);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @JavascriptInterface
        public String takeShared() {
            String t = sharedText;
            sharedText = "";
            return t;
        }

        @JavascriptInterface
        public boolean speak(String text, float rate) {
            if (!ttsReady) return false;
            tts.setSpeechRate(rate);
            return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "w") == TextToSpeech.SUCCESS;
        }

        @JavascriptInterface
        public boolean speakTracked(String text, float rate, String id) {
            if (!ttsReady) return false;
            keepScreenOn(true); // Shadowing runs without touches.
            tts.setSpeechRate(rate);
            return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS;
        }

        @JavascriptInterface
        public void stopSpeaking() {
            keepScreenOn(false);
            if (tts != null) tts.stop();
        }

        @JavascriptInterface
        public void keepAwake(boolean on) { keepScreenOn(on); }

        @JavascriptInterface
        public void setKey(String key) { prefs().edit().putString("key", key.trim()).apply(); }

        @JavascriptInterface
        public boolean hasKey() { return !prefs().getString("key", "").isEmpty(); }

        @JavascriptInterface
        public void ai(String id, String model, String body) {
            final String key = prefs().getString("key", "");
            new Thread(() -> {
                int status = 0;
                String text = "";
                HttpURLConnection c = null;
                try {
                    if (!model.matches("[A-Za-z0-9._-]+")) throw new IOException("Bad model name");
                    c = (HttpURLConnection) new URL("https://generativelanguage.googleapis.com/v1beta/models/"
                            + model + ":generateContent").openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(120000);
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.setRequestProperty("x-goog-api-key", key);
                    try (OutputStream o = c.getOutputStream()) {
                        o.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                    status = c.getResponseCode();
                    InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
                    if (in != null) {
                        try (InputStream x = in) {
                            text = new String(readAll(x, MAX_IMPORT_BYTES), StandardCharsets.UTF_8);
                        }
                    }
                } catch (Exception e) {
                    status = 0;
                    text = String.valueOf(e.getMessage());
                } finally {
                    if (c != null) c.disconnect();
                }
                js("window.onAi(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(text) + ")");
            }).start();
        }

        @JavascriptInterface
        public void haptic() {
            runOnUiThread(() -> {
                if (web != null) web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            });
        }

        @JavascriptInterface
        public String takeOpen() {
            String t = openTab;
            openTab = "";
            return t;
        }

        @JavascriptInterface
        public void setReminder(boolean on, int hour, int minute) {
            Reminder.prefs(MainActivity.this).edit()
                    .putBoolean("on", on).putInt("hour", hour).putInt("minute", minute).apply();
            Reminder.schedule(MainActivity.this);
        }

        @JavascriptInterface
        public void askNotifications() {
            runOnUiThread(() -> {
                String p = "android.permission.POST_NOTIFICATIONS";
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{p}, 3);
                }
            });
        }

        @JavascriptInterface
        public void pickSubtitle() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_SUBTITLE);
                } catch (Exception e) {
                    toast("File picker failed: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void saveSubtitle(String json) {
            try {
                writeAtomic(new File(getFilesDir(), "subtitle.json"), json);
            } catch (IOException e) {
                toast("Could not save the subtitle");
            }
        }

        @JavascriptInterface
        public String loadSubtitle() {
            try (FileInputStream in = new FileInputStream(new File(getFilesDir(), "subtitle.json"))) {
                return new String(readAll(in, Integer.MAX_VALUE), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public void exportData(String json) {
            runOnUiThread(() -> {
                pendingExport = json;
                try {
                    writeAtomic(new File(getCacheDir(), "export.json"), json);
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/json");
                    i.putExtra(Intent.EXTRA_TITLE, "istii_lingo-backup.json");
                    startActivityForResult(i, REQ_EXPORT);
                } catch (Exception e) {
                    toast("Export failed: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void importData() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_IMPORT);
                } catch (Exception e) {
                    toast("Import failed: " + e.getMessage());
                }
            });
        }
    }
}
