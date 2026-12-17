package com.xiaozhi.speaker.data;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 统一背景媒体仓：支持 SAF 树形目录（外置 SD 卡 / U 盘 / 手机存储）、单个 SAF 文件、
 * 本地文件夹、私有导入文件与内置动态壁纸/《星月夜》，统一识别图片、视频与 HTML（不支持的格式自动跳过）。
 */
public final class PhotoStore {

    public static final int KIND_IMAGE = 1;
    public static final int KIND_VIDEO = 2;
    public static final int KIND_HTML = 3;

    public static final String BUILTIN_STARRY_NIGHT = "builtin://starry_night";
    /** 默认背景：app 内置的 10 秒静音往返循环视频（前 5 秒正放 + 倒放）。 */
    public static final String BUILTIN_DEFAULT_VIDEO = "builtin://default_loop";
    public static final String ASSET_STARRY_NIGHT = "file:///android_asset/backgrounds/starry_night.html";
    public static final String ASSET_DEFAULT_VIDEO = "backgrounds/default_loop.mp4";

    private static final int MAX_SCAN_ITEMS = 500;

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(16 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    /** 媒体清单条目（路径或 SAF URI + 文件名 + 识别后的媒体类型）。 */
    public static final class MediaItem {
        public final String uri;
        public final String name;
        public final int kind;

        public MediaItem(String uri, String name, int kind) {
            this.uri = uri == null ? "" : uri;
            this.name = name == null ? "" : name;
            this.kind = kind;
        }
    }

    private PhotoStore() {
    }

    /** 判断文件名/MIME 是否属于支持的图片、视频或 HTML；不支持返回 0（自动跳过）。 */
    public static int classify(String nameOrPath, String mime) {
        if (mime != null) {
            String m = mime.trim().toLowerCase(Locale.US);
            if ("text/html".equals(m) || "application/xhtml+xml".equals(m)) {
                return KIND_HTML;
            }
            if (m.startsWith("image/") && !"image/svg+xml".equals(m)) {
                return KIND_IMAGE;
            }
            if (m.startsWith("video/")) {
                return KIND_VIDEO;
            }
        }
        if (nameOrPath == null) {
            return 0;
        }
        String clean = nameOrPath.trim();
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        int f = clean.indexOf('#');
        if (f >= 0) {
            clean = clean.substring(0, f);
        }
        String low = clean.toLowerCase(Locale.US);
        if (low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png")
                || low.endsWith(".webp") || low.endsWith(".bmp")
                || low.endsWith(".gif") || low.endsWith(".heic") || low.endsWith(".heif")) {
            return KIND_IMAGE;
        }
        if (low.endsWith(".mp4") || low.endsWith(".webm") || low.endsWith(".mkv")
                || low.endsWith(".mov") || low.endsWith(".m4v") || low.endsWith(".3gp")) {
            return KIND_VIDEO;
        }
        if (low.endsWith(".html") || low.endsWith(".htm")) {
            return KIND_HTML;
        }
        return 0;
    }

    /** 仅列举图片（向后兼容旧设置页 / FolderPickerActivity / WebApiHandler）。 */
    public static List<String> list(Context c, String folder) {
        List<MediaItem> all = listMedia(c, folder);
        List<String> out = new ArrayList<String>();
        for (MediaItem item : all) {
            if (item.kind == KIND_IMAGE) {
                out.add(item.uri);
            }
        }
        return out;
    }

    /**
     * 统一列出支持展示的背景媒体（图片 + 视频 + HTML）。
     * 支持 SAF {@code content://} 目录与文件、{@code builtin://default_loop}、{@code builtin://starry_night}、
     * {@code local://...}、{@code http(s)://...} 与传统磁盘路径。不支持的文件自动跳过。
     */
    public static List<MediaItem> listMedia(Context c, String source) {
        List<MediaItem> out = new ArrayList<MediaItem>();
        if (source == null) {
            return out;
        }
        String s = source.trim();
        if (s.length() == 0) {
            return out;
        }
        if (BUILTIN_DEFAULT_VIDEO.equalsIgnoreCase(s)) {
            out.add(new MediaItem(BUILTIN_DEFAULT_VIDEO, "默认 · 动态壁纸（静音循环）", KIND_VIDEO));
            return out;
        }
        if (BUILTIN_STARRY_NIGHT.equalsIgnoreCase(s)) {
            out.add(new MediaItem(ASSET_STARRY_NIGHT, "内置 · 梵高《星月夜》", KIND_HTML));
            return out;
        }
        if (s.startsWith("local://")) {
            if (c == null) {
                return out;
            }
            String name = s.substring("local://".length()).trim();
            if (name.length() == 0 || name.contains("/") || name.contains("\\") || name.contains("..")) {
                return out;
            }
            File f = new File(new File(c.getFilesDir(), "backgrounds"), name);
            if (f.isFile() && f.length() > 0) {
                int kind = classify(name, null);
                if (kind != 0) {
                    out.add(new MediaItem(Uri.fromFile(f).toString(), name, kind));
                }
            }
            return out;
        }
        if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("file://")) {
            int kind = classify(s, null);
            if (kind != 0) {
                out.add(new MediaItem(s, tailName(s), kind));
            }
            return out;
        }
        if (s.startsWith("content://")) {
            if (c != null) {
                scanContentUri(c, Uri.parse(s), out);
            }
            sortMedia(out);
            return out;
        }

        File target = new File(s);
        if (target.isFile() && target.length() > 0) {
            int kind = classify(target.getName(), null);
            if (kind != 0) {
                out.add(new MediaItem(target.getAbsolutePath(), target.getName(), kind));
            }
            return out;
        }
        if (target.isDirectory()) {
            scanFileDir(target, 0, out);
            sortMedia(out);
        }
        return out;
    }

    private static void scanFileDir(File dir, int depth, List<MediaItem> out) {
        if (dir == null || out.size() >= MAX_SCAN_ITEMS) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (out.size() >= MAX_SCAN_ITEMS) {
                return;
            }
            String name = f.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (f.isFile()) {
                // 0 字节文件（空壳占位图/传输失败）无法解码，直接当作不支持跳过
                if (f.length() <= 0) {
                    continue;
                }
                int kind = classify(name, null);
                if (kind != 0) {
                    out.add(new MediaItem(f.getAbsolutePath(), name, kind));
                }
            } else if (f.isDirectory() && depth == 0) {
                scanFileDir(f, 1, out);
            }
        }
    }

    private static void scanContentUri(Context c, Uri uri, List<MediaItem> out) {
        if (Build.VERSION.SDK_INT >= 21 && Api21Saf.isTree(c, uri)) {
            Api21Saf.scanTree(c, uri, out);
            return;
        }
        String name = queryDisplayName(c, uri);
        String mime = "";
        try {
            mime = c.getContentResolver().getType(uri);
        } catch (Throwable ignored) {
        }
        int kind = classify(name.length() > 0 ? name : uri.toString(), mime);
        if (kind != 0) {
            out.add(new MediaItem(uri.toString(), name.length() > 0 ? name : tailName(uri.toString()), kind));
        }
    }

    private static void sortMedia(List<MediaItem> list) {
        Collections.sort(list, new Comparator<MediaItem>() {
            @Override
            public int compare(MediaItem a, MediaItem b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
    }

    /** 查询 SAF 或通用 URI 的显示文件名（失败返回空串）。 */
    public static String queryDisplayName(Context c, Uri uri) {
        if (c == null || uri == null) {
            return "";
        }
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                int idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = cur.getString(idx);
                    return n == null ? "" : n;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cur != null) {
                try {
                    cur.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return "";
    }

    /** 格式化树形 URI 或路径的用户可读展示名。 */
    public static String friendlySourceLabel(Context c, String raw) {
        if (raw == null || raw.trim().length() == 0) {
            return "未选择";
        }
        String s = raw.trim();
        if (BUILTIN_DEFAULT_VIDEO.equalsIgnoreCase(s)) {
            return "默认 · 动态壁纸（静音循环）";
        }
        if (BUILTIN_STARRY_NIGHT.equalsIgnoreCase(s)) {
            return "内置 · 梵高《星月夜》";
        }
        if (s.startsWith("local://")) {
            return s.substring("local://".length());
        }
        if (s.startsWith("content://")) {
            Uri uri = Uri.parse(s);
            if (Build.VERSION.SDK_INT >= 21 && Api21Saf.isTree(c, uri)) {
                String docId = Api21Saf.treeDocId(uri);
                if (docId.length() > 0) {
                    int colon = docId.indexOf(':');
                    String vol = colon >= 0 ? docId.substring(0, colon) : "";
                    String rel = colon >= 0 ? docId.substring(colon + 1) : docId;
                    String prefix = "primary".equalsIgnoreCase(vol) ? "内部存储/" : (vol.length() > 0 ? "存储卡(" + vol + ")/" : "");
                    return prefix + (rel.length() == 0 ? "根目录" : tailPath(rel));
                }
            }
            String dn = queryDisplayName(c, uri);
            return dn.length() > 0 ? dn : "系统已选目录";
        }
        return tailPath(s);
    }

    private static String tailName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 && slash + 1 < path.length() ? path.substring(slash + 1) : path;
    }

    private static String tailPath(String p) {
        String[] parts = p.split("/");
        if (parts.length <= 2) {
            return p;
        }
        return "…/" + parts[parts.length - 2] + "/" + parts[parts.length - 1];
    }

    /** 旧签名保留：仅用于本地磁盘路径加载。 */
    public static Bitmap load(String path, int maxW, int maxH) {
        return loadBitmap(null, path, maxW, maxH);
    }

    /** 统一加载位图（兼容 {@code content://} SAF、{@code file://} 与普通路径），自动修正 EXIF 旋转。 */
    public static Bitmap loadBitmap(Context c, String uriOrPath, int maxW, int maxH) {
        if (uriOrPath == null || uriOrPath.trim().length() == 0) {
            return null;
        }
        int targetMax = Math.max(64, Math.max(maxW, maxH));
        String cacheKey = uriOrPath + "@" + (targetMax <= 320 ? "thumb" : "full");
        Bitmap cached = CACHE.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            decodeStreamOrFile(c, uriOrPath, o);
            int sw = Math.max(1, o.outWidth);
            int sh = Math.max(1, o.outHeight);
            int sample = 1;
            int wReq = Math.max(1, maxW);
            int hReq = Math.max(1, maxH);
            while (sw / (sample * 2) >= wReq && sh / (sample * 2) >= hReq) {
                sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            o2.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = decodeStreamOrFile(c, uriOrPath, o2);
            if (bmp == null) {
                return null;
            }
            bmp = applyExifOrientation(c, uriOrPath, bmp);
            CACHE.put(cacheKey, bmp);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 内置默认循环视频无法用 file:///android_asset 路径直接交给 MediaPlayer/MediaMetadataRetriever，
     * 必须通过 AssetFileDescriptor 打开未压缩资产。非内置来源返回 null。
     */
    public static AssetFileDescriptor openBuiltinVideoAsset(Context c, String source) throws IOException {
        if (c == null || source == null || !BUILTIN_DEFAULT_VIDEO.equalsIgnoreCase(source.trim())) {
            return null;
        }
        return c.getAssets().openFd(ASSET_DEFAULT_VIDEO);
    }

    /** 提取视频首帧（用于预览缩略图与「模糊填充」模式背景），确保及时释放解析器。 */
    public static Bitmap loadVideoFrame(Context c, String uriOrPath) {
        if (uriOrPath == null || uriOrPath.trim().length() == 0) {
            return null;
        }
        String key = "vframe:" + uriOrPath;
        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        AssetFileDescriptor afd = null;
        try {
            afd = openBuiltinVideoAsset(c, uriOrPath);
            if (afd != null) {
                mmr.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            } else if (uriOrPath.startsWith("content://") || uriOrPath.startsWith("file://")) {
                if (c == null) {
                    return null;
                }
                mmr.setDataSource(c, Uri.parse(uriOrPath));
            } else {
                mmr.setDataSource(uriOrPath);
            }
            Bitmap raw = mmr.getFrameAtTime(0L);
            if (raw == null) {
                return null;
            }
            CACHE.put(key, raw);
            return raw;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (afd != null) {
                try {
                    afd.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 读取本地或 SAF {@code content://} HTML 文件全文（上限 8MB）。 */
    public static String readUtf8Content(Context c, String uriOrPath, int maxBytes) {
        if (c == null || uriOrPath == null) {
            return null;
        }
        InputStream in = null;
        try {
            if (uriOrPath.startsWith("content://") || uriOrPath.startsWith("file://")) {
                in = c.getContentResolver().openInputStream(Uri.parse(uriOrPath));
            } else {
                in = new java.io.FileInputStream(uriOrPath);
            }
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 快速纯 Java 背景模糊（供「模糊填充」模式展示当前画面的放大柔焦衬底）：
     * 缩小到长边 {@code <= 112px} 并做两轮分离盒式模糊，全版本 API 通用且耗时低于 6 ms。
     */
    public static Bitmap makeBlurred(Bitmap src) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        int sw = Math.max(1, src.getWidth());
        int sh = Math.max(1, src.getHeight());
        float scale = 112f / Math.max(sw, sh);
        if (scale > 1f) {
            scale = 1f;
        }
        int w = Math.max(16, Math.round(sw * scale));
        int h = Math.max(16, Math.round(sh * scale));
        Bitmap scaled;
        try {
            scaled = Bitmap.createScaledBitmap(src, w, h, true);
        } catch (Throwable t) {
            return null;
        }
        Bitmap work = scaled;
        if (scaled.getConfig() != Bitmap.Config.ARGB_8888) {
            work = scaled.copy(Bitmap.Config.ARGB_8888, true);
            if (scaled != src) {
                scaled.recycle();
            }
        } else if (!scaled.isMutable() || scaled == src) {
            work = scaled.copy(Bitmap.Config.ARGB_8888, true);
            if (scaled != src) {
                scaled.recycle();
            }
        }
        if (work == null) {
            return null;
        }
        int[] pix = new int[w * h];
        int[] tmp = new int[w * h];
        work.getPixels(pix, 0, w, 0, 0, w, h);
        boxBlurPass(pix, tmp, w, h, 8);
        boxBlurPass(pix, tmp, w, h, 7);
        work.setPixels(pix, 0, w, 0, 0, w, h);
        return work;
    }

    private static void boxBlurPass(int[] pix, int[] tmp, int w, int h, int r) {
        int div = r * 2 + 1;
        // 水平模糊
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int rs = 0, gs = 0, bs = 0;
            for (int dx = -r; dx <= r; dx++) {
                int c = pix[row + Math.max(0, Math.min(w - 1, dx))];
                rs += (c >> 16) & 0xFF;
                gs += (c >> 8) & 0xFF;
                bs += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int add = pix[row + Math.min(w - 1, x + r + 1)];
                int sub = pix[row + Math.max(0, x - r)];
                rs += ((add >> 16) & 0xFF) - ((sub >> 16) & 0xFF);
                gs += ((add >> 8) & 0xFF) - ((sub >> 8) & 0xFF);
                bs += (add & 0xFF) - (sub & 0xFF);
            }
        }
        // 垂直模糊
        for (int x = 0; x < w; x++) {
            int rs = 0, gs = 0, bs = 0;
            for (int dy = -r; dy <= r; dy++) {
                int c = tmp[Math.max(0, Math.min(h - 1, dy)) * w + x];
                rs += (c >> 16) & 0xFF;
                gs += (c >> 8) & 0xFF;
                bs += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                pix[y * w + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int add = tmp[Math.min(h - 1, y + r + 1) * w + x];
                int sub = tmp[Math.max(0, y - r) * w + x];
                rs += ((add >> 16) & 0xFF) - ((sub >> 16) & 0xFF);
                gs += ((add >> 8) & 0xFF) - ((sub >> 8) & 0xFF);
                bs += (add & 0xFF) - (sub & 0xFF);
            }
        }
    }

    private static Bitmap decodeStreamOrFile(Context c, String uriOrPath, BitmapFactory.Options opts) {
        if ((uriOrPath.startsWith("content://") || uriOrPath.startsWith("file://")) && c != null) {
            ContentResolver cr = c.getContentResolver();
            try (InputStream in = cr.openInputStream(Uri.parse(uriOrPath))) {
                return in == null ? null : BitmapFactory.decodeStream(in, null, opts);
            } catch (Throwable ignored) {
                return null;
            }
        }
        String filePath = uriOrPath.startsWith("file://") ? Uri.parse(uriOrPath).getPath() : uriOrPath;
        return BitmapFactory.decodeFile(filePath, opts);
    }

    private static Bitmap applyExifOrientation(Context c, String uriOrPath, Bitmap bmp) {
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try {
            if ((uriOrPath.startsWith("content://") || uriOrPath.startsWith("file://")) && c != null) {
                if (Build.VERSION.SDK_INT >= 24) {
                    orientation = Api24Exif.read(c, Uri.parse(uriOrPath));
                }
            } else {
                ExifInterface ex = new ExifInterface(uriOrPath);
                orientation = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            }
        } catch (Throwable ignored) {
            return bmp;
        }
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                m.postRotate(90f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                m.postRotate(180f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                m.postRotate(270f);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                m.postScale(1f, -1f);
                break;
            default:
                return bmp;
        }
        try {
            Bitmap rot = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rot != bmp) {
                bmp.recycle();
            }
            return rot;
        } catch (Throwable ignored) {
            return bmp;
        }
    }

    public static void clearCache() {
        CACHE.evictAll();
    }

    private static final class Api24Exif {
        static int read(Context c, Uri uri) {
            if (Build.VERSION.SDK_INT < 24) {
                return ExifInterface.ORIENTATION_NORMAL;
            }
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    return ExifInterface.ORIENTATION_NORMAL;
                }
                ExifInterface ex = new ExifInterface(in);
                return ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } catch (Throwable ignored) {
                return ExifInterface.ORIENTATION_NORMAL;
            }
        }
    }

    private static final class Api21Saf {
        private static final String[] COLS = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };

        static boolean isTree(Context c, Uri uri) {
            if (Build.VERSION.SDK_INT < 21 || uri == null) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    if (DocumentsContract.isTreeUri(uri)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            String s = uri.toString();
            return s.contains("/tree/");
        }

        static String treeDocId(Uri treeUri) {
            if (Build.VERSION.SDK_INT < 21) {
                return "";
            }
            try {
                String id = DocumentsContract.getTreeDocumentId(treeUri);
                return id == null ? "" : id;
            } catch (Throwable ignored) {
                return "";
            }
        }

        static void scanTree(Context c, Uri treeUri, List<MediaItem> out) {
            if (Build.VERSION.SDK_INT < 21 || c == null) {
                return;
            }
            String rootId = treeDocId(treeUri);
            if (rootId.length() == 0) {
                return;
            }
            scanDocDir(c.getContentResolver(), treeUri, rootId, 0, out);
        }

        private static void scanDocDir(ContentResolver cr, Uri treeUri, String parentDocId, int depth, List<MediaItem> out) {
            if (Build.VERSION.SDK_INT < 21 || out.size() >= MAX_SCAN_ITEMS) {
                return;
            }
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
            Cursor cur = null;
            List<String> subDirs = depth == 0 ? new ArrayList<String>() : null;
            try {
                cur = cr.query(childrenUri, COLS, null, null, null);
                if (cur == null) {
                    return;
                }
                int idCol = cur.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                int nameCol = cur.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                int mimeCol = cur.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
                int sizeCol = cur.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
                while (cur.moveToNext() && out.size() < MAX_SCAN_ITEMS) {
                    String docId = idCol >= 0 ? cur.getString(idCol) : null;
                    String name = nameCol >= 0 ? cur.getString(nameCol) : "";
                    String mime = mimeCol >= 0 ? cur.getString(mimeCol) : "";
                    if (docId == null || name == null || name.startsWith(".")) {
                        continue;
                    }
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        if (subDirs != null) {
                            subDirs.add(docId);
                        }
                        continue;
                    }
                    // 0 字节空文件直接跳过，避免列表里混进永远解码失败的条目
                    if (sizeCol >= 0 && !cur.isNull(sizeCol) && cur.getLong(sizeCol) <= 0) {
                        continue;
                    }
                    int kind = classify(name, mime);
                    if (kind != 0) {
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                        out.add(new MediaItem(docUri.toString(), name, kind));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (cur != null) {
                    try {
                        cur.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (subDirs != null) {
                for (String subId : subDirs) {
                    if (out.size() >= MAX_SCAN_ITEMS) {
                        break;
                    }
                    scanDocDir(cr, treeUri, subId, 1, out);
                }
            }
        }
    }
}
