package ru.sitewatch.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Exercises the installed WebView in the instrumentation process, without launching an Activity. */
@RunWith(AndroidJUnit4.class)
public class PageShotTest {
    private final Context app = InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getApplicationContext();

    @Test public void capturesStylesImageAndDelayedScript() throws Exception {
        try (Fixture site = new Fixture()) {
            PageShot.Result shot = PageShot.render(app, site.url("/page"), java.net.URL::openConnection);
            assertNotNull(shot.note, shot.jpeg);
            assertTrue("Expected a JPEG", shot.jpeg.length > 2
                    && (shot.jpeg[0] & 255) == 255 && (shot.jpeg[1] & 255) == 216);
            Bitmap frame = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.length);
            assertNotNull("JPEG could not be decoded", frame);
            try {
                checkStripe(frame, 1, Color.RED, "external CSS");
                checkStripe(frame, 3, Color.GREEN, "external PNG");
                checkStripe(frame, 5, Color.BLUE, "delayed external JavaScript");
            } finally {
                frame.recycle();
            }
        }
    }

    @Test public void doesNotSaveAnHttpErrorPage() throws Exception {
        try (Fixture site = new Fixture()) {
            PageShot.Result shot = PageShot.render(app, site.url("/error"), java.net.URL::openConnection);
            assertNull("HTTP 503 must not be used as evidence of success", shot.jpeg);
            assertNotNull(shot.note);
            assertFalse(shot.note.trim().isEmpty());
        }
    }

    @Test public void neverFallsBackToDefaultNetworkWhenOpenerFails() throws Exception {
        try (Fixture site = new Fixture()) {
            PageShot.Result shot = PageShot.render(app, site.url("/page"), url -> {
                throw new IOException("Cellular lost");
            });
            assertNull("The default network can still reach this page", shot.jpeg);
        }
    }

    // Measure well inside each stripe and tolerate JPEG quantization.
    private static void checkStripe(Bitmap frame, int sixths, int expected, String label) {
        for (int i = 1; i <= 3; i++) {
            int pixel = frame.getPixel(frame.getWidth() * sixths / 6, frame.getHeight() * i / 4);
            assertTrue(label + " got #" + Integer.toHexString(pixel),
                    Math.abs(Color.red(expected) - Color.red(pixel)) < 30
                    && Math.abs(Color.green(expected) - Color.green(pixel)) < 30
                    && Math.abs(Color.blue(expected) - Color.blue(pixel)) < 30);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private static final String PAGE = "<!doctype html><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<link rel=stylesheet href='/style.css'><body>"
                + "<div id=left></div><img src='/green.png'><div id=right></div>"
                + "<script src='/paint.js'></script></body>";
        private static final String CSS = "body{margin:0;display:flex}"
                + "body>*{width:33.333vw;height:100vh}#left{background:#f00}";
        private static final String JS = "window.addEventListener('load',function(){"
                + "setTimeout(function(){document.getElementById('right').style.background='#00f'},150)})";
        // A visibly nonblank body tests HTTP error handling independently of blank-frame rejection.
        private static final String ERROR = "<!doctype html><body style='background:black;color:white'>"
                + "<h1 style='background:red;height:45vh'>503 Service unavailable</h1></body>";

        private final ServerSocket server;
        private final Thread listener;
        // Chromium may preconnect a spare socket while sending requests on the other ones.
        private final ExecutorService workers = Executors.newFixedThreadPool(6);
        private final byte[] png;

        Fixture() throws IOException {
            Bitmap green = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            try {
                green.eraseColor(Color.GREEN);
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                assertTrue(green.compress(Bitmap.CompressFormat.PNG, 100, data));
                png = data.toByteArray();
            } finally {
                green.recycle();
            }
            server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            listener = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        workers.execute(() -> serve(socket));
                    } catch (IOException stopped) {
                        break;
                    }
                }
            }, "page-shot-fixture");
            listener.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getLocalPort() + path;
        }

        private void serve(Socket client) {
            try (Socket socket = client) {
                socket.setSoTimeout(2000);
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII));
                String first = in.readLine();
                if (first == null || !first.startsWith("GET ")) return;
                for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) { }
                String status = "200 OK";
                String type = "text/html";
                byte[] body;
                switch (first.split(" ", 3)[1]) {
                    case "/page": body = PAGE.getBytes(StandardCharsets.UTF_8); break;
                    case "/style.css": type = "text/css"; body = CSS.getBytes(StandardCharsets.UTF_8); break;
                    case "/paint.js": type = "application/javascript"; body = JS.getBytes(StandardCharsets.UTF_8); break;
                    case "/green.png": type = "image/png"; body = png; break;
                    case "/error":
                        status = "503 Service Unavailable"; body = ERROR.getBytes(StandardCharsets.UTF_8); break;
                    default: status = "204 No Content"; body = new byte[0];
                }
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type
                        + "\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: "
                        + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
            } catch (IOException ignored) {
                // WebView may close speculative connections or abort a rejected error response.
            }
        }

        @Override public void close() throws Exception {
            server.close();
            listener.join(2000);
            workers.shutdown();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
