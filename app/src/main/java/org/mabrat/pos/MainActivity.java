package org.mabrat.pos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Wraps the offline agent app (assets/index.html) in a WebView.
 * - Serves the page from https://appassets.androidplatform.net so IndexedDB works reliably.
 * - AndroidBridge.print()    -> Android print system (choose RawBT -> built-in printer).
 * - AndroidBridge.saveFile() -> writes backups to Download/Mabrat.
 * - File inputs (photos, backup import) open the system picker.
 * - AndroidBridge.scan()       -> camera barcode scanner; result goes to window.onScan(code).
 * - AndroidBridge.saveBinary() -> writes PDFs (sticker sheets) to Download/Mabrat and opens them.
 */
public class MainActivity extends Activity {

    private static final String START_URL = "https://appassets.androidplatform.net/assets/index.html";
    private static final int FILE_REQ = 1001;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        s.setJavaScriptCanOpenWindowsAutomatically(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    Intent i = params.createIntent();
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(i, FILE_REQ);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "تعذر فتح الملفات", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
        }

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START_URL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == IntentIntegrator.REQUEST_CODE) {
            IntentResult r = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
            if (r != null && r.getContents() != null) {
                web.evaluateJavascript("window.onScan&&window.onScan(" + JSONObject.quote(r.getContents()) + ")", null);
            }
            return;
        }
        if (requestCode == FILE_REQ && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            fileCallback = null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }

    @Override
    protected void onPause() { super.onPause(); web.onPause(); }

    @Override
    protected void onResume() { super.onResume(); web.onResume(); }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript(
                "(function(){try{if(typeof sheets!=='undefined'&&sheets.length){closeSheet();return 1}}catch(e){}return 0})()",
                value -> {
                    if (!"1".equals(value)) {
                        new AlertDialog.Builder(this)
                                .setMessage("الخروج من البرنامج؟")
                                .setPositiveButton("نعم", (d, w) -> finish())
                                .setNegativeButton("لا", null)
                                .show();
                    }
                });
    }

    private void doPrint() {
        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
        PrintDocumentAdapter adapter = web.createPrintDocumentAdapter("Mabrat_receipt");
        PrintAttributes.MediaSize roll58 =
                new PrintAttributes.MediaSize("ROLL_58", "Roll 58mm", 2283, 11693);
        PrintAttributes attrs = new PrintAttributes.Builder()
                .setMediaSize(roll58)
                .setColorMode(PrintAttributes.COLOR_MODE_MONOCHROME)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .build();
        pm.print("وصل مبرات التضامن", adapter, attrs);
    }

    private void doScan() {
        IntentIntegrator it = new IntentIntegrator(this);
        it.setPrompt("وجّه الكاميرا على باركود الصندوق");
        it.setBeepEnabled(true);
        it.setOrientationLocked(false);
        it.initiateScan();
    }

    private Uri lastUri;

    private String writeDownload(String name, String content) throws Exception {
        return writeBytes(name, content.getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private String writeBytes(String name, byte[] data, String mime) throws Exception {
        lastUri = null;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Mabrat");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("insert failed");
            try (OutputStream o = getContentResolver().openOutputStream(uri)) {
                if (o == null) throw new Exception("open failed");
                o.write(data);
            }
            lastUri = uri;
            return "Download/Mabrat/" + name;
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "Mabrat");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(data); }
            return f.getAbsolutePath();
        }
    }

    private class Bridge {
        @JavascriptInterface
        public boolean isApp() { return true; }

        @JavascriptInterface
        public void print() { runOnUiThread(MainActivity.this::doPrint); }

        @JavascriptInterface
        public void scan() { runOnUiThread(MainActivity.this::doScan); }

        @JavascriptInterface
        public String saveBinary(String name, String base64, String mime) {
            try {
                String path = writeBytes(name, Base64.decode(base64, Base64.DEFAULT), mime);
                final Uri u = lastUri;
                if (u != null) runOnUiThread(() -> {
                    try {
                        Intent v = new Intent(Intent.ACTION_VIEW);
                        v.setDataAndType(u, mime);
                        v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(v, "فتح الملف"));
                    } catch (Exception ignored) { }
                });
                return path;
            } catch (Exception e) {
                return "ERROR: " + e.getMessage();
            }
        }

        @JavascriptInterface
        public String saveFile(String name, String content) {
            try {
                return writeDownload(name, content);
            } catch (Exception e) {
                return "ERROR: " + e.getMessage();
            }
        }
    }
}
