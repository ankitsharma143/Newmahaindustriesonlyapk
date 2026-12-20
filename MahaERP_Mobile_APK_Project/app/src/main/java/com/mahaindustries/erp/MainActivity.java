package com.mahaindustries.erp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    // === CONFIG: Your Google Drive Apps Script Web App ===
    private static final String DRIVE_SCRIPT_URL = "https://script.google.com/macros/s/AKfycbxFNBrRT5Vu-5J1R1bgZMEpe9gAgAI6Xy25KaW4W18az_rMZycZEwTfkBlflwURArgsNg/exec";
    private static final String DRIVE_TOKEN      = "MahaERP2026";
    private static final String APP_URL          = "https://appassets.androidplatform.net/app/index.html";
    private static final int REQ_MIC_FOR_STT     = 102;

    private WebView webView;
    private File appDir;
    private File cachedHtml;
    private ValueCallback<Uri[]> filePathCallback;

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private String ttsStatus = "initializing";
    private String pendingSttLang = null;

    private final ActivityResultLauncher<Intent> sttLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            String spoken = "";
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                ArrayList<String> matches = result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty()) spoken = matches.get(0);
            }
            final String safe = spoken.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").trim();
            if (webView != null) {
                webView.post(() -> {
                    if (!safe.isEmpty()) {
                        webView.evaluateJavascript("window.mahaAiSttResult && window.mahaAiSttResult('" + safe + "')", null);
                    } else {
                        webView.evaluateJavascript("window.mahaAiSttError && window.mahaAiSttError('Koi aawaz sunai nahi di')", null);
                    }
                });
            }
        });

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                Intent data = result.getData();
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    results = new Uri[]{ data.getData() };
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        appDir = new File(getFilesDir(), "maha_erp");
        if (!appDir.exists()) appDir.mkdirs();
        cachedHtml = new File(appDir, "index.html");
        ensureFallbackHtml();

        // Native Android Text-to-Speech (Hindi + English)
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int res = tts.setLanguage(new Locale("hi", "IN"));
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                ttsReady = true;
                ttsStatus = "ready";
            } else {
                ttsStatus = "error";
            }
        });

        // Ask Mic & Camera permissions upfront on first launch
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            || ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                new String[]{ Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA }, 101);
        }

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        // Expose Native Bridges: Voice (TTS + STT) & Direct File Downloads
        webView.addJavascriptInterface(new AndroidTTSBridge(), "AndroidTTS");
        webView.addJavascriptInterface(new AndroidSTTBridge(), "AndroidSTT");
        webView.addJavascriptInterface(new AndroidDownloadBridge(), "AndroidDownloader");

        // Handle blob: and data: downloads from <a download> automatically
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            String fname = URLUtil.guessFileName(url, contentDisposition, mimeType);
            if (url != null && url.startsWith("data:")) {
                int comma = url.indexOf(',');
                if (comma > 0) {
                    String b64 = url.substring(comma + 1);
                    new AndroidDownloadBridge().saveBase64(b64, fname, mimeType);
                }
            } else if (url != null && url.startsWith("blob:")) {
                String safeFname = fname.replace("'", "");
                String safeMime = (mimeType != null ? mimeType : "application/octet-stream").replace("'", "");
                String js = "(function(){fetch('" + url + "').then(function(r){return r.blob();}).then(function(b){"
                    + "var fr=new FileReader();fr.onloadend=function(){var res=String(fr.result||'');var i=res.indexOf(',');"
                    + "if(i>0&&window.AndroidDownloader)window.AndroidDownloader.saveBase64(res.slice(i+1),'"
                    + safeFname + "','" + safeMime + "');};fr.readAsDataURL(b);});})();";
                webView.evaluateJavascript(js, null);
            }
        });

        WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
            .addPathHandler("/app/", new WebViewAssetLoader.InternalStoragePathHandler(this, appDir))
            .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                String url = req.getUrl().toString();
                if (url.startsWith("https://wa.me/") || url.startsWith("tel:") || url.startsWith("mailto:") || url.startsWith("upi://")) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    fileChooserLauncher.launch(params.createIntent());
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.loadUrl(APP_URL);
        checkDriveUpdateInBackground();
    }

    private void launchNativeSpeechRecognizer(String lang) {
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, (lang != null && !lang.isEmpty()) ? lang : "hi-IN");
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Maha AI sun rahi hai... Boliye");
            sttLauncher.launch(intent);
        } catch (Exception e) {
            if (webView != null) {
                webView.evaluateJavascript("window.mahaAiSttError && window.mahaAiSttError('Google Voice Typing install/enable karein')", null);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_FOR_STT) {
            String lang = pendingSttLang;
            pendingSttLang = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchNativeSpeechRecognizer(lang);
            } else if (webView != null) {
                webView.evaluateJavascript("window.mahaAiSttError && window.mahaAiSttError('Microphone permission Allow karein')", null);
            }
        }
    }

    private class AndroidTTSBridge {
        @JavascriptInterface
        public String getStatus() { return ttsStatus; }

        @JavascriptInterface
        public void speak(String text, String lang) {
            if (tts == null || !ttsReady || text == null) return;
            runOnUiThread(() -> {
                int res = (lang != null && lang.toLowerCase().startsWith("en"))
                    ? tts.setLanguage(new Locale("en", "IN"))
                    : tts.setLanguage(new Locale("hi", "IN"));
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "maha_tts_" + System.currentTimeMillis());
            });
        }

        @JavascriptInterface
        public void speakWithConfig(String text, String lang, float pitch, float rate, String voice) {
            if (tts == null || !ttsReady || text == null) return;
            runOnUiThread(() -> {
                tts.setPitch(pitch > 0 ? pitch : 1.0f);
                tts.setSpeechRate(rate > 0 ? rate : 1.0f);
                speak(text, lang);
            });
        }

        @JavascriptInterface
        public void stop() {
            if (tts != null) runOnUiThread(() -> tts.stop());
        }
    }

    private class AndroidSTTBridge {
        @JavascriptInterface
        public void listen(String lang) {
            runOnUiThread(() -> {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingSttLang = lang;
                    ActivityCompat.requestPermissions(MainActivity.this, new String[]{ Manifest.permission.RECORD_AUDIO }, REQ_MIC_FOR_STT);
                    return;
                }
                launchNativeSpeechRecognizer(lang);
            });
        }
    }

    private class AndroidDownloadBridge {
        @JavascriptInterface
        public void saveBase64(String b64, String fileName, String mimeType) {
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                String safeName = (fileName != null && !fileName.isEmpty()) ? fileName : "MahaERP_File.pdf";
                String mime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Downloads.MIME_TYPE, mime);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri != null) {
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os != null) os.write(bytes);
                        }
                    }
                } else {
                    File out = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), safeName);
                    try (FileOutputStream fos = new FileOutputStream(out)) { fos.write(bytes); }
                }
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Downloads mein save ho gaya: " + safeName, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Download fail: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }

        @JavascriptInterface
        public void openBase64Pdf(String b64, String fileName) {
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                String safeName = (fileName != null && !fileName.isEmpty()) ? fileName : "MahaERP_Doc.pdf";
                File f = new File(getCacheDir(), safeName);
                try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
                Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", f);
                Intent viewIntent = new Intent(Intent.ACTION_VIEW);
                viewIntent.setDataAndType(uri, "application/pdf");
                viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NO_HISTORY);
                startActivity(Intent.createChooser(viewIntent, "PDF kholein"));
            } catch (Exception e) {
                saveBase64(b64, fileName, "application/pdf");
            }
        }
    }

    private void ensureFallbackHtml() {
        if (cachedHtml.exists() && cachedHtml.length() > 50000) return;
        try (InputStream in = getAssets().open("index.html");
             FileOutputStream out = new FileOutputStream(cachedHtml)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception ignored) {}
    }

    private String httpGetFollowRedirects(String urlStr) throws Exception {
        String current = urlStr;
        for (int i = 0; i < 6; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(45000);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new Exception("Empty redirect");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new Exception("HTTP " + code);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[16384];
                int n;
                while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
            } finally {
                conn.disconnect();
            }
            return sb.toString();
        }
        throw new Exception("Too many redirects");
    }

    private void checkDriveUpdateInBackground() {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                String tok = URLEncoder.encode(DRIVE_TOKEN, "UTF-8");
                String metaUrl = DRIVE_SCRIPT_URL + "?action=mobile_meta&token=" + tok + "&_t=" + System.currentTimeMillis();
                JSONObject meta = new JSONObject(httpGetFollowRedirects(metaUrl));
                if (!meta.optBoolean("ok", false)) return;

                String remoteVer = meta.optString("version", "");
                if (remoteVer.isEmpty()) return;

                SharedPreferences prefs = getSharedPreferences("maha_erp_upd", MODE_PRIVATE);
                String localVer = prefs.getString("app_ver", "0");
                if (remoteVer.equals(localVer)) return;

                String htmlUrl = DRIVE_SCRIPT_URL + "?action=mobile_html&token=" + tok + "&_t=" + System.currentTimeMillis();
                String newHtml = httpGetFollowRedirects(htmlUrl);
                String lower = newHtml.toLowerCase();
                if (newHtml.length() < 50000 || !lower.contains("<html") || !lower.contains("</html>")) return;

                File tmp = new File(appDir, "index.html.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(newHtml.getBytes(StandardCharsets.UTF_8));
                }
                if (tmp.renameTo(cachedHtml)) {
                    prefs.edit().putString("app_ver", remoteVer).apply();
                    runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Maha ERP Update")
                        .setMessage("Google Drive se naya ERP update download ho gaya hai! Abhi reload karein?")
                        .setPositiveButton("Abhi Reload Karein", (d, w) -> webView.reload())
                        .setNegativeButton("Baad Mein", null)
                        .show());
                }
            } catch (Exception ignored) {}
        });
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
