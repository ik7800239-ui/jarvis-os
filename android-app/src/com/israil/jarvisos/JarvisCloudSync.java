package com.israil.jarvisos;

import android.content.ContentValues;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 1:1 Encrypted Email Account & Cross-Device Cloud Sync (Firebase RTDB + PBKDF2-HMAC-SHA256).
 * Shares identical protocol with JarvisOS Python Core and GitHub Pages Web App (Jarvis-app).
 */
public final class JarvisCloudSync {
    private static final String RTDB_BASE = "https://jarvis-8381b-default-rtdb.firebaseio.com";
    private static final int PBKDF2_ITERS = 32000;

    private JarvisCloudSync() {}

    public static String normEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.US);
    }

    public static String accountIdForEmail(String email) throws Exception {
        String norm = normEmail(email);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] dig = md.digest(("jarvis-email-v1:" + norm).getBytes(StandardCharsets.UTF_8));
        return toHex(dig).substring(0, 32);
    }

    private static final class DerivedKeys {
        final byte[] encKey;
        final byte[] authKey;
        final String verifier;

        DerivedKeys(byte[] encKey, byte[] authKey, String verifier) {
            this.encKey = encKey;
            this.authKey = authKey;
            this.verifier = verifier;
        }
    }

    private static DerivedKeys deriveKeys(String email, String password) throws Exception {
        String norm = normEmail(email);
        byte[] salt = ("jarvis-cloud-salt:" + norm).getBytes(StandardCharsets.UTF_8);
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERS, 512);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] dk = skf.generateSecret(spec).getEncoded();
        byte[] encKey = new byte[32];
        byte[] authKey = new byte[32];
        System.arraycopy(dk, 0, encKey, 0, 32);
        System.arraycopy(dk, 32, authKey, 0, 32);
        String verifier = toHex(hmacSha256(authKey, ("verify:" + norm).getBytes(StandardCharsets.UTF_8)));
        return new DerivedKeys(encKey, authKey, verifier);
    }

    private static byte[] hmacSha256(byte[] key, byte[] msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg);
    }

    private static byte[] xorKeystream(byte[] encKey, byte[] nonce, byte[] data) throws Exception {
        byte[] out = new byte[data.length];
        byte[] input = new byte[nonce.length + 4];
        System.arraycopy(nonce, 0, input, 0, nonce.length);
        int pos = 0;
        int blk = 0;
        while (pos < data.length) {
            input[nonce.length] = (byte) ((blk >>> 24) & 0xff);
            input[nonce.length + 1] = (byte) ((blk >>> 16) & 0xff);
            input[nonce.length + 2] = (byte) ((blk >>> 8) & 0xff);
            input[nonce.length + 3] = (byte) (blk & 0xff);
            byte[] pad = hmacSha256(encKey, input);
            int take = Math.min(32, data.length - pos);
            for (int i = 0; i < take; i++) {
                out[pos + i] = (byte) (data[pos + i] ^ pad[i]);
            }
            pos += take;
            blk++;
        }
        return out;
    }

    public static String encryptPayload(byte[] encKey, byte[] authKey, JSONObject obj) throws Exception {
        byte[] plain = obj.toString().getBytes(StandardCharsets.UTF_8);
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        byte[] cipher = xorKeystream(encKey, nonce, plain);
        byte[] macInput = concat("v1|".getBytes(StandardCharsets.UTF_8), nonce, cipher);
        byte[] mac = hmacSha256(authKey, macInput);
        return "v1:"
                + Base64.encodeToString(nonce, Base64.NO_WRAP)
                + ":" + Base64.encodeToString(cipher, Base64.NO_WRAP)
                + ":" + Base64.encodeToString(mac, Base64.NO_WRAP);
    }

    public static JSONObject decryptPayload(byte[] encKey, byte[] authKey, String envelope) throws Exception {
        String[] parts = envelope == null ? new String[0] : envelope.split(":");
        if (parts.length != 4 || !"v1".equals(parts[0])) {
            throw new IllegalArgumentException("Unsupported encrypted cloud envelope");
        }
        byte[] nonce = Base64.decode(parts[1], Base64.DEFAULT);
        byte[] cipher = Base64.decode(parts[2], Base64.DEFAULT);
        byte[] mac = Base64.decode(parts[3], Base64.DEFAULT);
        byte[] expected = hmacSha256(authKey, concat("v1|".getBytes(StandardCharsets.UTF_8), nonce, cipher));
        if (!MessageDigest.isEqual(mac, expected)) {
            throw new SecurityException("Incorrect password or corrupted cloud state");
        }
        byte[] plain = xorKeystream(encKey, nonce, cipher);
        return new JSONObject(new String(plain, StandardCharsets.UTF_8));
    }

    private static byte[] concat(byte[] a, byte[] b, byte[] c) {
        byte[] out = new byte[a.length + b.length + c.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        System.arraycopy(c, 0, out, a.length + b.length, c.length);
        return out;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }

    private static JSONObject httpJson(String urlStr, String method, JSONObject body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "JarvisOS-Android-CloudSync/1.0");
        if (body != null) {
            byte[] raw = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(raw);
            }
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (is != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) sb.append(ln);
            }
        }
        if (code >= 400) {
            throw new IllegalStateException("HTTP " + code + ": " + sb);
        }
        String raw = sb.toString().trim();
        if (raw.isEmpty() || "null".equals(raw)) return null;
        return new JSONObject(raw);
    }

    public static JSONObject exportSnapshot(JarvisDbHelper db, String email, String displayName) throws Exception {
        JSONArray chats = new JSONArray();
        JSONArray threads = db.listThreads("");
        int maxTh = Math.min(40, threads.length());
        for (int i = 0; i < maxTh; i++) {
            JSONObject th = threads.getJSONObject(i);
            String tid = th.optString("id", "");
            JSONArray rawMsgs = db.getMessages(tid);
            JSONArray compactMsgs = new JSONArray();
            int start = Math.max(0, rawMsgs.length() - 35);
            for (int j = start; j < rawMsgs.length(); j++) {
                JSONObject m = rawMsgs.getJSONObject(j);
                String role = m.optString("role", "user");
                if (!"user".equals(role) && !"assistant".equals(role)) continue;
                String content = m.optString("content", "");
                if (content.length() > 6000) content = content.substring(0, 6000);
                compactMsgs.put(new JSONObject()
                        .put("id", m.optString("id", ""))
                        .put("role", role)
                        .put("content", content)
                        .put("provider_id", m.optString("provider_id", ""))
                        .put("model_id", m.optString("model_id", ""))
                        .put("created_at", m.optDouble("created_at", System.currentTimeMillis() / 1000.0)));
            }
            chats.put(new JSONObject()
                    .put("id", tid)
                    .put("title", th.optString("title", "New Chat"))
                    .put("project_name", th.optString("project_name", "default"))
                    .put("active_provider", th.optString("active_provider", "auto"))
                    .put("active_model", th.optString("active_model", "auto"))
                    .put("created_at", th.optDouble("created_at", System.currentTimeMillis() / 1000.0))
                    .put("updated_at", th.optDouble("updated_at", System.currentTimeMillis() / 1000.0))
                    .put("messages", compactMsgs));
        }

        JSONArray mcpStates = new JSONArray();
        JSONArray allMcps = db.listMcpServers();
        for (int i = 0; i < allMcps.length() && mcpStates.length() < 400; i++) {
            JSONObject m = allMcps.getJSONObject(i);
            String sid = m.optString("id", "");
            if (sid.isEmpty() || "builtin".equals(m.optString("transport"))) continue;
            String tok = db.getMcpAuthToken(sid);
            boolean enabled = m.optBoolean("enabled", false);
            boolean isCustom = sid.startsWith("mcp_");
            if (enabled || !tok.isEmpty() || isCustom) {
                mcpStates.put(new JSONObject()
                        .put("id", sid)
                        .put("name", m.optString("name", sid))
                        .put("transport", m.optString("transport", "http"))
                        .put("command_or_url", m.optString("command_or_url", ""))
                        .put("auth_type", m.optString("auth_type", "none"))
                        .put("oauth_url", m.optString("oauth_url", ""))
                        .put("enabled", enabled)
                        .put("token", tok)
                        .put("custom", isCustom));
            }
        }

        JSONObject provKeys = new JSONObject();
        JSONArray provs = db.listProviders();
        for (int i = 0; i < provs.length(); i++) {
            String pid = provs.getJSONObject(i).optString("id", "");
            List<String> keys = db.getProviderKeys(pid);
            if (!keys.isEmpty()) {
                JSONArray ka = new JSONArray();
                for (String k : keys) ka.put(k);
                provKeys.put(pid, ka);
            }
        }

        JSONArray skillsOut = new JSONArray();
        JSONArray sks = db.listSkills();
        for (int i = 0; i < Math.min(120, sks.length()); i++) {
            JSONObject s = sks.getJSONObject(i);
            String instr = s.optString("instructions", "");
            if (instr.length() > 1200) instr = instr.substring(0, 1200);
            skillsOut.put(new JSONObject()
                    .put("id", s.optString("id", ""))
                    .put("name", s.optString("name", ""))
                    .put("description", s.optString("description", ""))
                    .put("instructions", instr)
                    .put("enabled", s.optInt("enabled", 1))
                    .put("updated_at", s.optDouble("updated_at", System.currentTimeMillis() / 1000.0)));
        }

        JSONObject allSet = db.getAllSettingsJson();
        JSONObject syncSet = new JSONObject();
        for (String k : new String[]{"theme_id", "ai_reply_language", "active_provider", "active_model", "active_agent", "sponsor_ad_url"}) {
            if (allSet.has(k)) syncSet.put(k, allSet.optString(k, ""));
        }

        JSONArray mems = new JSONArray();
        JSONArray rawMems = db.listMemories();
        for (int i = 0; i < Math.min(60, rawMems.length()); i++) {
            JSONObject mm = rawMems.getJSONObject(i);
            mems.put(new JSONObject()
                    .put("title", mm.optString("title", ""))
                    .put("content", mm.optString("content", ""))
                    .put("scope", mm.optString("scope", "global"))
                    .put("mode", mm.optString("mode", "always")));
        }

        JSONArray notes = new JSONArray();
        JSONArray rawNotes = db.listNotes();
        for (int i = 0; i < Math.min(40, rawNotes.length()); i++) {
            JSONObject nn = rawNotes.getJSONObject(i);
            notes.put(new JSONObject()
                    .put("title", nn.optString("title", ""))
                    .put("body", nn.optString("body", "")));
        }

        return new JSONObject()
                .put("schema", 1)
                .put("email", normEmail(email.isEmpty() ? db.getSetting("cloud_email", "") : email))
                .put("display_name", displayName.isEmpty() ? db.getSetting("cloud_name", "") : displayName)
                .put("updated_at", System.currentTimeMillis() / 1000.0)
                .put("chats", chats)
                .put("mcp_states", mcpStates)
                .put("skills", skillsOut)
                .put("slash_commands", db.listSlashCommands())
                .put("provider_keys", provKeys)
                .put("memories", mems)
                .put("notes", notes)
                .put("settings", syncSet);
    }

    public static JSONObject mergeSnapshot(JarvisDbHelper db, JSONObject snap) throws Exception {
        JSONObject restored = new JSONObject().put("chats", 0).put("messages", 0).put("mcps", 0).put("skills", 0).put("providers", 0);
        if (snap == null) return restored;

        int rc = 0, rm = 0, rmc = 0, rs = 0, rp = 0;
        JSONArray chats = snap.optJSONArray("chats");
        if (chats != null) {
            SQLiteDatabase wdb = db.getWritableDatabase();
            wdb.beginTransaction();
            try {
                for (int i = 0; i < chats.length(); i++) {
                    JSONObject ch = chats.getJSONObject(i);
                    String tid = ch.optString("id", "").trim();
                    if (tid.isEmpty()) continue;
                    double cUpd = ch.optDouble("updated_at", System.currentTimeMillis() / 1000.0);
                    double cCre = ch.optDouble("created_at", cUpd);
                    JSONObject ex = db.getThread(tid);
                    if (ex == null) {
                        ContentValues tv = new ContentValues();
                        tv.put("id", tid);
                        tv.put("title", ch.optString("title", "Cloud Chat"));
                        tv.put("project_name", ch.optString("project_name", "default"));
                        tv.put("backend_source", "jarvis_cloud");
                        tv.put("active_provider", ch.optString("active_provider", "auto"));
                        tv.put("active_model", ch.optString("active_model", "auto"));
                        tv.put("created_at", cCre);
                        tv.put("updated_at", cUpd);
                        wdb.insertWithOnConflict("threads", null, tv, SQLiteDatabase.CONFLICT_IGNORE);
                        rc++;
                    } else if (cUpd > ex.optDouble("updated_at", 0)) {
                        ContentValues uv = new ContentValues();
                        uv.put("title", ch.optString("title", "Cloud Chat"));
                        uv.put("active_provider", ch.optString("active_provider", "auto"));
                        uv.put("active_model", ch.optString("active_model", "auto"));
                        uv.put("updated_at", cUpd);
                        wdb.update("threads", uv, "id=?", new String[]{tid});
                    }
                    JSONArray msgs = ch.optJSONArray("messages");
                    if (msgs != null) {
                        for (int j = 0; j < msgs.length(); j++) {
                            JSONObject m = msgs.getJSONObject(j);
                            String mid = m.optString("id", "").trim();
                            if (mid.isEmpty()) continue;
                            ContentValues mv = new ContentValues();
                            mv.put("id", mid);
                            mv.put("thread_id", tid);
                            mv.put("role", m.optString("role", "user"));
                            mv.put("content", m.optString("content", ""));
                            mv.put("thought_text", "");
                            mv.put("thought_ms", 0);
                            mv.put("tool_calls_json", "[]");
                            mv.put("tool_results_json", "[]");
                            mv.put("edited_files_json", "[]");
                            mv.put("steps_json", "[]");
                            mv.put("provider_id", m.optString("provider_id", ""));
                            mv.put("model_id", m.optString("model_id", ""));
                            mv.put("tokens_in", 0);
                            mv.put("tokens_out", 0);
                            mv.put("created_at", m.optDouble("created_at", cUpd));
                            long ins = wdb.insertWithOnConflict("messages", null, mv, SQLiteDatabase.CONFLICT_IGNORE);
                            if (ins != -1) rm++;
                        }
                    }
                }
                wdb.setTransactionSuccessful();
            } finally {
                wdb.endTransaction();
            }
        }

        JSONArray mcps = snap.optJSONArray("mcp_states");
        if (mcps != null) {
            for (int i = 0; i < mcps.length(); i++) {
                JSONObject mc = mcps.getJSONObject(i);
                String sid = mc.optString("id", "").trim();
                if (sid.isEmpty()) continue;
                if (mc.optBoolean("custom", false) || !mc.optString("command_or_url", "").isEmpty()) {
                    if (db.getMcpServer(sid) == null || mc.optBoolean("custom", false)) {
                        ContentValues mcv = new ContentValues();
                        mcv.put("id", sid);
                        mcv.put("name", mc.optString("name", sid));
                        mcv.put("transport", mc.optString("transport", "http"));
                        mcv.put("command_or_url", mc.optString("command_or_url", ""));
                        mcv.put("auth_type", mc.optString("auth_type", "oauth_or_token"));
                        mcv.put("oauth_url", mc.optString("oauth_url", ""));
                        mcv.put("enabled", mc.optBoolean("enabled", true) ? 1 : 0);
                        mcv.put("tools_count", 0);
                        db.getWritableDatabase().insertWithOnConflict("mcp_servers", null, mcv, SQLiteDatabase.CONFLICT_REPLACE);
                    }
                }
                db.toggleMcpServer(sid, mc.optBoolean("enabled", true));
                String tok = mc.optString("token", "").trim();
                if (!tok.isEmpty()) db.setSecret("mcp_token:" + sid, tok);
                rmc++;
            }
        }

        JSONObject pkeys = snap.optJSONObject("provider_keys");
        if (pkeys != null) {
            Iterator<String> it = pkeys.keys();
            while (it.hasNext()) {
                String pid = it.next();
                JSONArray arr = pkeys.optJSONArray(pid);
                if (arr == null || arr.length() == 0) continue;
                db.ensureCatalogProviderInDb(pid);
                Set<String> merged = new LinkedHashSet<>(db.getProviderKeys(pid));
                for (int k = 0; k < arr.length(); k++) {
                    String kv = arr.optString(k, "").trim();
                    if (!kv.isEmpty()) merged.add(kv);
                }
                db.setProviderKeys(pid, new ArrayList<>(merged));
                rp++;
            }
        }

        JSONArray sks = snap.optJSONArray("skills");
        if (sks != null) {
            for (int i = 0; i < sks.length(); i++) {
                JSONObject sk = sks.getJSONObject(i);
                String nm = sk.optString("name", "").trim();
                if (!nm.isEmpty()) {
                    db.saveSkill(nm, sk.optString("description", ""), sk.optString("instructions", ""));
                    rs++;
                }
            }
        }

        JSONArray cmds = snap.optJSONArray("slash_commands");
        if (cmds != null) {
            for (int i = 0; i < cmds.length(); i++) {
                JSONObject sc = cmds.getJSONObject(i);
                if (!sc.optString("cmd", "").isEmpty()) {
                    db.saveSlashCommand(sc.optString("cmd"), sc.optString("title", ""), sc.optString("prompt_template", ""));
                }
            }
        }

        JSONArray mems = snap.optJSONArray("memories");
        if (mems != null) {
            for (int i = 0; i < mems.length(); i++) {
                JSONObject mm = mems.getJSONObject(i);
                if (!mm.optString("title", "").isEmpty() && !mm.optString("content", "").isEmpty()) {
                    db.saveMemory(mm.optString("title"), mm.optString("content"), mm.optString("scope", "global"), mm.optString("mode", "always"));
                }
            }
        }

        JSONObject set = snap.optJSONObject("settings");
        if (set != null) {
            Iterator<String> sit = set.keys();
            while (sit.hasNext()) {
                String k = sit.next();
                db.setSetting(k, set.optString(k, ""));
            }
        }

        return restored.put("chats", rc).put("messages", rm).put("mcps", rmc).put("skills", rs).put("providers", rp);
    }

    private static JSONObject mergeTwoSnapshots(JSONObject localSnap, JSONObject cloudSnap) throws Exception {
        Map<String, JSONObject> byTid = new LinkedHashMap<>();
        JSONArray bothChats = new JSONArray();
        JSONArray cc = cloudSnap.optJSONArray("chats");
        JSONArray lc = localSnap.optJSONArray("chats");
        if (cc != null) for (int i = 0; i < cc.length(); i++) bothChats.put(cc.getJSONObject(i));
        if (lc != null) for (int i = 0; i < lc.length(); i++) bothChats.put(lc.getJSONObject(i));
        for (int i = 0; i < bothChats.length(); i++) {
            JSONObject ch = bothChats.getJSONObject(i);
            String tid = ch.optString("id", "");
            if (tid.isEmpty()) continue;
            JSONObject prev = byTid.get(tid);
            if (prev == null) {
                byTid.put(tid, new JSONObject(ch.toString()));
            } else {
                Map<String, JSONObject> msgMap = new LinkedHashMap<>();
                for (JSONArray ma : new JSONArray[]{prev.optJSONArray("messages"), ch.optJSONArray("messages")}) {
                    if (ma != null) {
                        for (int j = 0; j < ma.length(); j++) {
                            JSONObject m = ma.getJSONObject(j);
                            msgMap.put(m.optString("id", String.valueOf(j)), m);
                        }
                    }
                }
                List<JSONObject> mergedMsgs = new ArrayList<>(msgMap.values());
                mergedMsgs.sort((a, b) -> Double.compare(a.optDouble("created_at", 0), b.optDouble("created_at", 0)));
                if (mergedMsgs.size() > 40) mergedMsgs = mergedMsgs.subList(mergedMsgs.size() - 40, mergedMsgs.size());
                JSONObject base = (ch.optDouble("updated_at", 0) >= prev.optDouble("updated_at", 0))
                        ? new JSONObject(ch.toString()) : new JSONObject(prev.toString());
                JSONArray mArr = new JSONArray();
                for (JSONObject m : mergedMsgs) mArr.put(m);
                base.put("messages", mArr);
                byTid.put(tid, base);
            }
        }
        List<JSONObject> finalChats = new ArrayList<>(byTid.values());
        finalChats.sort((a, b) -> Double.compare(b.optDouble("updated_at", 0), a.optDouble("updated_at", 0)));
        if (finalChats.size() > 40) finalChats = finalChats.subList(0, 40);
        JSONArray chatsArr = new JSONArray();
        for (JSONObject c : finalChats) chatsArr.put(c);

        Map<String, JSONObject> mcpMap = new LinkedHashMap<>();
        for (JSONArray ma : new JSONArray[]{cloudSnap.optJSONArray("mcp_states"), localSnap.optJSONArray("mcp_states")}) {
            if (ma == null) continue;
            for (int i = 0; i < ma.length(); i++) {
                JSONObject m = new JSONObject(ma.getJSONObject(i).toString());
                String id = m.optString("id", "");
                if (id.isEmpty()) continue;
                JSONObject prev = mcpMap.get(id);
                if (prev != null && m.optString("token", "").isEmpty() && !prev.optString("token", "").isEmpty()) {
                    m.put("token", prev.optString("token", ""));
                }
                mcpMap.put(id, m);
            }
        }
        JSONArray mcpArr = new JSONArray();
        for (JSONObject m : mcpMap.values()) mcpArr.put(m);

        Map<String, JSONObject> skillMap = new LinkedHashMap<>();
        for (JSONArray sa : new JSONArray[]{cloudSnap.optJSONArray("skills"), localSnap.optJSONArray("skills")}) {
            if (sa == null) continue;
            for (int i = 0; i < sa.length(); i++) {
                JSONObject s = sa.getJSONObject(i);
                String k = s.optString("name", s.optString("id", "")).toLowerCase(Locale.US);
                if (!k.isEmpty()) skillMap.put(k, s);
            }
        }
        JSONArray skillArr = new JSONArray();
        for (JSONObject s : skillMap.values()) skillArr.put(s);

        JSONObject mergedKeys = new JSONObject();
        for (JSONObject pkSrc : new JSONObject[]{cloudSnap.optJSONObject("provider_keys"), localSnap.optJSONObject("provider_keys")}) {
            if (pkSrc == null) continue;
            Iterator<String> it = pkSrc.keys();
            while (it.hasNext()) {
                String pid = it.next();
                JSONArray srcArr = pkSrc.optJSONArray(pid);
                if (srcArr == null) continue;
                Set<String> set = new LinkedHashSet<>();
                JSONArray curArr = mergedKeys.optJSONArray(pid);
                if (curArr != null) for (int i = 0; i < curArr.length(); i++) set.add(curArr.optString(i));
                for (int i = 0; i < srcArr.length(); i++) {
                    String kv = srcArr.optString(i, "").trim();
                    if (!kv.isEmpty()) set.add(kv);
                }
                JSONArray outA = new JSONArray();
                for (String k : set) outA.put(k);
                mergedKeys.put(pid, outA);
            }
        }

        JSONObject out = new JSONObject(cloudSnap.toString());
        Iterator<String> lit = localSnap.keys();
        while (lit.hasNext()) {
            String k = lit.next();
            out.put(k, localSnap.get(k));
        }
        out.put("updated_at", System.currentTimeMillis() / 1000.0);
        out.put("chats", chatsArr);
        out.put("mcp_states", mcpArr);
        out.put("skills", skillArr);
        out.put("provider_keys", mergedKeys);
        return out;
    }

    public static JSONObject loginAndSync(JarvisDbHelper db, String email, String password, String displayName) {
        JSONObject out = new JSONObject();
        try {
            String clean = normEmail(email);
            if (!clean.contains("@") || !clean.substring(clean.indexOf('@') + 1).contains(".")) {
                return out.put("ok", false).put("error", "Enter a valid email address.");
            }
            if (password == null || password.length() < 4) {
                return out.put("ok", false).put("error", "Password must be at least 4 characters.");
            }
            String acctId = accountIdForEmail(clean);
            DerivedKeys dk = deriveKeys(clean, password);
            String url = RTDB_BASE + "/jarvis_cloud_v1/" + acctId + ".json";
            JSONObject existing = httpJson(url, "GET", null);
            JSONObject restored = new JSONObject().put("chats", 0).put("messages", 0).put("mcps", 0).put("skills", 0);
            String mode = "created";
            JSONObject finalSnap;

            if (existing != null && !existing.optString("verifier", "").isEmpty()) {
                if (!MessageDigest.isEqual(
                        existing.optString("verifier").getBytes(StandardCharsets.UTF_8),
                        dk.verifier.getBytes(StandardCharsets.UTF_8))) {
                    return out.put("ok", false).put("error", "Incorrect password for this email account.");
                }
                mode = "synced";
                JSONObject cloudSnap = decryptPayload(dk.encKey, dk.authKey, existing.optString("payload", ""));
                restored = mergeSnapshot(db, cloudSnap);
                String nameFinal = (displayName != null && !displayName.trim().isEmpty())
                        ? displayName.trim() : cloudSnap.optString("display_name", clean.split("@")[0]);
                JSONObject localSnap = exportSnapshot(db, clean, nameFinal);
                finalSnap = mergeTwoSnapshots(localSnap, cloudSnap);
            } else {
                String nameFinal = (displayName != null && !displayName.trim().isEmpty())
                        ? displayName.trim() : clean.split("@")[0];
                finalSnap = exportSnapshot(db, clean, nameFinal);
            }

            String envelope = encryptPayload(dk.encKey, dk.authKey, finalSnap);
            httpJson(url, "PUT", new JSONObject()
                    .put("v", 1)
                    .put("verifier", dk.verifier)
                    .put("updated_at", System.currentTimeMillis() / 1000.0)
                    .put("payload", envelope));

            db.setSetting("cloud_email", clean);
            db.setSetting("cloud_name", finalSnap.optString("display_name", clean.split("@")[0]));
            db.setSetting("cloud_account_id", acctId);
            db.setSetting("cloud_last_sync", String.valueOf(System.currentTimeMillis() / 1000L));
            db.setSecret("cloud_sync_auth", new JSONObject()
                    .put("email", clean)
                    .put("enc_b64", Base64.encodeToString(dk.encKey, Base64.NO_WRAP))
                    .put("auth_b64", Base64.encodeToString(dk.authKey, Base64.NO_WRAP))
                    .put("verifier", dk.verifier)
                    .toString());
            db.upsertSavedAccount(clean, db.getSetting("cloud_name", clean), "jarvis_cloud", "Email Cloud Sync", acctId, true);

            return out.put("ok", true)
                    .put("logged_in", true)
                    .put("mode", mode)
                    .put("email", clean)
                    .put("display_name", db.getSetting("cloud_name", ""))
                    .put("account_id", acctId)
                    .put("restored", restored)
                    .put("message", "Signed in as " + clean + "! Synced chats, MCPs & skills.");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public static JSONObject syncNow(JarvisDbHelper db, String op) {
        JSONObject out = new JSONObject();
        try {
            if ("logout".equalsIgnoreCase(op)) {
                db.setSetting("cloud_email", "");
                db.setSetting("cloud_account_id", "");
                db.setSecret("cloud_sync_auth", "");
                return out.put("ok", true).put("logged_in", false).put("message", "Signed out of Cloud Email Sync.");
            }
            String secRaw = db.getSecret("cloud_sync_auth");
            if (secRaw.isEmpty()) {
                return out.put("ok", false).put("error", "Sign in with Email + Password first.");
            }
            JSONObject sec = new JSONObject(secRaw);
            String email = normEmail(sec.optString("email", db.getSetting("cloud_email", "")));
            byte[] encKey = Base64.decode(sec.optString("enc_b64", ""), Base64.DEFAULT);
            byte[] authKey = Base64.decode(sec.optString("auth_b64", ""), Base64.DEFAULT);
            String verifier = sec.optString("verifier", "");
            if (email.isEmpty() || encKey.length != 32 || authKey.length != 32) {
                return out.put("ok", false).put("error", "Cloud session incomplete; sign in again.");
            }
            String acctId = accountIdForEmail(email);
            String url = RTDB_BASE + "/jarvis_cloud_v1/" + acctId + ".json";
            JSONObject existing = httpJson(url, "GET", null);
            JSONObject restored = new JSONObject().put("chats", 0).put("messages", 0).put("mcps", 0).put("skills", 0);
            JSONObject localSnap = exportSnapshot(db, email, db.getSetting("cloud_name", ""));
            JSONObject finalSnap = localSnap;

            if (existing != null && !existing.optString("payload", "").isEmpty() && ("sync".equalsIgnoreCase(op) || "pull".equalsIgnoreCase(op))) {
                JSONObject cloudSnap = decryptPayload(encKey, authKey, existing.optString("payload"));
                restored = mergeSnapshot(db, cloudSnap);
                if ("sync".equalsIgnoreCase(op)) finalSnap = mergeTwoSnapshots(localSnap, cloudSnap);
            }
            if ("sync".equalsIgnoreCase(op) || "push".equalsIgnoreCase(op)) {
                String envelope = encryptPayload(encKey, authKey, finalSnap);
                httpJson(url, "PUT", new JSONObject()
                        .put("v", 1)
                        .put("verifier", verifier)
                        .put("updated_at", System.currentTimeMillis() / 1000.0)
                        .put("payload", envelope));
            }
            db.setSetting("cloud_last_sync", String.valueOf(System.currentTimeMillis() / 1000L));
            return out.put("ok", true)
                    .put("logged_in", true)
                    .put("email", email)
                    .put("restored", restored)
                    .put("message", "Cloud synced cleanly for " + email + "!");
        } catch (Exception e) {
            try { return out.put("ok", false).put("error", String.valueOf(e.getMessage())); }
            catch (Exception ignored) { return out; }
        }
    }

    public static JSONObject getStatusJson(JarvisDbHelper db) {
        JSONObject out = new JSONObject();
        try {
            String secRaw = db.getSecret("cloud_sync_auth");
            String email = db.getSetting("cloud_email", "");
            boolean loggedIn = !email.isEmpty() && !secRaw.isEmpty();
            out.put("ok", true)
                    .put("logged_in", loggedIn)
                    .put("email", email)
                    .put("display_name", db.getSetting("cloud_name", ""))
                    .put("last_sync", db.getSetting("cloud_last_sync", ""));
        } catch (Exception ignored) {}
        return out;
    }
}
