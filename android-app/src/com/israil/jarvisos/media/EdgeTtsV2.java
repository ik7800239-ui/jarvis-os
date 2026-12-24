package com.israil.jarvisos.media;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Java Zero-Key Microsoft Edge Neural TTS v2 Client (Sec-MS-GEC v2 CS64 + SHA-256).
 * Streams studio-grade Hindi / Hinglish / Indian English voiceovers + exact word-boundary timestamps
 * for real-time synced karaoke captions. Zero external dependencies.
 */
public class EdgeTtsV2 {

    public static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    public static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
    public static final String SEC_MS_GEC_VERSION = "2-" + CHROMIUM_FULL_VERSION;
    private static final double WIN_EPOCH_SEC = 11644473600.0;
    private static final SecureRandom RNG = new SecureRandom();
    private static volatile double clockSkewSec = 0.0;

    public static class WordTiming {
        public final String word;
        public final float startSec;
        public final float endSec;

        public WordTiming(String word, float startSec, float endSec) {
            this.word = word;
            this.startSec = startSec;
            this.endSec = Math.max(startSec + 0.08f, endSec);
        }
    }

    public static class EdgeAudioResult {
        public byte[] mp3Bytes = new byte[0];
        public final List<WordTiming> words = new ArrayList<>();
        public String error = "";
    }

    private static final int[] SHA256_K = {
        0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5,
        0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174,
        0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7, 0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85,
        0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2
    };
    private static final int[] SHA256_INIT_H = {
        0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A, 0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19
    };
    private static final int[] SHA256_SALT_STATE = {
        0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A, 0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2
    };
    private static final int[] SHA256_SALT_SCHED = {
        0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA, 0xA622EE8C, 0xD1DD9491, 0xC0DD25A0, 0xF9E70AB6,
        0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33, 0xD258B060, 0x72766564
    };
    private static final int SHA256_ADJUST = 0xC9DC06A7;
    private static final int SHA256_SIG0_ADJ = 0x059C0B80;
    private static final int SHA256_SIG1_ADJ = 0x000B92C0;

    private static final int[] CS64_COEFF = {
        0xE82E91B1, 0x44DE24C6, 0x3BEB65BC, 0xC89C5933, 0x8D1EC211, 0x314EF5D5, 0xE92491B1,
        0xF0A5B9D5, 0x06064CF3, 0xDA79FA60, 0xBED20560, 0x89F9C9F8, 0x35FA38C6, 0xCB49E3C6
    };
    private static final int[] CS64_OFFSET = {
        0xB32700D0, 0x88DFF51D, 0x29514038, 0xB328CBDF, 0xD405B4D5, 0x26E55F3C, 0x607801C6,
        0x82B2C1FB, 0xFA51A3DA, 0x207CC464, 0x3C3C74F3, 0xD2D14B61, 0xBB04A2C1, 0xC5626167
    };
    private static final int CS64_FACTOR = 0x82893933;
    private static final int CS64_ADJ0 = 0xF2F90B1A;
    private static final int CS64_ADJ1 = 0x0B1A0000;

    private static int rol16(int v) {
        return (v << 16) | (v >>> 16);
    }

    private static int sigma0(int v) {
        return (v >>> 7) ^ (v << 25) ^ (v >>> 18) ^ (v << 14) ^ (v >>> 3);
    }

    private static int sigma1(int v) {
        return (v >>> 17) ^ (v << 15) ^ (v >>> 19) ^ (v << 13) ^ (v >>> 10);
    }

    private static void expandSchedule(int[] w, int firstWord) {
        for (int i = firstWord; i < 64; i++) {
            w[i] = sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16];
        }
    }

    private static int[] sha256Rounds(int[] state, int[] w, int firstRound) {
        int a = state[0], b = state[1], c = state[2], d = state[3];
        int e = state[4], f = state[5], g = state[6], h = state[7];
        for (int i = firstRound; i < 64; i++) {
            int k = (i == 14 && firstRound == 14) ? SHA256_ADJUST : SHA256_K[i];
            int s1 = (e >>> 6) | (e << 26);
            int s2 = (e >>> 11) | (e << 21);
            int s3 = (e >>> 25) | (e << 7);
            int ch = (e & f) ^ ((~e) & g);
            int t1 = h + (s1 ^ s2 ^ s3) + ch + k + w[i];

            int a1 = (a >>> 2) | (a << 30);
            int a2 = (a >>> 13) | (a << 19);
            int a3 = (a >>> 22) | (a << 10);
            int maj = (a & b) ^ (a & c) ^ (b & c);
            int t2 = (a1 ^ a2 ^ a3) + maj;

            h = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        return new int[]{a, b, c, d, e, f, g, h};
    }

    private static int[] sha256Init(byte[] d7) {
        int[] w = new int[64];
        w[14] = ((d7[0] & 0xFF) << 16) | ((d7[1] & 0xFF) << 8) | (d7[2] & 0xFF);
        w[15] = ((d7[3] & 0xFF) << 24) | ((d7[4] & 0xFF) << 16) | ((d7[5] & 0xFF) << 8) | (d7[6] & 0xFF);
        for (int i = 16; i < 30; i++) {
            int val = SHA256_SALT_SCHED[i - 16];
            if (i - 2 >= 14) val += (i == 16) ? (sigma1(w[i - 2]) ^ SHA256_SIG1_ADJ) : sigma1(w[i - 2]);
            if (i - 7 >= 14) val += w[i - 7];
            if (i - 15 >= 14) val += (i == 29) ? (sigma0(w[i - 15]) ^ SHA256_SIG0_ADJ) : sigma0(w[i - 15]);
            w[i] = val;
        }
        w[30] = sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14] + SHA256_ADJUST - SHA256_K[14];
        expandSchedule(w, 31);
        int[] working = sha256Rounds(SHA256_SALT_STATE, w, 14);
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) out[i] = SHA256_INIT_H[i] + working[i];
        return out;
    }

    private static byte[] customSha256(byte[] data) {
        int totalLen = 57 + data.length;
        int padZeros = (((55 - totalLen) % 64) + 64) % 64;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(data, 7, data.length - 7);
        bos.write(0x80);
        for (int i = 0; i < padZeros; i++) bos.write(0);
        long bitLen = (long) totalLen * 8L;
        for (int s = 56; s >= 0; s -= 8) bos.write((int) ((bitLen >>> s) & 0xFF));
        byte[] padded = bos.toByteArray();

        int[] state = sha256Init(data);
        int[] w = new int[64];
        for (int off = 0; off < padded.length; off += 64) {
            for (int i = 0; i < 16; i++) {
                int p = off + i * 4;
                w[i] = ((padded[p] & 0xFF) << 24) | ((padded[p + 1] & 0xFF) << 16)
                     | ((padded[p + 2] & 0xFF) << 8) | (padded[p + 3] & 0xFF);
            }
            expandSchedule(w, 16);
            int[] working = sha256Rounds(state, w, 0);
            for (int i = 0; i < 8; i++) state[i] += working[i];
        }
        ByteBuffer out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        for (int s : state) out.putInt(s);
        return out.array();
    }

    private static int[] cs64Digest(byte[] data, byte[] digest) {
        ByteBuffer db = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN);
        int keyA = db.getInt(0) | 1;
        int keyB = db.getInt(4) | 1;
        int facA = keyA * CS64_FACTOR;
        int facB = keyB * CS64_FACTOR;

        // Build words_le4_even(b"\x00" + data)
        int rawLen = 1 + data.length;
        int pad4 = ((4 - (rawLen % 4)) % 4);
        int wordCnt = (rawLen + pad4) / 4;
        if (wordCnt % 2 != 0) wordCnt++;
        int[] dWords = new int[wordCnt];
        byte[] tmp = new byte[wordCnt * 4];
        tmp[0] = 0;
        System.arraycopy(data, 0, tmp, 1, data.length);
        ByteBuffer tb = ByteBuffer.wrap(tmp).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < wordCnt; i++) dWords[i] = tb.getInt(i * 4);

        int[] terms = new int[14 + wordCnt];
        int[] offsets = new int[14 + wordCnt];
        for (int i = 0; i < 14; i++) {
            terms[i] = CS64_COEFF[i] * ((i % 2 == 0) ? facA : facB);
            offsets[i] = CS64_OFFSET[i];
        }
        for (int i = 0; i < wordCnt; i++) {
            int w = dWords[i];
            int term = w * ((i % 2 == 0) ? keyA : keyB);
            int off = rol16(w) * ((i % 2 == 0) ? 0xEF0569FB : 0xC31713DB);
            if (i == 0) {
                term += CS64_ADJ0 * facA;
                off += CS64_ADJ1;
            }
            terms[14 + i] = term;
            offsets[14 + i] = off;
        }

        int swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int i = 0; i < terms.length; i += 2) {
            int x = terms[i], y = terms[i + 1];
            int t = rol16(offsets[i] + x);
            int q = t * 0x76F50F34;
            swapAcc += rol16(q) * 0xC3EFEA97 + q;

            t = rol16(offsets[i + 1] + y);
            q = t * 0x1881CE3C;
            swapLast = rol16(q) * 0x35BD1EC9 + q;
            swapAcc += swapLast;

            state = state * keyA + x;
            state = rol16(state) * 0xCF98B111;
            state = rol16(state) * 0x87085B9F;
            state = rol16(state) * 0x12CEB96D;
            state = rol16(state) * 0x257E1D83;
            acc += state;

            t = state * keyB + y;
            t = rol16(t) * 0xA27416F5;
            t = rol16(t) * 0xD38396FF;
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69;
            acc += state;
        }
        return new int[]{swapLast ^ state, swapAcc ^ acc};
    }

    public static String generateSecMsGecV2(double unixTsSec) {
        double ticks = unixTsSec + WIN_EPOCH_SEC;
        ticks -= (ticks % 300.0);
        long ticks100ns = Math.round(ticks * 1e7);
        String str = ticks100ns + TRUSTED_CLIENT_TOKEN;
        byte[] data = str.getBytes(StandardCharsets.US_ASCII);
        byte[] digest = customSha256(data);
        int[] cs = cs64Digest(data, digest);
        ByteBuffer cb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        cb.putInt(cs[0]).putInt(cs[1]);
        return toHexUpper(cb.array()) + "-" + toHexUpper(digest);
    }

    private static String toHexUpper(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        return sb.toString();
    }

    private static String randomMuid() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        return toHexUpper(b);
    }

    private static String edgeDateString(double unixSec) {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date((long) (unixSec * 1000.0)));
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    public static void refreshClockSkewIfNeeded() {
        try {
            URL u = new URL("https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list?trustedclienttoken=" + TRUSTED_CLIENT_TOKEN);
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(4500);
            c.setReadTimeout(4500);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            String d = c.getHeaderField("Date");
            if (d != null && !d.isEmpty()) {
                SimpleDateFormat rfc = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                Date parsed = rfc.parse(d);
                if (parsed != null) {
                    clockSkewSec = (parsed.getTime() / 1000.0) - (System.currentTimeMillis() / 1000.0);
                }
            }
            c.disconnect();
        } catch (Exception ignored) {}
    }

    public static EdgeAudioResult synthesizeMp3(String voiceName, String text, int ratePct, int pitchPct) {
        EdgeAudioResult res = new EdgeAudioResult();
        if (text == null || text.trim().isEmpty()) return res;
        String cleanVoice = (voiceName == null || voiceName.trim().isEmpty()) ? "hi-IN-MadhurNeural" : voiceName.trim();
        int rDelta = Math.max(-45, Math.min(60, ratePct - 100));
        int pDelta = Math.max(-40, Math.min(40, pitchPct - 100));
        String rateStr = (rDelta >= 0 ? "+" : "") + rDelta + "%";
        String pitchStr = (pDelta >= 0 ? "+" : "") + pDelta + "Hz";

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (attempt == 1) refreshClockSkewIfNeeded();
                double nowSec = (System.currentTimeMillis() / 1000.0) + clockSkewSec;
                String gec = generateSecMsGecV2(nowSec);
                String cid = UUID.randomUUID().toString().replace("-", "");
                String muid = randomMuid();
                String path = "/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=" + TRUSTED_CLIENT_TOKEN
                        + "&Sec-MS-GEC=" + gec + "&Sec-MS-GEC-Version=" + SEC_MS_GEC_VERSION + "&ConnectionId=" + cid;
                String host = "speech.platform.bing.com";

                try (SSLSocket sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, 443)) {
                    sock.setSoTimeout(16000);
                    sock.startHandshake();

                    byte[] wk = new byte[16];
                    RNG.nextBytes(wk);
                    String wsKey = java.util.Base64.getEncoder().encodeToString(wk);
                    StringBuilder req = new StringBuilder();
                    req.append("GET ").append(path).append(" HTTP/1.1\r\n");
                    req.append("Host: ").append(host).append("\r\n");
                    req.append("Upgrade: websocket\r\n");
                    req.append("Connection: Upgrade\r\n");
                    req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
                    req.append("Sec-WebSocket-Version: 13\r\n");
                    req.append("Pragma: no-cache\r\nCache-Control: no-cache\r\n");
                    req.append("Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n");
                    req.append("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0\r\n");
                    req.append("Accept-Language: en-US,en;q=0.9,hi;q=0.8\r\n");
                    req.append("Cookie: muid=").append(muid).append(";\r\n\r\n");

                    OutputStream os = sock.getOutputStream();
                    InputStream is = sock.getInputStream();
                    os.write(req.toString().getBytes(StandardCharsets.US_ASCII));
                    os.flush();

                    String hdrResp = readHttpHeaders(is);
                    if (!hdrResp.startsWith("HTTP/1.1 101")) {
                        res.error = "Edge WS HTTP: " + hdrResp.split("\r\n")[0];
                        if (hdrResp.contains("403") && attempt == 0) continue;
                        return res;
                    }

                    String dtStr = edgeDateString(nowSec);
                    String cfgMsg = "X-Timestamp:" + dtStr + "\r\n"
                            + "Content-Type:application/json; charset=utf-8\r\n"
                            + "Path:speech.config\r\n\r\n"
                            + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":"
                            + "{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"true\"},"
                            + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n";
                    wsSendText(os, cfgMsg);

                    String reqId = UUID.randomUUID().toString().replace("-", "");
                    String langXml = cleanVoice.startsWith("hi-") ? "hi-IN" : "en-IN";
                    String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='" + langXml + "'>"
                            + "<voice name='" + escapeXml(cleanVoice) + "'>"
                            + "<prosody pitch='" + pitchStr + "' rate='" + rateStr + "' volume='+0%'>"
                            + escapeXml(text.trim())
                            + "</prosody></voice></speak>";
                    String ssmlMsg = "X-RequestId:" + reqId + "\r\n"
                            + "Content-Type:application/ssml+xml\r\n"
                            + "X-Timestamp:" + dtStr + "Z\r\n"
                            + "Path:ssml\r\n\r\n" + ssml;
                    wsSendText(os, ssmlMsg);

                    ByteArrayOutputStream mp3Out = new ByteArrayOutputStream();
                    res.words.clear();
                    while (true) {
                        int b0 = is.read();
                        if (b0 < 0) break;
                        int b1 = is.read();
                        if (b1 < 0) break;
                        int op = b0 & 0x0F;
                        long len = b1 & 0x7F;
                        if (len == 126) {
                            byte[] lb = readExact(is, 2);
                            len = ((lb[0] & 0xFF) << 8) | (lb[1] & 0xFF);
                        } else if (len == 127) {
                            byte[] lb = readExact(is, 8);
                            len = ByteBuffer.wrap(lb).order(ByteOrder.BIG_ENDIAN).getLong();
                        }
                        if ((b1 & 0x80) != 0) readExact(is, 4);
                        byte[] payload = readExact(is, (int) len);
                        if (op == 8) break;
                        if (op == 1) {
                            String txtMsg = new String(payload, StandardCharsets.UTF_8);
                            if (txtMsg.contains("Path:audio.metadata")) {
                                parseWordBoundaries(txtMsg, res.words);
                            } else if (txtMsg.contains("Path:turn.end")) {
                                break;
                            }
                        } else if (op == 2 && payload.length >= 2) {
                            int hLen = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                            int bodyOff = 2 + hLen;
                            if (bodyOff < payload.length) {
                                mp3Out.write(payload, bodyOff, payload.length - bodyOff);
                            }
                        }
                    }
                    res.mp3Bytes = mp3Out.toByteArray();
                    if (res.mp3Bytes.length > 256) {
                        res.error = "";
                        return res;
                    }
                }
            } catch (Exception e) {
                res.error = String.valueOf(e.getMessage());
            }
        }
        return res;
    }

    private static void parseWordBoundaries(String msg, List<WordTiming> out) {
        try {
            int split = msg.indexOf("\r\n\r\n");
            if (split < 0) return;
            JSONObject obj = new JSONObject(msg.substring(split + 4).trim());
            JSONArray meta = obj.optJSONArray("Metadata");
            if (meta == null) return;
            for (int i = 0; i < meta.length(); i++) {
                JSONObject item = meta.optJSONObject(i);
                if (item == null || !"WordBoundary".equals(item.optString("Type"))) continue;
                JSONObject d = item.optJSONObject("Data");
                if (d == null) continue;
                long offset100ns = d.optLong("Offset", 0L);
                long dur100ns = d.optLong("Duration", 2500000L);
                JSONObject td = d.optJSONObject("text");
                String word = td != null ? td.optString("Text", "").trim() : "";
                if (word.isEmpty()) continue;
                float st = (float) (offset100ns / 10_000_000.0);
                float en = (float) ((offset100ns + Math.max(800000L, dur100ns)) / 10_000_000.0);
                out.add(new WordTiming(word, st, en));
            }
        } catch (Exception ignored) {}
    }

    private static String readHttpHeaders(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while ((b = is.read()) >= 0) {
            bos.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
            prev3 = prev2; prev2 = prev1; prev1 = b;
            if (bos.size() > 16384) break;
        }
        return bos.toString(StandardCharsets.US_ASCII.name());
    }

    private static void wsSendText(OutputStream os, String txt) throws Exception {
        byte[] payload = txt.getBytes(StandardCharsets.UTF_8);
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81);
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else if (payload.length < 65536) {
            frame.write(0x80 | 126);
            frame.write((payload.length >>> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            long l = payload.length;
            for (int s = 56; s >= 0; s -= 8) frame.write((int) ((l >>> s) & 0xFF));
        }
        frame.write(mask);
        byte[] masked = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        frame.write(masked);
        os.write(frame.toByteArray());
        os.flush();
    }

    private static byte[] readExact(InputStream is, int n) throws Exception {
        byte[] out = new byte[n];
        int off = 0;
        while (off < n) {
            int r = is.read(out, off, n - off);
            if (r < 0) throw new EOFException("Unexpected EOF");
            off += r;
        }
        return out;
    }
}
