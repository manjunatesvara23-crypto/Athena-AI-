package app.deskmind;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.Manifest;
import android.content.pm.PackageManager;
import android.speech.RecognitionListener;
import android.speech.SpeechRecognizer;
import android.speech.tts.UtteranceProgressListener;
import android.view.WindowManager;
import android.util.Base64;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.webkit.*;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private static final String ORIGIN = "https://app.deskmind.invalid/";
    private static final int PICK = 1, SAVE = 2, VOICE = 3, MODEL = 4, MIC = 5;
    private WebView web;
    private LocalLlm llm;
    private Termux termux;
    // Hands-free voice mode. Recognizer state is only touched on the UI thread.
    private SpeechRecognizer recognizer;
    private int listenSession;
    private String pendingLang;
    private volatile String lastUtterance = "";
    private int speechSession;
    private TextToSpeech tts;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingSave;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, HttpURLConnection> live = new ConcurrentHashMap<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (!u.startsWith(ORIGIN)) return null;
                String name = u.substring(ORIGIN.length());
                String type = name.endsWith(".js") ? "text/javascript" : name.endsWith(".css") ? "text/css" : "text/html";
                try { return new WebResourceResponse(type, "utf-8", getAssets().open(name)); }
                catch (IOException e) { return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0])); }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u.toString().startsWith(ORIGIN)) return false;
                if ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(i, PICK); }
                catch (Exception e) { fileCallback = null; return false; }
                return true;
            }
        });
        llm = new LocalLlm(getApplicationContext(), this::emit);
        termux = new Termux(this, this::emit);
        tts = new TextToSpeech(this, status -> { });
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { if (id.equals(lastUtterance)) voiceEvent("spoken", ""); }
            @Override public void onError(String id) { if (id.startsWith("v")) voiceEvent("spoken", ""); }
        });
        web.loadUrl(ORIGIN + "index.html");
    }

    private void js(String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private void emit(String id, String type, String data) {
        js("window.__net(" + JSONObject.quote(id) + "," + JSONObject.quote(type) + "," + JSONObject.quote(data) + ")");
    }

    class Bridge {
        @JavascriptInterface public void request(String id, String method, String url, String headers, String body) {
            pool.execute(() -> {
                HttpURLConnection c = null;
                try {
                    URL target = new URL(url);
                    if (!target.getProtocol().startsWith("http")) throw new IOException("Only http and https are allowed");
                    c = (HttpURLConnection) target.openConnection();
                    live.put(id, c);
                    c.setRequestMethod(method);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(180000);
                    JSONObject h = new JSONObject(headers);
                    // Never let a redirect carry an API key to another host.
                    c.setInstanceFollowRedirects(!h.has("Authorization") && !h.has("x-api-key") && !h.has("x-goog-api-key"));
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) AthenaAI/0.5");
                    Iterator<String> keys = h.keys();
                    while (keys.hasNext()) { String k = keys.next(); c.setRequestProperty(k, h.getString(k)); }
                    if (!body.isEmpty()) {
                        c.setDoOutput(true);
                        try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
                    }
                    int code = c.getResponseCode();
                    emit(id, "status", String.valueOf(code));
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (in != null) try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                        char[] buf = new char[4096];
                        int n, total = 0;
                        while ((n = r.read(buf)) != -1 && total < 8_000_000) { total += n; emit(id, "data", new String(buf, 0, n)); }
                    }
                    emit(id, "end", "");
                } catch (Exception e) {
                    emit(id, "error", String.valueOf(e.getMessage()));
                } finally {
                    live.remove(id);
                    if (c != null) c.disconnect();
                }
            });
        }

        @JavascriptInterface public void abort(String id) {
            HttpURLConnection c = live.get(id);
            if (c != null) pool.execute(c::disconnect);
            llm.cancel(id);
            runOnUiThread(() -> termux.cancel(id));
        }

        @JavascriptInterface public void localGenerate(String id, String model, String system, String messages, double temperature, boolean gpu) {
            File f = modelFile(model);
            if (f == null || !f.isFile()) emit(id, "error", "Model not found. Import it again in Settings.");
            else llm.generate(id, f.getAbsolutePath(), system, messages, temperature, gpu);
        }

        @JavascriptInterface public String listModels() {
            JSONArray list = new JSONArray();
            File[] files = modelDir().listFiles();
            if (files != null) for (File f : files) {
                if (!f.getName().endsWith(".litertlm")) continue;
                try { list.put(new JSONObject().put("name", f.getName()).put("size", f.length())); }
                catch (org.json.JSONException ignored) { }
            }
            return list.toString();
        }

        @JavascriptInterface public void deleteModel(String name) {
            File f = modelFile(name);
            if (f != null) { llm.unload(); if (!f.delete()) toastLater("Could not delete"); }
        }

        @JavascriptInterface public void pickModel() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try { startActivityForResult(i, MODEL); } catch (Exception e) { toast("No file app found"); }
            });
        }

        @JavascriptInterface public void pdfText(String id, String base64) {
            pool.execute(() -> {
                try {
                    PDFBoxResourceLoader.init(getApplicationContext());
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    try (PDDocument doc = PDDocument.load(bytes)) {
                        String text = new PDFTextStripper().getText(doc);
                        emit(id, "data", text.substring(0, Math.min(text.length(), 3_000_000)));
                    }
                    emit(id, "end", "");
                } catch (Throwable e) {
                    emit(id, "error", "Could not read this PDF. It may be damaged, password protected or too large.");
                }
            });
        }

        @JavascriptInterface public void saveFile(String name, String content) {
            runOnUiThread(() -> {
                pendingSave = content;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, SAVE); } catch (Exception e) { toast("No file app found"); }
            });
        }

        @JavascriptInterface public void speak(String text) {
            if (tts.isSpeaking()) tts.stop();
            else tts.speak(text.substring(0, Math.min(text.length(), 3900)), TextToSpeech.QUEUE_FLUSH, null, "m");
        }

        @JavascriptInterface public void listen() {
            runOnUiThread(() -> {
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                try { startActivityForResult(i, VOICE); } catch (Exception e) { toast("Voice input is not available"); }
            });
        }

        @JavascriptInterface public void voiceListen(String lang) { runOnUiThread(() -> startListening(lang)); }

        @JavascriptInterface public void voiceSpeak(String text, String lang) {
            runOnUiThread(() -> {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                tts.setLanguage(lang.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(lang));
                int session = ++speechSession, max = 1500, part = 0;
                lastUtterance = "";
                tts.stop();
                for (int at = 0; at < text.length(); part++) {
                    int end = Math.min(at + max, text.length());
                    if (end < text.length()) {
                        int space = text.lastIndexOf(' ', end);
                        if (space > at) end = space;
                    }
                    String id = "v" + session + "-" + part;
                    if (end == text.length()) lastUtterance = id;
                    if (tts.speak(text.substring(at, end), TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) {
                        voiceEvent("spoken", "");
                        return;
                    }
                    at = end;
                }
                if (text.isEmpty()) voiceEvent("spoken", "");
            });
        }

        @JavascriptInterface public void voiceStop() { runOnUiThread(MainActivity.this::stopVoice); }

        @JavascriptInterface public String palette() {
            JSONObject out = new JSONObject();
            try {
                int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                out.put("night", mode == Configuration.UI_MODE_NIGHT_YES);
                if (Build.VERSION.SDK_INT >= 31) {
                    out.put("light", colors(android.R.color.system_neutral1_10, android.R.color.system_neutral1_50,
                            android.R.color.system_accent2_100, android.R.color.system_neutral1_900, android.R.color.system_neutral2_700,
                            android.R.color.system_neutral2_200, android.R.color.system_accent1_600, android.R.color.system_accent1_0));
                    out.put("dark", colors(android.R.color.system_neutral1_900, android.R.color.system_neutral1_800,
                            android.R.color.system_accent2_800, android.R.color.system_neutral1_50, android.R.color.system_neutral2_300,
                            android.R.color.system_neutral2_700, android.R.color.system_accent1_200, android.R.color.system_accent1_800));
                }
            } catch (org.json.JSONException ignored) { }
            return out.toString();
        }

        @SuppressWarnings("deprecation")
        @JavascriptInterface public void setBars(String color, boolean light) {
            runOnUiThread(() -> {
                int c = Color.parseColor(color);
                getWindow().setStatusBarColor(c);
                getWindow().setNavigationBarColor(c);
                getWindow().getDecorView().setSystemUiVisibility(light
                        ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
            });
        }

        @JavascriptInterface public void termuxSetup() {
            runOnUiThread(() -> { String m = termux.setup(); if (!m.isEmpty()) toast(m); });
        }

        @JavascriptInterface public void termux(String id, String kind, String target, String content) {
            runOnUiThread(() -> termux.request(id, kind, target, content));
        }

        @JavascriptInterface public void exit() { runOnUiThread(MainActivity.this::finish); }
    }

    private File modelDir() {
        File d = new File(getFilesDir(), "models");
        d.mkdirs();
        return d;
    }

    private File modelFile(String name) {
        return name.matches("[A-Za-z0-9._-]+\\.litertlm") ? new File(modelDir(), name) : null;
    }

    private void modelStatus(String message, boolean done) {
        js("window.__model(" + JSONObject.quote(message) + "," + done + ")");
    }

    private void importModel(Uri uri) {
        pool.execute(() -> {
            File part = null;
            try {
                String name = "";
                long size = -1;
                try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        name = c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME));
                        size = c.getLong(c.getColumnIndexOrThrow(OpenableColumns.SIZE));
                    }
                }
                File target = modelFile(name.replaceAll("[^A-Za-z0-9._-]", "_"));
                if (target == null) throw new IOException("Choose a file ending in .litertlm");
                if (size > getFilesDir().getUsableSpace()) throw new IOException("Not enough free space");
                part = new File(target.getPath() + ".part");
                try (InputStream in = getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(part)) {
                    byte[] buf = new byte[1 << 20];
                    long done = 0, shown = 0;
                    for (int n; (n = in.read(buf)) != -1; ) {
                        o.write(buf, 0, n);
                        done += n;
                        if (done - shown > 25_000_000) { shown = done; modelStatus("Importing " + (done >> 20) + " MB. Keep the app open.", false); }
                    }
                }
                llm.unload();
                if (!part.renameTo(target)) throw new IOException("Could not save the model");
                modelStatus("Imported " + target.getName(), true);
            } catch (Exception e) {
                if (part != null) part.delete();
                modelStatus("Import failed: " + e.getMessage(), true);
            }
        });
    }

    private void toastLater(String m) { runOnUiThread(() -> toast(m)); }

    private void voiceEvent(String type, String data) {
        js("window.__vc(" + JSONObject.quote(type) + "," + JSONObject.quote(data) + ")");
    }

    private void endRecognizer() {
        listenSession++;
        if (recognizer != null) { recognizer.destroy(); recognizer = null; }
    }

    private void stopVoice() {
        pendingLang = null;
        endRecognizer();
        lastUtterance = "";
        tts.stop();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void startListening(String lang) {
        stopVoice();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingLang = lang;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            voiceEvent("error", "This phone has no speech recognition service.");
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final int session = listenSession;
        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            private String first(Bundle b) {
                ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                return r == null || r.isEmpty() ? "" : r.get(0);
            }
            @Override public void onReadyForSpeech(Bundle p) { if (session == listenSession) voiceEvent("listening", ""); }
            @Override public void onPartialResults(Bundle b) { if (session == listenSession) voiceEvent("partial", first(b)); }
            @Override public void onResults(Bundle b) {
                if (session != listenSession) return;
                String text = first(b);
                voiceEvent(text.isEmpty() ? "silence" : "result", text);
            }
            @Override public void onError(int code) {
                if (session != listenSession) return;
                if (code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) voiceEvent("silence", "");
                else voiceEvent("error", "Speech recognition stopped (code " + code + "). Tap the circle to try again.");
            }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float v) { }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onEvent(int t, Bundle b) { }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        if (!lang.isEmpty()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        recognizer.startListening(i);
    }

    @Override public void onRequestPermissionsResult(int req, String[] permissions, int[] results) {
        if (req != MIC || pendingLang == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startListening(pendingLang);
        else voiceEvent("error", "Microphone permission is off. Allow it in Android Settings for Athena AI.");
    }

    // Never keep the microphone open after the app leaves the screen.
    @Override protected void onStop() {
        super.onStop();
        stopVoice();
        voiceEvent("paused", "");
    }

    private JSONObject colors(int... ids) throws org.json.JSONException {
        String[] names = {"bg", "side", "soft", "text", "muted", "line", "accent", "on"};
        JSONObject o = new JSONObject();
        for (int i = 0; i < names.length; i++) o.put(names[i], String.format("#%06x", getColor(ids[i]) & 0xffffff));
        return o;
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        js("window.__theme()");
    }

    private void toast(String m) { Toast.makeText(this, m, Toast.LENGTH_SHORT).show(); }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        boolean ok = res == RESULT_OK && data != null;
        if (req == PICK && fileCallback != null) {
            Uri[] out = null;
            if (ok && data.getClipData() != null) {
                out = new Uri[data.getClipData().getItemCount()];
                for (int i = 0; i < out.length; i++) out[i] = data.getClipData().getItemAt(i).getUri();
            } else if (ok && data.getData() != null) out = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(out);
            fileCallback = null;
        } else if (req == SAVE && ok && data.getData() != null && pendingSave != null) {
            try (OutputStream o = getContentResolver().openOutputStream(data.getData())) {
                o.write(pendingSave.getBytes(StandardCharsets.UTF_8));
                toast("Saved");
            } catch (Exception e) { toast("Could not save"); }
            pendingSave = null;
        } else if (req == MODEL && ok && data.getData() != null) {
            importModel(data.getData());
        } else if (req == VOICE && ok) {
            ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) js("window.__voice(" + JSONObject.quote(r.get(0)) + ")");
        }
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() { js("window.__back()"); }

    @Override protected void onDestroy() {
        stopVoice();
        termux.close();
        llm.close();
        tts.shutdown();
        pool.shutdownNow();
        web.destroy();
        web = null;
        super.onDestroy();
    }
}
