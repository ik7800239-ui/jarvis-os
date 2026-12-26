package com.israil.jarvisos.media;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Pure-Java zero-dependency .tar.bz2 extractor for Sherpa-ONNX / Piper / Kokoro
 * offline neural voice archives on Android (avoids relying on external bzip2 binaries).
 */
public final class TarBz2Extractor {

    private TarBz2Extractor() {}

    public static void extractTarBz2(File tarBz2File, File destDir) throws IOException {
        if (tarBz2File == null || !tarBz2File.isFile()) {
            throw new IOException("Archive not found: " + tarBz2File);
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Cannot create target dir: " + destDir);
        }
        String canonicalDest = destDir.getCanonicalPath();
        if (!canonicalDest.endsWith(File.separator)) {
            canonicalDest += File.separator;
        }
        try (InputStream fis = new BufferedInputStream(new FileInputStream(tarBz2File), 65536);
             BZip2Stream bzIn = new BZip2Stream(fis)) {
            extractTar(bzIn, destDir, canonicalDest);
        }
    }

    private static void extractTar(InputStream tarIn, File destDir, String canonicalDest) throws IOException {
        byte[] header = new byte[512];
        byte[] ioBuf = new byte[32768];
        String nextLongName = null;
        while (true) {
            int n = readFully(tarIn, header, 0, 512);
            if (n == 0) break;
            if (n < 512) throw new IOException("Truncated tar header");
            boolean allZero = true;
            for (int i = 0; i < 512; i++) {
                if (header[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) break;

            String name = readTarString(header, 0, 100);
            String prefix = readTarString(header, 345, 155);
            if (!prefix.isEmpty() && nextLongName == null) {
                name = prefix + "/" + name;
            }
            if (nextLongName != null) {
                name = nextLongName;
                nextLongName = null;
            }
            byte typeFlag = header[156];
            long size = parseOctal(header, 124, 12);

            if (typeFlag == 'L') {
                byte[] longBytes = readExactBytes(tarIn, size);
                skipPadding(tarIn, size);
                int end = longBytes.length;
                while (end > 0 && longBytes[end - 1] == 0) end--;
                nextLongName = new String(longBytes, 0, end, StandardCharsets.UTF_8);
                continue;
            }
            if (typeFlag == 'x' || typeFlag == 'g') {
                // Skip PAX extended attributes cleanly
                skipExact(tarIn, size);
                skipPadding(tarIn, size);
                continue;
            }

            String cleanName = sanitizeRelPath(name);
            File outFile = cleanName.isEmpty() ? destDir : new File(destDir, cleanName);
            String canonicalOut = outFile.getCanonicalPath();
            if (!cleanName.isEmpty()
                    && !canonicalOut.equals(canonicalDest.substring(0, canonicalDest.length() - 1))
                    && !canonicalOut.startsWith(canonicalDest)) {
                throw new IOException("Unsafe tar entry path: " + name);
            }

            if (typeFlag == '5' || name.endsWith("/")) {
                if (!outFile.exists() && !outFile.mkdirs()) {
                    throw new IOException("Failed to create directory: " + outFile);
                }
                skipExact(tarIn, size);
                skipPadding(tarIn, size);
                continue;
            }

            if (typeFlag == '0' || typeFlag == 0) {
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Failed to create parent dir: " + parent);
                }
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    long remaining = size;
                    while (remaining > 0) {
                        int want = (int) Math.min(ioBuf.length, remaining);
                        int got = tarIn.read(ioBuf, 0, want);
                        if (got < 0) throw new IOException("Unexpected EOF inside tar entry: " + name);
                        fos.write(ioBuf, 0, got);
                        remaining -= got;
                    }
                }
                skipPadding(tarIn, size);
            } else {
                // Skip symlinks / metadata headers
                skipExact(tarIn, size);
                skipPadding(tarIn, size);
            }
        }
    }

    private static String sanitizeRelPath(String raw) {
        if (raw == null) return "";
        String p = raw.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (".".equals(p)) return "";
        return p;
    }

    private static int readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int got = in.read(dst, off + total, len - total);
            if (got < 0) break;
            total += got;
        }
        return total;
    }

    private static byte[] readExactBytes(InputStream in, long len) throws IOException {
        if (len > 4 * 1024 * 1024) throw new IOException("Metadata entry too large: " + len);
        byte[] buf = new byte[(int) len];
        int got = readFully(in, buf, 0, buf.length);
        if (got < buf.length) throw new IOException("Unexpected EOF reading tar metadata");
        return buf;
    }

    private static void skipExact(InputStream in, long bytes) throws IOException {
        byte[] scratch = new byte[8192];
        long rem = bytes;
        while (rem > 0) {
            int got = in.read(scratch, 0, (int) Math.min(scratch.length, rem));
            if (got < 0) throw new IOException("Unexpected EOF skipping tar entry");
            rem -= got;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long mod = size % 512L;
        if (mod != 0) skipExact(in, 512L - mod);
    }

    private static String readTarString(byte[] buf, int off, int len) {
        int end = off;
        int limit = off + len;
        while (end < limit && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long parseOctal(byte[] buf, int off, int len) {
        int i = off;
        int end = off + len;
        while (i < end && (buf[i] == ' ' || buf[i] == 0)) i++;
        long val = 0L;
        while (i < end && buf[i] >= '0' && buf[i] <= '7') {
            val = (val << 3) | (buf[i] - '0');
            i++;
        }
        return val;
    }

    /** Streaming BZip2 decompressor supporting multi-block & concatenated streams. */
    public static final class BZip2Stream extends InputStream {
        private static final int MAX_ALPHA_SIZE = 258;
        private static final int MAX_CODE_LEN = 23;
        private static final int MAX_SELECTORS = 2 + (900000 / 50);
        private static final int N_GROUPS = 6;
        private static final int G_SIZE = 50;

        private final InputStream in;
        private int bsBuff = 0;
        private int bsLive = 0;
        private boolean eof = false;

        private int blockSize100k = 0;
        private final boolean[] inUse = new boolean[256];
        private final byte[] seqToUnseq = new byte[256];
        private int nInUse = 0;

        private final byte[] selector = new byte[MAX_SELECTORS];
        private final byte[] selectorMtf = new byte[MAX_SELECTORS];
        private final int[][] limit = new int[N_GROUPS][MAX_CODE_LEN];
        private final int[][] base = new int[N_GROUPS][MAX_CODE_LEN];
        private final int[][] perm = new int[N_GROUPS][MAX_CODE_LEN == 23 ? MAX_ALPHA_SIZE : MAX_ALPHA_SIZE];
        private final int[] minLens = new int[N_GROUPS];

        private int[] tt;
        private int nblock = -1;
        private int suCount = 0;
        private int suCh2 = -1;
        private int suChPrev = -1;
        private int suTPos = 0;
        private int suI2 = 0;
        private int suJ2 = 0;
        private int rleState = 0; // 0 = need init / next byte, 1 = emitting run
        private int currentChar = -1;

        public BZip2Stream(InputStream in) throws IOException {
            this.in = in;
            if (!initNextStream()) {
                eof = true;
            }
        }

        private int readByteSafe() throws IOException {
            int b = in.read();
            return b;
        }

        private int bsR(int n) throws IOException {
            int buff = bsBuff;
            int live = bsLive;
            while (live < n) {
                int ch = in.read();
                if (ch < 0) throw new IOException("Unexpected EOF in BZip2 stream");
                buff = (buff << 8) | (ch & 0xff);
                live += 8;
            }
            bsLive = live - n;
            bsBuff = buff;
            return (buff >> bsLive) & ((1 << n) - 1);
        }

        private int bsGetBit() throws IOException {
            return bsR(1);
        }

        private int bsGetInt() throws IOException {
            return (((((bsR(8) << 8) | bsR(8)) << 8) | bsR(8)) << 8) | bsR(8);
        }

        private boolean initNextStream() throws IOException {
            bsBuff = 0;
            bsLive = 0;
            int b0 = readByteSafe();
            if (b0 < 0) return false;
            int b1 = readByteSafe();
            int b2 = readByteSafe();
            int b3 = readByteSafe();
            if (b0 != 'B' || b1 != 'Z' || b2 != 'h' || b3 < '1' || b3 > '9') {
                throw new IOException("Not a valid BZip2 header");
            }
            blockSize100k = b3 - '0';
            int maxAlloc = blockSize100k * 100000;
            if (tt == null || tt.length < maxAlloc) {
                tt = new int[maxAlloc];
            }
            return initBlock();
        }

        private boolean initBlock() throws IOException {
            while (true) {
                long magic = 0;
                for (int i = 0; i < 6; i++) {
                    magic = (magic << 8) | bsR(8);
                }
                if (magic == 0x177245385090L) {
                    // End of stream: skip 32-bit combined CRC, check concatenated stream
                    bsGetInt();
                    if (initNextStream()) {
                        return true;
                    }
                    eof = true;
                    return false;
                }
                if (magic != 0x314159265359L) {
                    throw new IOException(String.format("Bad BZip2 block magic: 0x%012X", magic));
                }
                bsGetInt(); // block CRC
                boolean randomised = bsGetBit() == 1;
                if (randomised) {
                    throw new IOException("Randomised BZip2 blocks are unsupported");
                }
                int origPtr = bsR(24);
                getAndMoveToFrontDecode(origPtr);
                return true;
            }
        }

        private void recvDecodingTables(int[] nGroupsOut, int[] nSelectorsOut, byte[][] lenTable) throws IOException {
            int inUse16 = bsR(16);
            for (int i = 0; i < 256; i++) inUse[i] = false;
            for (int i = 0; i < 16; i++) {
                if ((inUse16 & (1 << (15 - i))) != 0) {
                    int row = bsR(16);
                    int baseIdx = i * 16;
                    for (int j = 0; j < 16; j++) {
                        if ((row & (1 << (15 - j))) != 0) {
                            inUse[baseIdx + j] = true;
                        }
                    }
                }
            }
            nInUse = 0;
            for (int i = 0; i < 256; i++) {
                if (inUse[i]) {
                    seqToUnseq[nInUse++] = (byte) i;
                }
            }
            if (nInUse == 0) throw new IOException("Invalid BZip2 alphabet size");
            int alphaSize = nInUse + 2;

            int nGroups = bsR(3);
            int nSelectors = bsR(15);
            if (nGroups < 2 || nGroups > N_GROUPS || nSelectors < 1 || nSelectors > MAX_SELECTORS) {
                throw new IOException("Invalid BZip2 groups/selectors");
            }
            nGroupsOut[0] = nGroups;
            nSelectorsOut[0] = nSelectors;

            for (int i = 0; i < nSelectors; i++) {
                int j = 0;
                while (bsGetBit() == 1) {
                    j++;
                    if (j >= nGroups) throw new IOException("Selector value out of range");
                }
                selectorMtf[i] = (byte) j;
            }

            byte[] pos = new byte[N_GROUPS];
            for (int v = 0; v < nGroups; v++) pos[v] = (byte) v;
            for (int i = 0; i < nSelectors; i++) {
                int v = selectorMtf[i] & 0xff;
                byte tmp = pos[v];
                while (v > 0) {
                    pos[v] = pos[v - 1];
                    v--;
                }
                pos[0] = tmp;
                selector[i] = tmp;
            }

            for (int t = 0; t < nGroups; t++) {
                int curr = bsR(5);
                byte[] lenT = lenTable[t];
                for (int i = 0; i < alphaSize; i++) {
                    while (bsGetBit() == 1) {
                        curr += (bsGetBit() == 1) ? -1 : 1;
                    }
                    lenT[i] = (byte) curr;
                }
            }

            for (int t = 0; t < nGroups; t++) {
                int minLen = 32;
                int maxLen = 0;
                byte[] lenT = lenTable[t];
                for (int i = 0; i < alphaSize; i++) {
                    int l = lenT[i] & 0xff;
                    if (l > maxLen) maxLen = l;
                    if (l < minLen) minLen = l;
                }
                hbCreateDecodeTables(limit[t], base[t], perm[t], lenT, minLen, maxLen, alphaSize);
                minLens[t] = minLen;
            }
        }

        private static void hbCreateDecodeTables(int[] limit, int[] base, int[] perm,
                                                 byte[] length, int minLen, int maxLen, int alphaSize) {
            int pp = 0;
            for (int i = minLen; i <= maxLen; i++) {
                for (int j = 0; j < alphaSize; j++) {
                    if ((length[j] & 0xff) == i) {
                        perm[pp++] = j;
                    }
                }
            }
            for (int i = 0; i < MAX_CODE_LEN; i++) {
                base[i] = 0;
                limit[i] = 0;
            }
            for (int i = 0; i < alphaSize; i++) {
                base[(length[i] & 0xff) + 1]++;
            }
            for (int i = 1; i < MAX_CODE_LEN; i++) {
                base[i] += base[i - 1];
            }
            int vec = 0;
            for (int i = minLen; i <= maxLen; i++) {
                vec += (base[i + 1] - base[i]);
                limit[i] = vec - 1;
                vec <<= 1;
            }
            for (int i = minLen + 1; i <= maxLen; i++) {
                base[i] = ((limit[i - 1] + 1) << 1) - base[i];
            }
        }

        private void getAndMoveToFrontDecode(int origPtr) throws IOException {
            int[] nGroupsOut = new int[1];
            int[] nSelectorsOut = new int[1];
            byte[][] lenTable = new byte[N_GROUPS][MAX_ALPHA_SIZE];
            recvDecodingTables(nGroupsOut, nSelectorsOut, lenTable);

            int eob = nInUse + 1;
            int limitLast = blockSize100k * 100000;
            int[] unzftab = new int[256];
            byte[] yy = new byte[256];
            for (int i = 0; i < 256; i++) yy[i] = (byte) i;

            int lastShadow = -1;
            int groupNo = -1;
            int groupPos = 0;
            int zt = 0;
            int zn = minLens[0];
            int[] gLimit = limit[0];
            int[] gBase = base[0];
            int[] gPerm = perm[0];

            while (true) {
                if (groupPos == 0) {
                    groupNo++;
                    if (groupNo >= nSelectorsOut[0]) throw new IOException("Corrupt selector index");
                    zt = selector[groupNo] & 0xff;
                    gLimit = limit[zt];
                    gBase = base[zt];
                    gPerm = perm[zt];
                    zn = minLens[zt];
                    groupPos = G_SIZE;
                }
                groupPos--;

                int zvec = bsR(zn);
                int curLen = zn;
                while (zvec > gLimit[curLen]) {
                    curLen++;
                    zvec = (zvec << 1) | bsGetBit();
                }
                int nextSym = gPerm[zvec - gBase[curLen]];

                if (nextSym == eob) break;

                if (nextSym == 0 || nextSym == 1) {
                    int s = -1;
                    int n = 1;
                    while (true) {
                        if (nextSym == 0) s += n;
                        else if (nextSym == 1) s += (n << 1);
                        else break;

                        if (groupPos == 0) {
                            groupNo++;
                            if (groupNo >= nSelectorsOut[0]) throw new IOException("Corrupt selector index");
                            zt = selector[groupNo] & 0xff;
                            gLimit = limit[zt];
                            gBase = base[zt];
                            gPerm = perm[zt];
                            zn = minLens[zt];
                            groupPos = G_SIZE;
                        }
                        groupPos--;
                        n <<= 1;

                        zvec = bsR(zn);
                        curLen = zn;
                        while (zvec > gLimit[curLen]) {
                            curLen++;
                            zvec = (zvec << 1) | bsGetBit();
                        }
                        nextSym = gPerm[zvec - gBase[curLen]];
                    }
                    s++;
                    int ch = seqToUnseq[yy[0] & 0xff] & 0xff;
                    unzftab[ch] += s;
                    if (lastShadow + s >= limitLast) throw new IOException("BZip2 block overflow");
                    while (s-- > 0) {
                        tt[++lastShadow] = ch;
                    }
                    if (nextSym == eob) break;
                }

                // Regular MTF symbol: nextSym - 1
                int mtfIdx = nextSym - 1;
                if (mtfIdx < 0 || mtfIdx >= 256) throw new IOException("Corrupt MTF index: " + mtfIdx);
                byte tmp = yy[mtfIdx];
                System.arraycopy(yy, 0, yy, 1, mtfIdx);
                yy[0] = tmp;
                int ch = seqToUnseq[tmp & 0xff] & 0xff;
                unzftab[ch]++;
                if (++lastShadow >= limitLast) throw new IOException("BZip2 block overflow");
                tt[lastShadow] = ch;
            }

            if (origPtr < 0 || origPtr > lastShadow) {
                throw new IOException("Invalid origPtr in BZip2 block: " + origPtr);
            }

            // Build inverse BWT permutation links
            int[] cftab = new int[257];
            cftab[0] = 0;
            for (int i = 1; i <= 256; i++) cftab[i] = cftab[i - 1] + unzftab[i - 1];
            for (int i = 0; i <= lastShadow; i++) {
                int ch = tt[i] & 0xff;
                tt[cftab[ch]] |= (i << 8);
                cftab[ch]++;
            }

            nblock = lastShadow + 1;
            suTPos = tt[origPtr] >> 8;
            suCount = 0;
            suCh2 = -1;
            suChPrev = -1;
            suI2 = 0;
            suJ2 = 0;
            rleState = 0;
            currentChar = -1;
        }

        private int nextBlockByte() throws IOException {
            while (true) {
                if (suI2 >= nblock) {
                    if (!initBlock()) {
                        return -1;
                    }
                    continue;
                }
                suChPrev = suCh2;
                int packed = tt[suTPos];
                suCh2 = packed & 0xff;
                suTPos = packed >> 8;
                suI2++;
                return suCh2;
            }
        }

        @Override
        public int read() throws IOException {
            if (eof) return -1;
            while (true) {
                if (rleState == 1) {
                    if (suJ2 > 0) {
                        suJ2--;
                        return currentChar;
                    }
                    rleState = 0;
                    suCount = 0;
                }

                int b = nextBlockByte();
                if (b < 0) {
                    eof = true;
                    return -1;
                }

                if (b == suChPrev) {
                    suCount++;
                    if (suCount == 4) {
                        int runLen = nextBlockByte();
                        if (runLen < 0) {
                            throw new IOException("Unexpected EOF in RLE1 length");
                        }
                        currentChar = b;
                        suJ2 = runLen;
                        rleState = 1;
                        return b;
                    }
                    return b;
                } else {
                    suCount = 1;
                    return b;
                }
            }
        }

        @Override
        public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            int total = 0;
            while (total < len) {
                int c = read();
                if (c < 0) break;
                dst[off + total] = (byte) c;
                total++;
            }
            return total == 0 ? -1 : total;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
