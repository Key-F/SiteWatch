package ru.sitewatch.app;

import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Anonymous GETs for the screenshot. The caller must convert failures to a blocked response. */
final class BrowserRequests {
    private static final Pattern CHARSET = Pattern.compile("(?i);\\s*charset\\s*=\\s*[\"']?([\\w.:-]+)");
    private static final int MAX_REDIRECTS = 5;

    private BrowserRequests() {}

    static WebResourceResponse fetch(WebResourceRequest request, Probe.Opener opener) throws IOException {
        if (!"GET".equals(request.getMethod())) throw new IOException("Only GET is supported");
        long start = System.nanoTime();
        try {
            URL url = httpUrl(request.getUrl().toString());
            for (int hop = 0; ; hop++) {
                HttpURLConnection c = (HttpURLConnection) opener.open(url);
                boolean handedOff = false;
                try {
                    int remaining = 15_000 - (int) ((System.nanoTime() - start) / 1_000_000L);
                    if (remaining <= 0 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException();
                    c.setConnectTimeout(Math.min(remaining, 6_000));
                    c.setReadTimeout(Math.min(remaining, 6_000));
                    c.setUseCaches(false);
                    c.setInstanceFollowRedirects(false);
                    c.setRequestMethod("GET");
                    for (Map.Entry<String, String> h : request.getRequestHeaders().entrySet()) {
                        switch (h.getKey().toLowerCase(Locale.ROOT)) {
                            case "accept":
                            case "accept-language":
                            case "user-agent":
                            case "origin":
                                c.setRequestProperty(h.getKey(), h.getValue());
                        }
                    }
                    c.setRequestProperty("Accept-Encoding", "gzip");
                    c.setRequestProperty("Cache-Control", "no-cache");
                    int code = c.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        if (request.isForMainFrame() || hop >= MAX_REDIRECTS) throw new IOException("Unexpected redirect");
                        url = redirect(url, c.getHeaderField("Location"));
                        continue;
                    }
                    if (code < 200 || (code >= 300 && code < 400) || code > 599)
                        throw new IOException("Unsupported HTTP status");
                    Map<String, String> headers = responseHeaders(c);
                    if (code >= 400) {
                        return new WebResourceResponse("text/plain", "UTF-8", code, "HTTP error", headers,
                                new ByteArrayInputStream(new byte[0]));
                    }
                    String type = c.getHeaderField("Content-Type");
                    if (type == null || type.trim().isEmpty()) type = "application/octet-stream";
                    String mime = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                    Matcher charset = CHARSET.matcher(type);
                    // Null leaves HTML meta charset detection to Chromium and binary resources undecoded.
                    String encoding = charset.find() ? charset.group(1) : null;
                    InputStream body = openBody(c);
                    try {
                        WebResourceResponse result = new WebResourceResponse(mime, encoding, code, "OK", headers, body);
                        handedOff = true;
                        return result;
                    } finally {
                        if (!handedOff) body.close();
                    }
                } finally {
                    if (!handedOff) c.disconnect();
                }
            }
        } catch (RuntimeException ex) {
            throw new IOException("Cannot open resource on the selected network", ex);
        }
    }

    private static URL httpUrl(String value) throws IOException {
        if (!value.regionMatches(true, 0, "https://", 0, 8)
                && !value.regionMatches(true, 0, "http://", 0, 7)) throw new IOException("Unsupported scheme");
        return new URL(Probe.normalize(value));
    }

    private static URL redirect(URL current, String location) throws IOException {
        if (location == null || location.trim().isEmpty()) throw new IOException("Missing Location");
        location = location.trim();
        URL next = httpUrl(location.startsWith("?") ? current.toString().split("[?#]", 2)[0] + location
                : new URL(current, location).toString());
        // WebResourceResponse cannot convey a changed origin to Chromium. Never serve a
        // different origin's bytes as the original URL, even for an iframe or XHR.
        if (!next.getProtocol().equals(current.getProtocol()) || !next.getAuthority().equals(current.getAuthority()))
            throw new IOException("Cross-origin redirect");
        return next;
    }

    private static Map<String, String> responseHeaders(HttpURLConnection c) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("Cache-Control", "no-store");
        for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
            if (h.getKey() == null) continue;
            String name = h.getKey().toLowerCase(Locale.ROOT);
            if (name.startsWith("access-control-") || name.startsWith("cross-origin-")
                    || name.startsWith("content-security-policy") || name.equals("x-content-type-options")
                    || name.equals("referrer-policy") || name.equals("permissions-policy")
                    || name.equals("x-frame-options") || name.equals("content-disposition")) {
                result.put(h.getKey(), String.join(", ", h.getValue()));
            }
        }
        return result;
    }

    private static InputStream openBody(HttpURLConnection c) throws IOException {
        String transfer = c.getContentEncoding();
        boolean gzip = "gzip".equalsIgnoreCase(transfer);
        if (transfer != null && !gzip && !"identity".equalsIgnoreCase(transfer))
            throw new IOException("Unsupported content encoding");
        InputStream raw = c.getInputStream();
        try {
            return new FilterInputStream(gzip ? new GZIPInputStream(raw) : raw) {
                @Override public void close() throws IOException {
                    try { super.close(); }
                    finally { c.disconnect(); }
                }
            };
        } catch (IOException | RuntimeException ex) {
            raw.close();
            throw ex;
        }
    }
}
