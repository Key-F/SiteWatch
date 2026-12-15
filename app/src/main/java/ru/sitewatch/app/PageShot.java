package ru.sitewatch.app;

import android.annotation.SuppressLint;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ServiceWorkerController;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A single, anonymous browser visit, separate from the HTTP availability measurement. */
final class PageShot extends WebViewClient {
    // 400 × 800 CSS pixels at 2x. Keep the JPEG small enough for a SQLite cursor window.
    private static final int WIDTH = 800, HEIGHT = 1600;
    private static final long TIMEOUT_MS = 25_000;
    private static final String CHECK = "(function(){"
            + "var p=0,b=0,a=document.images;"
            + "for(var i=0;i<a.length;i++){var m=a[i],r=m.getBoundingClientRect();"
            + "if(r.bottom<=0||r.right<=0||r.top>=innerHeight||r.left>=innerWidth)continue;"
            + "if(!m.complete)p++;else if(!m.naturalWidth&&m.currentSrc)b++;}"
            + "return [document.readyState==='complete',p,b,"
            + "!document.fonts||document.fonts.status==='loaded',"
            + "performance.getEntriesByType('resource').length,"
            + "!!document.body&&(document.readyState!=='loading'||"
            + "document.body.getBoundingClientRect().height>0)];})()";

    static final class Result {
        final byte[] jpeg;
        final String note;
        Result(byte[] jpeg, String note) { this.jpeg = jpeg; this.note = note; }
    }

    private final String url;
    private final Probe.Opener opener;
    private volatile boolean documentFetched;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final CountDownLatch done = new CountDownLatch(1);
    private WebView web;
    private Presentation window;
    private VirtualDisplay display;
    private ImageReader sink;
    private int generation;
    private volatile boolean closed, partial;
    private boolean capturing;
    private long settledSince;
    private int requests = -1;
    private String failure;
    private String caption;
    private Bitmap frame;
    private int tries;

    private PageShot(String url, Probe.Opener opener) {
        this.url = url;
        this.opener = opener;
    }

    /** Called on a worker. The UI thread owns the WebView, the worker encodes the finished bitmap. */
    static Result render(Context context, String finalUrl, Probe.Opener opener) {
        if (Looper.myLooper() == Looper.getMainLooper() || Thread.currentThread().isInterrupted())
            return new Result(null, "Снимок отменён");
        String url;
        try { url = Probe.normalize(finalUrl); }
        catch (IllegalArgumentException ex) { return new Result(null, "Не удалось открыть адрес"); }

        PageShot shot = new PageShot(url, opener);
        shot.ui.post(() -> shot.open(context.getApplicationContext()));
        try {
            if (!shot.done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                return new Result(null, "WebView не успел загрузить страницу за 25 секунд");
            if (shot.frame == null) return new Result(null, shot.failure);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (int quality : new int[]{91, 80, 65}) {
                    out.reset();
                    if (shot.frame.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() < 900_000)
                        return new Result(out.toByteArray(), shot.caption);
                }
                return new Result(null, "Не удалось сохранить снимок");
            } finally { shot.frame.recycle(); }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return new Result(null, "Снимок отменён");
        } catch (RuntimeException ex) {
            return new Result(null, "Не удалось обработать кадр");
        } finally {
            shot.ui.post(shot::close);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void open(Context context) {
        try {
            try {
                attach(context);
            } catch (RuntimeException unsupported) {
                // Some device builds do not offer app-owned virtual displays.
                releaseViews();
                web = new WebView(context);
                int w = Math.round(400 * context.getResources().getDisplayMetrics().density);
                int h = w * HEIGHT / WIDTH;
                web.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
                web.layout(0, 0, w, h);
            }
            web.setWebViewClient(this);
            web.setVerticalScrollBarEnabled(false);
            web.setHorizontalScrollBarEnabled(false);
            web.setDownloadListener((u, agent, disposition, type, size) -> fail("Вместо страницы получен файл"));
            web.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            CookieManager cookies = CookieManager.getInstance();
            cookies.setAcceptCookie(false);
            cookies.setAcceptThirdPartyCookies(web, false);
            WebSettings settings = web.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setLoadsImagesAutomatically(true);
            settings.setBlockNetworkImage(false);
            settings.setBlockNetworkLoads(false);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            settings.setDomStorageEnabled(false);
            settings.setAllowContentAccess(false);
            settings.setAllowFileAccess(false);
            settings.setGeolocationEnabled(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setMediaPlaybackRequiresUserGesture(true);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            ServiceWorkerController.getInstance().getServiceWorkerWebSettings().setBlockNetworkLoads(true);
            web.loadUrl(url);
        } catch (RuntimeException | LinkageError unavailable) {
            fail("Не удалось запустить Android System WebView");
        }
    }

    /** Render only this app's WebView. No MediaProjection, screen mirroring or overlay. */
    private void attach(Context context) {
        sink = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 3);
        sink.setOnImageAvailableListener(reader -> {
            // Keep the display flowing. PixelCopy reads only the presentation window.
            if (reader != sink) return;
            try (Image ignored = reader.acquireLatestImage()) { }
            catch (IllegalStateException ignored) { }
        }, ui);
        display = context.getSystemService(DisplayManager.class).createVirtualDisplay(
                "SiteWatch", WIDTH, HEIGHT, 320, sink.getSurface(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
        if (display == null) throw new IllegalStateException("Display unavailable");
        window = new Presentation(context, display.getDisplay(),
                android.R.style.Theme_Material_Light_NoActionBar_Fullscreen);
        Window target = window.getWindow();
        target.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        target.setWindowAnimations(0);
        web = new WebView(window.getContext());
        window.setContentView(web, new ViewGroup.LayoutParams(-1, -1));
        window.show();
        target.setLayout(WIDTH, HEIGHT);
    }

    private boolean allowed(String candidate) {
        try {
            Uri end = Uri.parse(Probe.normalize(candidate));
            Uri start = Uri.parse(url);
            return start.getScheme().equals(end.getScheme()) && start.getAuthority().equals(end.getAuthority());
        } catch (IllegalArgumentException ex) { return false; }
    }

    // Executed on WebView's I/O threads. Returning null for a network request
    // would allow Chromium to retry the URL on its own default connection.
    @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        String scheme = request.getUrl().getScheme();
        if ("data".equals(scheme) || "about".equals(scheme) || "blob".equals(scheme)) return null;
        boolean main = request.isForMainFrame();
        if (main) documentFetched = false;
        try {
            if (closed || (main && !allowed(request.getUrl().toString()))
                    || ("http".equals(scheme) && url.startsWith("https:"))) throw new IOException();
            WebResourceResponse response = BrowserRequests.fetch(request, opener);
            if (response.getStatusCode() >= 400) partial = true;
            else if (main) documentFetched = true;
            return response;
        } catch (IOException | RuntimeException unavailable) {
            partial = true;
            return new WebResourceResponse("text/plain", "UTF-8", 502, "Unavailable", null,
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        Uri to = request.getUrl();
        if (request.isForMainFrame()) {
            if (allowed(to.toString())) return false;
            fail("WebView попытался перейти на другой сайт");
            return true;
        }
        String scheme = to.getScheme();
        return !("https".equals(scheme) || "http".equals(scheme) || "about".equals(scheme)
                || "data".equals(scheme) || "blob".equals(scheme));
    }

    @Override public void onPageStarted(WebView view, String next, Bitmap icon) {
        if (closed || view != web) return;
        if (capturing || !allowed(next)) {
            fail("Страница изменилась во время загрузки");
            return;
        }
        generation++;
        requests = -1;
    }

    @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        if (request.isForMainFrame()) fail("WebView не смог загрузить страницу");
        else partial = true;
    }

    @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
        if (request.isForMainFrame()) fail("При открытии в WebView получен HTTP " + error.getStatusCode());
        else partial = true;
    }

    @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
        handler.cancel();
        if (error.getUrl() != null && error.getUrl().equals(view.getUrl())) fail("Ошибка сертификата в WebView");
        else partial = true;
    }

    @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
        fail("WebView прервал отрисовку");
        return true;
    }

    @Override public void onPageFinished(WebView view, String loaded) {
        if (closed || view != web || capturing || !loaded.equals(view.getUrl())) return;
        if (!allowed(loaded)) { fail("WebView открыл другой адрес"); return; }
        int page = ++generation;
        long started = SystemClock.elapsedRealtime();
        settledSince = started;
        ui.postDelayed(() -> poll(page, started), 250);
    }

    @Override public void onPageCommitVisible(WebView view, String loaded) {
        // A slow analytics script or image can hold up the load event. Only consider
        // an already committed document, and mark this fallback as potentially partial.
        if (closed || view != web || capturing || !allowed(loaded)) return;
        int page = generation;
        ui.postDelayed(() -> {
            if (closed || page != generation || capturing) return;
            partial = true;
            settledSince = SystemClock.elapsedRealtime();
            poll(page, settledSince);
        }, 9500);
    }

    private void poll(int page, long started) {
        if (closed || page != generation || capturing) return;
        try {
            web.evaluateJavascript(CHECK, json -> {
                if (closed || page != generation || capturing) return;
                long now = SystemClock.elapsedRealtime();
                boolean settled = false;
                boolean missing = true;
                boolean readable = false;
                try {
                    JSONArray state = new JSONArray(json);
                    if (requests != state.getInt(4)) {
                        requests = state.getInt(4);
                        settledSince = now;
                    }
                    missing = state.getInt(2) > 0;
                    readable = state.getBoolean(5);
                    settled = state.getBoolean(0) && state.getInt(1) == 0 && state.getBoolean(3)
                            && now - settledSince >= 750;
                } catch (JSONException | RuntimeException ignored) { }
                if (!settled && now - started < 4500) {
                    ui.postDelayed(() -> poll(page, started), 250);
                    return;
                }
                if (!readable) {
                    if (web.getProgress() < 100) return; // still waiting for onPageFinished
                    fail("Не удалось подтвердить загрузку документа в WebView");
                    return;
                }
                partial |= missing || !settled;
                capturing = true;
                waitForPaint();
            });
        } catch (RuntimeException unavailable) {
            fail("Не удалось проверить готовность страницы");
        }
    }

    private void waitForPaint() {
        // onPageFinished can precede the compositor's first frame.
        Runnable draw = this::capture;
        ui.postDelayed(draw, 1200);
        try {
            web.postVisualStateCallback(1, new WebView.VisualStateCallback() {
                @Override public void onComplete(long id) {
                    if (closed || tries != 0) return;
                    ui.removeCallbacks(draw);
                    ui.postDelayed(draw, 120);
                }
            });
        } catch (RuntimeException ignored) { }
    }

    private void capture() {
        if (closed) return;
        tries++;
        Bitmap target = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        if (window != null && window.isShowing() && web.isHardwareAccelerated()) {
            try {
                PixelCopy.request(window.getWindow(), target, result -> {
                    if (closed) { target.recycle(); return; }
                    if (result == PixelCopy.SUCCESS && varied(target)) finish(target);
                    else softwareDraw(target);
                }, ui);
                return;
            } catch (RuntimeException ignored) { }
        }
        softwareDraw(target);
    }

    private void softwareDraw(Bitmap target) {
        try {
            if (web.getWidth() > 0 && web.getHeight() > 0) {
                Canvas canvas = new Canvas(target);
                canvas.drawColor(Color.WHITE);
                canvas.scale((float) WIDTH / web.getWidth(), (float) HEIGHT / web.getHeight());
                web.draw(canvas);
                if (varied(target)) { finish(target); return; }
            }
        } catch (RuntimeException ignored) { }
        target.recycle();
        if (tries < 3) ui.postDelayed(this::capture, 400);
        else fail("WebView вернул пустой кадр");
    }

    // Sample strips in the interior, excluding status bars and window edges.
    private static boolean varied(Bitmap frame) {
        int[] row = new int[WIDTH];
        int first = frame.getPixel(12, 72);
        int different = 0;
        for (int y = 72; y < HEIGHT - 72; y += 12) {
            frame.getPixels(row, 0, WIDTH, 0, y, WIDTH, 1);
            for (int x = 12; x < WIDTH - 12; x += 2)
                if (row[x] != first && ++different >= 30) return true;
        }
        return false;
    }

    private void finish(Bitmap bitmap) {
        String actual = web.getUrl();
        if (!documentFetched || !allowed(actual)) {
            bitmap.recycle();
            fail("Не удалось подтвердить адрес снимка");
            return;
        }
        String time = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss XXX", Locale.ROOT));
        caption = "Снимок WebView · " + time + ". Страница открыта отдельно от HTTP-проверки."
                + (url.equals(actual) ? "" : " Адрес снимка — " + actual)
                + (partial ? " Часть ресурсов могла не загрузиться." : "");
        frame = bitmap;
        close();
        done.countDown();
    }

    private void fail(String reason) {
        if (closed) return;
        failure = reason;
        // Don't destroy the WebView inside one of its own callbacks.
        closed = true;
        ui.post(this::releaseViews);
        done.countDown();
    }

    private void close() {
        closed = true;
        ui.removeCallbacksAndMessages(null);
        releaseViews();
    }

    private void releaseViews() {
        WebView view = web;
        web = null;
        if (view != null) {
            try {
                if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
                view.destroy();
            } catch (RuntimeException ignored) { }
        }
        if (window != null) {
            try { window.dismiss(); } catch (RuntimeException ignored) { }
            window = null;
        }
        if (display != null) {
            try { display.release(); } catch (RuntimeException ignored) { }
            display = null;
        }
        if (sink != null) {
            try { sink.close(); } catch (RuntimeException ignored) { }
            sink = null;
        }
    }
}
