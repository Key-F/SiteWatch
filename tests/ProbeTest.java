package ru.sitewatch.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/** Standalone JDK test, all requests go to a loopback server. */
public final class ProbeTest {
    private static void expect(boolean expression, String reason) {
        if (!expression) throw new AssertionError(reason);
    }

    private static void invalid(String url) {
        try {
            Probe.normalize(url);
            throw new AssertionError("Bad URL accepted: " + url);
        } catch (IllegalArgumentException expected) {
            // rejected
        }
    }

    private static void reply(HttpExchange ex, int code, String mime, byte[] body) throws IOException {
        try {
            ex.getResponseHeaders().set("Content-Type", mime);
            ex.sendResponseHeaders(code, body == null ? -1 : body.length);
            if (body != null) ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }

    private static void redirect(HttpExchange ex, String target) throws IOException {
        ex.getResponseHeaders().set("Location", target);
        reply(ex, 302, "text/plain", null);
    }

    public static void main(String[] args) throws Exception {
        expect(Probe.connectionError(new IOException("bind socket: EPERM (Operation not permitted)"))
                .contains("VPN"), "Android denied direct access");
        expect(Probe.connectionError(new IOException("private address data")).equals("Ошибка соединения"),
                "Do not disclose unrecognized exception details");
        expect(Probe.normalize(" EXAMPLE.com:443 ").equals("https://example.com/"), "default HTTPS");
        expect(Probe.normalize("Пример.рф/я?q=1%20a#x")
                .equals("https://xn--e1afmkfd.xn--p1ai/%D1%8F?q=1%20a#x"), "IDN, UTF-8 path");
        expect(Probe.normalize("http://[::1]:8080").equals("http://[::1]:8080/"), "IPv6");
        for (String bad : new String[]{null, "", "https:/", "not a host", "https://?x", "http://:80",
                "ftp://example.com", "https://user:pass@example.com/", "https://user@example.com/",
                "https://ab%40example.org", "host:0", "host:65536", "host:bad", "file:///test",
                "javascript:alert(1)", "https://bad\\name", "https://a\nb"}) invalid(bad);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String otherHost = "http://localhost:" + server.getAddress().getPort();
        String html = "<html><title lang='ru'> Привет  &amp;  мир! </title><body>ok</body></html>";
        byte[] source = html.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write(source);
        }
        server.createContext("/ok", ex -> reply(ex, 200, "text/html; charset=UTF-8", source));
        server.createContext("/switch", ex -> redirect(ex, otherHost + "/query"));
        server.createContext("/gz", ex -> {
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
            reply(ex, 200, "text/html", packed.toByteArray());
        });
        server.createContext("/query", ex -> {
            if (ex.getRequestURI().getQuery() == null) redirect(ex, "?page=1");
            else redirect(ex, "ok");
        });
        server.createContext("/loop", ex -> redirect(ex, "/loop#x"));
        server.createContext("/hops", ex -> redirect(ex, ex.getRequestURI().getPath() + "/x"));
        server.createContext("/auth", ex -> redirect(ex, "http://user:pass@127.0.0.1/test"));
        server.createContext("/bad", ex -> redirect(ex, "file:///test"));
        server.createContext("/meta", ex -> reply(ex, 200, "text/html",
                "<meta charset='windows-1251'><title>Сайт</title>".getBytes("windows-1251")));
        server.createContext("/empty", ex -> reply(ex, 204, "text/plain", null));
        server.createContext("/error", ex -> reply(ex, 503, "text/html", source));
        server.createContext("/text", ex -> reply(ex, 200, "text/plain", new byte[]{97, 98, 99}));
        server.createContext("/large", ex -> reply(ex, 200, "text/html", new byte[512 * 1024 + 30]));
        server.createContext("/short", ex -> {
            try {
                ex.sendResponseHeaders(200, 4096);
                ex.getResponseBody().write(1);
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            Probe.Result page = Probe.check(base + "/query");
            expect(page.ok && page.code == 200 && page.finalUrl.equals(base + "/ok"), page.detail);
            expect(page.title.equals("Привет & мир!") && page.html.equals(html), "HTML");
            expect(!page.truncated && page.bytes == source.length && page.durationMs >= 0, "metadata");
            List<String> opened = new ArrayList<>();
            Probe.Result routed = Probe.check(base + "/switch", url -> {
                opened.add(url.toString());
                return new URL(base + url.getFile()).openConnection();
            });
            expect(routed.ok && routed.finalUrl.equals(otherHost + "/ok"), "cross-host redirect");
            expect(opened.equals(Arrays.asList(base + "/switch", otherHost + "/query",
                    otherHost + "/query?page=1", otherHost + "/ok")), "every hop uses the chosen network");
            // /ok is reachable via the default connection, but the selected network is lost.
            Probe.Result lost = Probe.check(base + "/query", url -> {
                if (url.getPath().equals("/ok")) throw new IOException("Network lost");
                return url.openConnection();
            });
            expect(!lost.ok && lost.code == 0 && lost.finalUrl.equals(base + "/ok")
                    && lost.html.isEmpty(), "no fallback after network loss");
            Probe.Result unavailable = Probe.unavailable(base + "/ok", "Нет мобильной сети");
            expect(!unavailable.ok && unavailable.code == 0 && unavailable.html.isEmpty()
                    && unavailable.finalUrl.equals(base + "/ok")
                    && unavailable.detail.equals("Нет мобильной сети"), "network unavailable");
            Probe.Result gzip = Probe.check(base + "/gz");
            expect(gzip.ok && gzip.html.equals(html) && page.sha256.equals(gzip.sha256), "gzip");
            Probe.Result plain = Probe.check(base + "/text");
            expect(plain.ok && plain.html.isEmpty() && plain.bytes == 3 && plain.sha256.equals(
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), "SHA-256");
            Probe.Result empty = Probe.check(base + "/empty");
            expect(empty.ok && empty.code == 204 && empty.bytes == 0, "HTTP 204");
            Probe.Result error = Probe.check(base + "/error");
            expect(!error.ok && error.code == 503 && error.html.isEmpty(), "HTTP 503");
            Probe.Result large = Probe.check(base + "/large");
            expect(large.ok && large.truncated && large.bytes == 512 * 1024, "body limit");
            expect(!Probe.check(base + "/loop").ok, "loop");
            expect(!Probe.check(base + "/hops").ok, "redirect limit");
            expect(!Probe.check(base + "/auth").ok, "credentials redirect");
            expect(!Probe.check(base + "/bad").ok, "file redirect");
            expect(Probe.check(base + "/meta").title.equals("Сайт"), "legacy charset");
            expect(!Probe.check(base + "/short").ok, "short body must fail");
        } finally {
            server.stop(0);
        }
        Probe.Result down = Probe.check(base + "/ok");
        expect(!down.ok && down.code == 0 && !down.detail.isEmpty(), "unreachable server");
        System.out.println("ProbeTest OK");
    }
}
