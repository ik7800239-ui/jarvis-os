package com.israil.jarvisos;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Interactive Pseudo-Terminal (PTY) session manager for JarvisOS.
 * Bridges both local native JNI openpty (`libjarvis_pty.so` + BusyBox/Shizuku/Root)
 * AND remote Termux/AntiGem bridge interactive PTY sessions (`/api/pty/*`).
 */
public class JarvisPty {

    private static volatile boolean nativeReady = false;

    static {
        try {
            System.loadLibrary("jarvis_pty");
            nativeReady = true;
        } catch (Throwable ignored) {
            nativeReady = false;
        }
    }

    public static boolean isNativeLoaded() {
        return nativeReady;
    }

    private static native int[] nativeStartPty(String cmd, String cwd, String[] argv, String[] envp, int rows, int cols);
    private static native void nativeSetPtySize(int fd, int rows, int cols);
    private static native int nativeReadFd(int fd, byte[] buf);
    private static native int nativeWriteFd(int fd, byte[] buf, int len);
    private static native int nativeWaitFor(int pid);
    private static native void nativeKill(int pid, int sig);
    private static native void nativeCloseFd(int fd);

    public interface StreamListener {
        void onChunk(String sessionId, String chunk);
        void onExit(String sessionId, int exitCode);
    }

    public static class Session {
        public final String id;
        public final String mode; // builtin_pty | bridge_pty | shizuku_pty | root_pty
        public volatile int pid = -1;
        public volatile int masterFd = -1;
        public volatile String remoteSessionId = "";
        public volatile String bridgeUrl = "";
        public volatile boolean closed = false;

        public Session(String id, String mode) {
            this.id = id;
            this.mode = mode;
        }
    }

    private final Context ctx;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public JarvisPty(Context ctx) {
        this.ctx = ctx;
    }

    public boolean hasActiveSessions() {
        for (Session s : sessions.values()) {
            if (s != null && !s.closed) return true;
        }
        return false;
    }

    public String listSessionsJson() {
        JSONArray arr = new JSONArray();
        for (Session s : sessions.values()) {
            try {
                arr.put(new JSONObject().put("id", s.id).put("mode", s.mode).put("active", !s.closed));
            } catch (Exception ignored) {}
        }
        return arr.toString();
    }

    public JSONObject startSession(String mode, String cmdPath, String cwd, String[] argv, String[] envp,
                                   String bridgeUrl, int rows, int cols, StreamListener listener) {
        JSONObject out = new JSONObject();
        try {
            String sid = "term-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            if ("bridge_pty".equals(mode) && bridgeUrl != null && !bridgeUrl.isEmpty()) {
                JSONObject req = new JSONObject().put("cwd", cwd).put("rows", rows).put("cols", cols);
                JSONObject res = httpJson(bridgeUrl + "/api/pty/start", "POST", req.toString(), 4000);
                if (!res.optBoolean("ok", false)) {
                    return out.put("ok", false).put("error", res.optString("error", "Termux PTY start failed"));
                }
                Session s = new Session(sid, mode);
                s.remoteSessionId = res.optString("session_id", "");
                s.bridgeUrl = bridgeUrl;
                sessions.put(sid, s);
                startRemoteReader(s, listener);
                return out.put("ok", true).put("session_id", sid).put("mode", mode)
                        .put("shell", res.optString("shell", "bash")).put("cwd", res.optString("cwd", cwd));
            }

            if (!nativeReady) {
                return out.put("ok", false).put("error", "Native PTY library not loaded");
            }
            int[] pair = nativeStartPty(cmdPath, cwd, argv, envp, rows, cols);
            if (pair == null || pair.length < 2 || pair[0] <= 0 || pair[1] < 0) {
                return out.put("ok", false).put("error", "Failed to fork PTY for " + cmdPath);
            }
            Session s = new Session(sid, mode);
            s.pid = pair[0];
            s.masterFd = pair[1];
            sessions.put(sid, s);
            startNativeReader(s, listener);
            return out.put("ok", true).put("session_id", sid).put("mode", mode).put("shell", cmdPath).put("cwd", cwd);
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return new JSONObject(); }
        }
    }

    public boolean sendInput(String sessionId, String input) {
        Session s = sessions.get(sessionId);
        if (s == null || s.closed || input == null) return false;
        if ("bridge_pty".equals(s.mode)) {
            new Thread(() -> {
                try {
                    httpJson(s.bridgeUrl + "/api/pty/io", "POST",
                            new JSONObject().put("session_id", s.remoteSessionId).put("input", input).toString(), 4000);
                } catch (Exception ignored) {}
            }).start();
            return true;
        }
        if (s.masterFd >= 0 && nativeReady) {
            byte[] data = input.getBytes(StandardCharsets.UTF_8);
            nativeWriteFd(s.masterFd, data, data.length);
            return true;
        }
        return false;
    }

    public void sendSignal(String sessionId, int sig) {
        Session s = sessions.get(sessionId);
        if (s == null || s.closed) return;
        if ("bridge_pty".equals(s.mode)) {
            sendInput(sessionId, sig == 2 ? "\u0003" : "\u0004");
        } else if (s.pid > 0 && nativeReady) {
            if (sig == 2) sendInput(sessionId, "\u0003");
            else nativeKill(s.pid, sig);
        }
    }

    public void resize(String sessionId, int rows, int cols) {
        Session s = sessions.get(sessionId);
        if (s == null || s.closed) return;
        if ("bridge_pty".equals(s.mode)) {
            new Thread(() -> {
                try {
                    httpJson(s.bridgeUrl + "/api/pty/resize", "POST",
                            new JSONObject().put("session_id", s.remoteSessionId).put("rows", rows).put("cols", cols).toString(), 2000);
                } catch (Exception ignored) {}
            }).start();
        } else if (s.masterFd >= 0 && nativeReady) {
            nativeSetPtySize(s.masterFd, rows, cols);
        }
    }

    private void closeMasterFd(Session s) {
        int fd;
        synchronized (s) {
            fd = s.masterFd;
            s.masterFd = -1;
        }
        if (fd >= 0 && nativeReady) nativeCloseFd(fd);
    }

    public void closeSession(String sessionId) {
        Session s = sessions.remove(sessionId);
        if (s == null) return;
        s.closed = true;
        if ("bridge_pty".equals(s.mode)) {
            new Thread(() -> {
                try {
                    httpJson(s.bridgeUrl + "/api/pty/close", "POST",
                            new JSONObject().put("session_id", s.remoteSessionId).toString(), 2000);
                } catch (Exception ignored) {}
            }).start();
        } else {
            if (s.pid > 0 && nativeReady) nativeKill(s.pid, 9);
            closeMasterFd(s);
        }
    }

    public void closeAll() {
        for (String id : sessions.keySet()) closeSession(id);
    }

    private void startNativeReader(Session s, StreamListener listener) {
        new Thread(() -> {
            byte[] buf = new byte[4096];
            try {
                while (!s.closed && s.masterFd >= 0) {
                    int n = nativeReadFd(s.masterFd, buf);
                    if (n <= 0) break;
                    String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                    if (listener != null) listener.onChunk(s.id, chunk);
                }
            } finally {
                int rc = (s.pid > 0 && nativeReady) ? nativeWaitFor(s.pid) : -1;
                s.closed = true;
                closeMasterFd(s);
                sessions.remove(s.id);
                if (listener != null) listener.onExit(s.id, rc);
            }
        }, "jarvis-pty-" + s.id).start();
    }

    private void startRemoteReader(Session s, StreamListener listener) {
        new Thread(() -> {
            int rc = -1;
            int emptyDelayMs = 15;
            try {
                while (!s.closed) {
                    JSONObject r = httpJson(s.bridgeUrl + "/api/pty/io", "POST",
                            new JSONObject().put("session_id", s.remoteSessionId).toString(), 5000);
                    if (!r.optBoolean("ok", false)) break;
                    String chunk = r.optString("output", "");
                    if (!chunk.isEmpty() && listener != null) listener.onChunk(s.id, chunk);
                    if (r.optBoolean("done", false)) {
                        rc = r.optInt("exit_code", 0);
                        break;
                    }
                    if (!chunk.isEmpty()) {
                        emptyDelayMs = 15;
                    } else {
                        Thread.sleep(emptyDelayMs);
                        emptyDelayMs = Math.min(100, emptyDelayMs * 2);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                s.closed = true;
                sessions.remove(s.id);
                if (listener != null) listener.onExit(s.id, rc);
            }
        }, "jarvis-rpty-" + s.id).start();
    }

    private static JSONObject httpJson(String urlStr, String method, String bodyJson, int timeoutMs) throws Exception {
        URL u = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(1500);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("Accept", "application/json");
        if (bodyJson != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(bodyJson.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String ln; while ((ln = br.readLine()) != null) sb.append(ln);
            }
        }
        return sb.length() > 0 ? new JSONObject(sb.toString()) : new JSONObject();
    }
}
