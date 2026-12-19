package ru.sitewatch.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.IDN;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLException;

/** Blocking HTTP GET. Call only on a worker thread. */
public final class Probe {
    private static final int LIMIT = 512 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int TOTAL_MS = 20_000;
    private static final int IO_MS = 7_000;
    private static final Pattern CHARSET = Pattern.compile("(?i)\\bcharset\\s*=\\s*['\"]?([\\w.:-]+)");
    private static final Pattern TITLE = Pattern.compile("(?i)<title(?=\\s|>)[^<>]*>");

    private Probe() {}

    @FunctionalInterface
    public interface Opener {
        URLConnection open(URL url) throws IOException;
    }

    public static final class Result {
        public final String finalUrl, title, detail, sha256;
        /** The measured response is separate from the optional WebView visit. */
        public final String html;
        public final int code;
        public final long durationMs, bytes;
        public final boolean ok, truncated;

        private Result(String url, int code, long start, String detail,
                       byte[] data, boolean truncated, String html) {
            this.finalUrl = url;
            this.code = code;
            this.ok = code >= 200 && code < 300 && data != null;
            this.detail = detail;
            this.truncated = truncated;
            this.bytes = data == null ? 0 : data.length;
            this.durationMs = elapsed(start);
            this.sha256 = data == null ? "" : digest(data);
            this.html = html;
            this.title = extractTitle(html);
        }
    }

    public static String normalize(String input) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Введите адрес сайта");
        if (s.startsWith("//")) s = "https:" + s;
        if (!s.matches("(?i)^https?://.*")) {
            // A bare host may include a numeric port.
            if (s.matches("(?i)^[a-z][a-z0-9+.\\-]*:(?![0-9]+(?:[/?#]|$)).*")) {
                throw new IllegalArgumentException("Поддерживаются только http:// и https://");
            }
            s = "https://" + s;
        }
        try {
            URI u = new URI(s);
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            String authority = u.getRawAuthority();
            if (authority == null || authority.isEmpty() || authority.indexOf('%') >= 0) {
                throw new URISyntaxException(s, "host");
            }
            if (authority.indexOf('@') >= 0) {
                throw new IllegalArgumentException("Уберите логин и пароль из ссылки");
            }
            String port = "";
            int colon = authority.lastIndexOf(':');
            if (colon > authority.lastIndexOf(']')) {
                String value = authority.substring(colon + 1);
                if (!value.matches("[0-9]{1,5}")) throw new URISyntaxException(s, "port");
                int n = Integer.parseInt(value);
                if (n == 0 || n > 65535) throw new URISyntaxException(s, "port");
                if (n != (scheme.equals("https") ? 443 : 80)) port = ":" + n;
                authority = authority.substring(0, colon);
            }
            String host;
            try {
                host = authority.startsWith("[") ? authority : IDN.toASCII(authority, IDN.USE_STD3_ASCII_RULES);
            } catch (IllegalArgumentException ex) {
                throw new URISyntaxException(s, "host");
            }
            String path = u.getRawPath();
            URI result = new URI(scheme + "://" + host.toLowerCase(Locale.ROOT) + port
                    + (path == null || path.isEmpty() ? "/" : path)
                    + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery())
                    + (u.getRawFragment() == null ? "" : "#" + u.getRawFragment()));
            if (result.getHost() == null || host.length() > 253) throw new URISyntaxException(s, "host");
            return result.toASCIIString();
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Проверьте адрес сайта и номер порта");
        }
    }

    static Result unavailable(String url, String reason) {
        return new Result(url, 0, System.nanoTime(), reason, null, false, "");
    }

    public static Result check(String normalizedUrl) {
        return check(normalizedUrl, URL::openConnection);
    }

    /** Use the chosen network for every hop, including redirects to another host. */
    public static Result check(String normalizedUrl, Opener opener) {
        long start = System.nanoTime();
        String current = normalizedUrl == null ? "" : normalizedUrl;
        int code = 0;
        String issue;
        try {
            current = normalize(current);
            Set<String> visited = new HashSet<>();
            for (int hop = 0; ; hop++) {
                visited.add(current.split("#", 2)[0]);
                code = 0;
                HttpURLConnection c = (HttpURLConnection) opener.open(new URL(current));
                try {
                    c.setInstanceFollowRedirects(false);
                    c.setUseCaches(false);
                    c.setConnectTimeout(timeLeft(start));
                    c.setReadTimeout(timeLeft(start));
                    c.setRequestProperty("User-Agent", "SiteWatch/1.5");
                    c.setRequestProperty("Cache-Control", "no-cache");
                    c.setRequestProperty("Accept-Encoding", "gzip");
                    c.setRequestProperty("Connection", "close");
                    code = Math.max(0, c.getResponseCode());
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        if (hop == MAX_REDIRECTS) {
                            issue = "Слишком много перенаправлений";
                            break;
                        }
                        String location = c.getHeaderField("Location");
                        if (location == null || location.trim().isEmpty()) {
                            issue = "Сервер не указал адрес перенаправления";
                            break;
                        }
                        String next = redirect(current, location.trim());
                        if (current.startsWith("https:") && !next.startsWith("https:")) {
                            issue = "Переход с HTTPS на HTTP заблокирован";
                            break;
                        }
                        if (visited.contains(next.split("#", 2)[0])) {
                            issue = "Цикл перенаправлений";
                            break;
                        }
                        current = next;
                        continue;
                    }
                    if (code < 200 || code >= 300) {
                        issue = code == 0 ? "Ответ сервера не распознан" : "Сервер вернул HTTP " + code;
                        break;
                    }
                    return read(c, current, code, start);
                } finally {
                    c.disconnect();
                }
            }
        } catch (SocketTimeoutException ex) {
            issue = "Превышено время ожидания ответа";
        } catch (UnknownHostException ex) {
            issue = "Не удалось определить IP-адрес сайта";
        } catch (SSLException ex) {
            issue = "Не удалось установить защищённое соединение";
        } catch (ConnectException | NoRouteToHostException ex) {
            issue = "Не удалось подключиться к серверу";
        } catch (IllegalArgumentException ex) {
            issue = code == 0 ? "Некорректный адрес сайта" : "Некорректный адрес перенаправления";
        } catch (SecurityException ex) {
            issue = "Система запретила подключение";
        } catch (IOException ex) {
            issue = code == 0 ? connectionError(ex) : "Ответ получен не полностью";
        }
        return new Result(current, code, start, issue, null, false, "");
    }

    // Whitelist diagnostic categories. Socket messages may contain private addresses.
    static String connectionError(IOException exception) {
        Throwable t = exception;
        for (int i = 0; t != null && i < 6; i++, t = t.getCause()) {
            String message = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("eperm") || message.contains("eacces") || message.contains("permission denied")
                    || message.contains("operation not permitted"))
                return "Android запретил прямое соединение. Проверьте VPN и ограничения сети";
            if (message.contains("enetunreach") || message.contains("ehostunreach") || message.contains("network is unreachable"))
                return "Нет маршрута до сервера по мобильной сети";
            if (message.contains("econnreset") || message.contains("connection reset"))
                return "Соединение сброшено до получения ответа";
            if (message.contains("binding socket") || message.contains("bind socket"))
                return "Не удалось направить запрос через мобильную сеть";
            if (message.contains("cleartext")) return "Android запретил соединение по HTTP";
        }
        return "Ошибка соединения";
    }

    private static String redirect(String current, String location) {
        // URI.resolve on some JDKs drops the filename for query-only references.
        if (location.startsWith("?")) return normalize(current.split("[?#]", 2)[0] + location);
        URI target = URI.create(current).resolve(location);
        if (!"https".equalsIgnoreCase(target.getScheme()) && !"http".equalsIgnoreCase(target.getScheme())) {
            throw new IllegalArgumentException();
        }
        return normalize(target.toString());
    }

    private static Result read(HttpURLConnection c, String url, int code, long start) throws IOException {
        String contentEncoding = c.getContentEncoding();
        boolean gzip = "gzip".equalsIgnoreCase(contentEncoding);
        int expected = gzip || code == 204 || code == 205 ? -1 : c.getContentLength();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean truncated;
        try (InputStream raw = c.getInputStream();
             InputStream body = gzip ? new GZIPInputStream(raw) : raw) {
            byte[] buf = new byte[8192];
            while (out.size() < LIMIT) {
                timeLeft(start);
                int n = body.read(buf, 0, Math.min(buf.length, LIMIT - out.size()));
                if (n < 0) break;
                out.write(buf, 0, n);
            }
            timeLeft(start);
            if (out.size() < Math.min(expected, LIMIT)) throw new IOException("Incomplete body");
            truncated = expected > LIMIT || (out.size() == LIMIT && expected < 0 && body.read() != -1);
        }
        byte[] data = out.toByteArray();
        String type = c.getHeaderField("Content-Type");
        String mime = type == null ? "" : type.split(";", 2)[0].trim();
        String html = "";
        boolean decoded = gzip || contentEncoding == null || "identity".equalsIgnoreCase(contentEncoding);
        if (decoded && ("text/html".equalsIgnoreCase(mime) || "application/xhtml+xml".equalsIgnoreCase(mime))) {
            html = new String(data, encoding(type, data));
        }
        return new Result(url, code, start, "HTTP " + code, data, truncated, html);
    }

    private static Charset encoding(String type, byte[] data) {
        Matcher m = CHARSET.matcher(type);
        if (!m.find()) {
            m = CHARSET.matcher(new String(data, 0, Math.min(data.length, 2048), StandardCharsets.ISO_8859_1));
            if (!m.find()) return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(m.group(1));
        } catch (IllegalArgumentException ex) {
            return StandardCharsets.UTF_8;
        }
    }

    private static String extractTitle(String html) {
        Matcher tag = TITLE.matcher(html);
        if (!tag.find()) return "";
        int end = html.indexOf('<', tag.end());
        if (end < 0) return "";
        String title = html.substring(tag.end(), Math.min(end, tag.end() + 1024))
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
                .replaceAll("[\\s\\p{Cntrl}]+", " ").trim();
        return title.length() > 200 ? title.substring(0, 199) + "…" : title;
    }

    private static String digest(byte[] data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder result = new StringBuilder(64);
            for (byte b : hash) {
                result.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    private static int timeLeft(long start) throws SocketTimeoutException {
        long left = TOTAL_MS - elapsed(start);
        if (left <= 0 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException();
        return (int) Math.min(IO_MS, left);
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }
}
