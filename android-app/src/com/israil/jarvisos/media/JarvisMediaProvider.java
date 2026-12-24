package com.israil.jarvisos.media;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Serves rendered MP4 videos, PNG images/thumbnails, chat attachments, and generated
 * workspace artifacts over `content://com.israil.jarvisos.files/...` so WebView inline
 * `<video controls>`, `<img>`, and share intents work smoothly on Android 10-15+.
 */
public class JarvisMediaProvider extends ContentProvider {

    public static final String AUTHORITY = "com.israil.jarvisos.files";

    public static Uri uriForVaultFile(String filename) {
        return Uri.parse("content://" + AUTHORITY + "/vault/" + Uri.encode(filename));
    }

    public static Uri uriForAttachment(String filename) {
        return Uri.parse("content://" + AUTHORITY + "/attachments/" + Uri.encode(filename));
    }

    public static Uri uriForWorkspaceFile(String absPath) {
        String b64 = Base64.encodeToString(
                (absPath == null ? "" : absPath).getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        return Uri.parse("content://" + AUTHORITY + "/workspace/" + b64);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        if (getContext() == null || uri == null) throw new FileNotFoundException("Invalid context/uri");
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() < 2) throw new FileNotFoundException("Invalid path");
        String rootKind = segs.get(0);
        String tail = segs.get(segs.size() - 1);
        if ("workspace".equals(rootKind)) {
            try {
                byte[] raw = Base64.decode(tail, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                String decoded = new String(raw, StandardCharsets.UTF_8);
                File cand = new File(decoded).getCanonicalFile();
                String appFiles = getContext().getFilesDir().getCanonicalPath();
                String extRoot = Environment.getExternalStorageDirectory() != null
                        ? Environment.getExternalStorageDirectory().getCanonicalPath() : "";
                String candPath = cand.getPath();
                boolean allowed = candPath.startsWith(appFiles)
                        || (!extRoot.isEmpty() && candPath.startsWith(extRoot))
                        || candPath.startsWith("/sdcard/");
                if (!allowed || !cand.isFile()) {
                    throw new FileNotFoundException("Blocked or missing workspace file: " + candPath);
                }
                return cand;
            } catch (FileNotFoundException fnf) {
                throw fnf;
            } catch (Exception e) {
                throw new FileNotFoundException("Invalid workspace token");
            }
        }
        if (tail.contains("..") || tail.contains("/")) throw new FileNotFoundException("Invalid filename");
        File dir;
        if ("attachments".equals(rootKind)) {
            dir = new File(getContext().getFilesDir(), "attachments");
        } else if ("updates".equals(rootKind)) {
            dir = new File(getContext().getFilesDir(), "updates");
        } else {
            dir = VideoRenderer2D.getVaultDir(getContext());
        }
        File f = new File(dir, tail);
        if (!f.exists()) throw new FileNotFoundException("File not found: " + tail);
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri != null ? uri.getLastPathSegment() : "";
        if (name == null) return "application/octet-stream";
        try {
            File f = resolveFile(uri);
            name = f.getName();
        } catch (Exception ignored) {}
        String low = name.toLowerCase(Locale.US);
        if (low.endsWith(".mp4") || low.endsWith(".mov") || low.endsWith(".webm")) return "video/mp4";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".wav")) return "audio/wav";
        if (low.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (low.endsWith(".deb")) return "application/vnd.debian.binary-package";
        if (low.endsWith(".zip")) return "application/zip";
        if (low.endsWith(".pdf")) return "application/pdf";
        if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html";
        if (low.endsWith(".json")) return "application/json";
        if (low.endsWith(".txt") || low.endsWith(".md") || low.endsWith(".py") || low.endsWith(".js")) return "text/plain";
        return "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveFile(uri);
            String[] cols = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor mc = new MatrixCursor(cols);
            mc.addRow(new Object[]{f.getName(), f.length()});
            return mc;
        } catch (Exception e) {
            return null;
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
