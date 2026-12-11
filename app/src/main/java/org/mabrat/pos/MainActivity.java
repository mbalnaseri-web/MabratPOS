package org.mabrat.pos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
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
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.reflect.Method;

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
 * - AndroidBridge.printDirect(html) -> renders the receipt in a hidden WebView and prints it on the
 *   built-in printer of Urovo POS devices (android.device.PrinterManager, called by reflection).
 *   If that printer is not there, it falls back to print().
 * - AndroidBridge.print()    -> Android print system (e.g. RawBT).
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
    private WebViewAssetLoader loader;

    // hidden WebView used to render receipts for the built-in printer
    private static final int PRINT_CSS_W = 192;   // CSS px; captured at 384 dots (58mm head)
    private static final int PRINT_DOTS = 384;
    private static final int TAIL_DOTS = 136;     // ~17mm of blank paper after the receipt
    private WebView pw;
    private boolean pwReady = false;
    private String pendingHtml = null;
    private volatile boolean printing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WebView.enableSlowWholeDocumentDraw();
        FrameLayout root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        loader = new WebViewAssetLoader.Builder()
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

    /* ---------- direct printing (Urovo built-in printer) ---------- */
    private void setupPrintView(String css) {
        if (pw != null) return;
        pw = new WebView(this);
        WebSettings ps = pw.getSettings();
        ps.setJavaScriptEnabled(true);
        ps.setTextZoom(100);
        pw.setBackgroundColor(Color.WHITE);
        pw.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pwReady = true;
                if (pendingHtml != null) {
                    String h = pendingHtml;
                    pendingHtml = null;
                    renderForPrint(h);
                }
            }
        });
        pw.addJavascriptInterface(new PrintCb(), "PB");
        float d = getResources().getDisplayMetrics().density;
        FrameLayout root = (FrameLayout) web.getParent();
        // sits behind the app's WebView, so it is rendered but never seen
        root.addView(pw, 0, new FrameLayout.LayoutParams((int) (PRINT_CSS_W * d), (int) (600 * d)));
        String shell = "<!DOCTYPE html><html dir=\"rtl\" lang=\"ar\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=" + PRINT_CSS_W + "\"><style>" + css
                + "\nhtml,body{margin:0;padding:0;background:#fff}"
                + "#print{display:block!important;width:" + PRINT_CSS_W + "px!important;margin:0!important;padding:2px 0 4px!important;-webkit-text-stroke:.22px #000}"
                // thermal heads print only black: no grey text or borders, slightly thicker strokes
                + "#print,#print *{color:#000!important;border-color:#000!important}"
                + "</style></head><body><div id=\"print\"></div><script>"
                + "function render(h){var p=document.getElementById('print');p.innerHTML=h;"
                + "var im=[].slice.call(p.querySelectorAll('img'));"
                + "Promise.all(im.map(function(i){return i.complete?1:new Promise(function(r){i.onload=i.onerror=r})}))"
                + ".then(function(){return document.fonts.ready}).then(function(){setTimeout(function(){PB.ready(Math.ceil(p.getBoundingClientRect().height))},120)})}"
                + "</script></body></html>";
        pw.loadDataWithBaseURL("https://appassets.androidplatform.net/assets/", shell, "text/html", "utf-8", null);
    }

    private void printDirect(String html) {
        if (printing) { toJs("الطابعة مشغولة، انتظر لحظة"); return; }
        printing = true;
        if (pw == null || !pwReady) { pendingHtml = html; return; }
        renderForPrint(html);
    }

    private void renderForPrint(String html) {
        pw.evaluateJavascript("render(" + JSONObject.quote(html) + ")", null);
    }

    private class PrintCb {
        @JavascriptInterface
        public void ready(final int cssHeight) {
            runOnUiThread(() -> {
                float d = getResources().getDisplayMetrics().density;
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pw.getLayoutParams();
                lp.height = Math.max(10, (int) Math.ceil(cssHeight * d) + 2);
                pw.setLayoutParams(lp);
                pw.postDelayed(MainActivity.this::captureAndPrint, 450);
            });
        }
    }

    private void captureAndPrint() {
        Bitmap mono;
        try {
            int w = pw.getWidth(), h = pw.getHeight();
            Bitmap full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(full);
            c.drawColor(Color.WHITE);
            pw.draw(c);
            int contentH = Math.max(1, Math.round(h * (float) PRINT_DOTS / w));
            int outH = contentH + TAIL_DOTS;   // blank tail so the end of the receipt clears the tear bar
            Bitmap sc = Bitmap.createScaledBitmap(full, PRINT_DOTS, contentH, true);
            full.recycle();
            int[] px = new int[PRINT_DOTS * outH];
            java.util.Arrays.fill(px, Color.WHITE);
            sc.getPixels(px, 0, PRINT_DOTS, 0, 0, PRINT_DOTS, contentH);
            sc.recycle();
            for (int i = 0; i < PRINT_DOTS * contentH; i++) {
                int p = px[i];
                int lum = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000;
                px[i] = lum < 190 ? Color.BLACK : Color.WHITE;
            }
            mono = Bitmap.createBitmap(px, PRINT_DOTS, outH, Bitmap.Config.ARGB_8888);
        } catch (Throwable e) {
            printing = false;
            toJs("تعذر تجهيز الوصل للطباعة: " + e.getMessage());
            return;
        }
        final Bitmap b = mono;
        new Thread(() -> {
            String err = printUrovo(b);
            printing = false;
            if ("NO_PRINTER".equals(err)) {
                runOnUiThread(this::doPrint);   // not a Urovo device: use the print dialog
            } else if (err != null) {
                toJs(err);
            }
        }).start();
    }

    /** Prints on Urovo's built-in printer. Returns null when printed, NO_PRINTER, or an Arabic error. */
    private String printUrovo(Bitmap b) {
        Class<?> cls;
        Object pm;
        try {
            cls = Class.forName("android.device.PrinterManager");
            pm = cls.getConstructor().newInstance();
        } catch (Throwable e) {
            return "NO_PRINTER";
        }
        try {
            Method open = cls.getMethod("open"), close = cls.getMethod("close");
            Method setup = cls.getMethod("setupPage", int.class, int.class);
            Method draw = cls.getMethod("drawBitmap", Bitmap.class, int.class, int.class);
            Method page = cls.getMethod("printPage", int.class);
            Object o = open.invoke(pm);
            if (o instanceof Integer && (Integer) o != 0) return "تعذر فتح طابعة الجهاز";
            try {
                try { cls.getMethod("setGrayLevel", int.class).invoke(pm, 2); } catch (Throwable ignored) { }
                int ok = constant(cls, "PRNSTS_OK", 0);
                int busy = constant(cls, "PRNSTS_BUSY", -9999);
                Method status = null;
                try { status = cls.getMethod("getStatus"); } catch (Throwable ignored) { }
                int chunk = 1000;
                for (int y = 0; y < b.getHeight(); y += chunk) {
                    int hh = Math.min(chunk, b.getHeight() - y);
                    Bitmap part = Bitmap.createBitmap(b, 0, y, PRINT_DOTS, hh);
                    // wait for the previous part to finish before sending the next one
                    for (int t = 0; status != null && t < 60; t++) {
                        Object cur = status.invoke(pm);
                        if (!(cur instanceof Integer) || (Integer) cur != busy) break;
                        Thread.sleep(100);
                    }
                    setup.invoke(pm, PRINT_DOTS, -1);
                    draw.invoke(pm, part, 0, 0);
                    int st = ok;
                    for (int tries = 0; tries < 30; tries++) {
                        Object r = page.invoke(pm, 0);
                        st = r instanceof Integer ? (Integer) r : ok;
                        if (st != busy) break;
                        Thread.sleep(200);
                    }
                    if (st != ok) return statusText(cls, st);
                }
                try { cls.getMethod("paperFeed", int.class).invoke(pm, 20); } catch (Throwable ignored) { }
            } finally {
                close.invoke(pm);
            }
            return null;
        } catch (Throwable e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            return "خطأ بالطابعة: " + c;
        }
    }

    private static int constant(Class<?> cls, String name, int def) {
        try { return cls.getField(name).getInt(null); } catch (Throwable e) { return def; }
    }

    private static String statusText(Class<?> cls, int st) {
        if (st == constant(cls, "PRNSTS_OUT_OF_PAPER", -9999)) return "الطابعة خالصة الورق، بدّل الرول";
        if (st == constant(cls, "PRNSTS_OVER_HEAT", -9999)) return "الطابعة حارة، انتظر شوية وأعد الطباعة";
        if (st == constant(cls, "PRNSTS_UNDER_VOLTAGE", -9999)) return "البطارية واطية، اشحن الجهاز وأعد الطباعة";
        if (st == constant(cls, "PRNSTS_BUSY", -9999)) return "الطابعة مشغولة، أعد الطباعة";
        return "الطابعة رجعت خطأ رقم " + st;
    }

    private void toJs(String msg) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.onPrintResult?onPrintResult(" + JSONObject.quote(msg) + "):alert(" + JSONObject.quote(msg) + ")", null));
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
        public void printSetup(final String css) { runOnUiThread(() -> setupPrintView(css)); }

        @JavascriptInterface
        public void printDirect(final String html) { runOnUiThread(() -> MainActivity.this.printDirect(html)); }

        @JavascriptInterface
        public boolean hasDirectPrinter() {
            try { Class.forName("android.device.PrinterManager"); return true; } catch (Throwable e) { return false; }
        }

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
