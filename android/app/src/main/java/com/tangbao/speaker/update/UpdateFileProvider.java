package com.tangbao.speaker.update;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 仅用于把已校验的更新 APK 以 content:// 方式交给系统安装器（Android 7.0+ 的 FileUri 限制）。
 * 读取范围严格限制在应用私有 updates 目录，且只允许只读打开。
 */
public class UpdateFileProvider extends ContentProvider {

    public static Uri uriFor(Context c, File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(c.getPackageName() + ".updates")
                .appendPath(file.getName())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        if (f == null || !f.isFile()) {
            throw new FileNotFoundException("update file not found");
        }
        if (mode == null || !mode.startsWith("r") || mode.contains("w")) {
            throw new SecurityException("read-only provider");
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols);
        File f = resolve(uri);
        if (f == null || !f.isFile()) {
            return cursor;
        }
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = f.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = f.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    private File resolve(Uri uri) {
        if (uri == null) {
            return null;
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.length() == 0 || name.length() > 128) {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!ok) {
                return null;
            }
        }
        if (name.equals(".") || name.equals("..")) {
            return null;
        }
        Context c = getContext();
        if (c == null) {
            return null;
        }
        File dir = UpdateManager.updatesDir(c);
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile())) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
        return f;
    }
}
