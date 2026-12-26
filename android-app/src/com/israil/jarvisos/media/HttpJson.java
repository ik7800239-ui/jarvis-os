package com.israil.jarvisos.media;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class HttpJson {

    public static class Resp {
        public boolean ok;
        public int code;
        public String body;
        public String locationHeader;
        public String mcpSessionId = "";
        public String error;
    }

    public static Resp get(String urlStr, Map<String, String> headers, int timeoutMs) {
        return request("GET", urlStr, headers, null, null, timeoutMs);
    }

    public static Resp postJson(String urlStr, Map<String, String> headers, String jsonBody, int timeoutMs) {
        byte[] bytes = jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8);
        return request("POST", urlStr, headers, "application/json; charset=UTF-8", bytes, timeoutMs);
    }

    public static Resp postForm(String urlStr, Map<String, String> headers, Map<String, String> form, int timeoutMs) {
        String encoded = encodeForm(form);
        return request("POST", urlStr, headers, "application/x-www-form-urlencoded",
            encoded.getBytes(StandardCharsets.UTF_8), timeoutMs);
    }

    public static String encodeForm(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : form.entrySet()) {
                if (sb.length() > 0) sb.append('&');
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8"));
                sb.append('=');
                sb.append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
            }
        } catch (Exception ignored) {}
        return sb.toString();
    }

    public static Resp request(String method, String urlStr, Map<String, String> headers,
                               String contentType, byte[] body, int timeoutMs) {
        Resp r = new Resp();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(Math.min(Math.max(500, timeoutMs), 5000));
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Connection", "keep-alive");
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            if (contentType != null) {
                conn.setRequestProperty("Content-Type", contentType);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }
            }
            r.code = conn.getResponseCode();
            r.locationHeader = conn.getHeaderField("Location");
            String msid = conn.getHeaderField("Mcp-Session-Id");
            if (msid == null) msid = conn.getHeaderField("mcp-session-id");
            r.mcpSessionId = msid == null ? "" : msid.trim();
            InputStream is = (r.code >= 200 && r.code < 300) ? conn.getInputStream() : conn.getErrorStream();
            r.body = readAll(is);
            r.ok = (r.code >= 200 && r.code < 300);
            if (!r.ok) r.error = "HTTP " + r.code + ": " + safeSlice(r.body);
        } catch (Exception e) {
            r.ok = false;
            r.error = e.getMessage();
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return r;
    }

    public static Resp streamFile(String method, String urlStr, Map<String, String> headers,
                                  String contentType, File file, int timeoutMs) {
        Resp r = new Resp();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            long len = file.length();
            conn.setFixedLengthStreamingMode(len);
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("Content-Length", String.valueOf(len));

            byte[] buf = new byte[32768];
            try (OutputStream os = conn.getOutputStream();
                 FileInputStream fis = new FileInputStream(file)) {
                int n;
                while ((n = fis.read(buf)) != -1) {
                    os.write(buf, 0, n);
                }
                os.flush();
            }

            r.code = conn.getResponseCode();
            InputStream is = (r.code >= 200 && r.code < 300) ? conn.getInputStream() : conn.getErrorStream();
            r.body = readAll(is);
            r.ok = (r.code >= 200 && r.code < 300);
            if (!r.ok) r.error = "HTTP " + r.code + ": " + safeSlice(r.body);
        } catch (Exception e) {
            r.ok = false;
            r.error = e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
        return r;
    }

    public static boolean downloadToFile(String urlStr, Map<String, String> headers, File dest, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "JarvisOS/7.9");
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return false;
            try (InputStream is = conn.getInputStream();
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
            }
            return dest.exists() && dest.length() > 1024;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static byte[] downloadBytes(String urlStr, Map<String, String> headers, int timeoutMs, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "JarvisOS/7.9");
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n, total = 0;
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > maxBytes) return null;
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try (InputStream stream = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String safeSlice(String s) {
        if (s == null) return "";
        return s.length() > 260 ? s.substring(0, 260) : s;
    }
}
