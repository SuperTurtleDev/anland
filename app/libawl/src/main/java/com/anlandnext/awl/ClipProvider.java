package com.anlandnext.awl;

import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;

/** The manifest grants access through an individual clipboard URI only. */
public final class ClipProvider extends ContentProvider {
    static File directory(Context c) { return new File(c.getCacheDir(), "awl-clipboard"); }
    static String authority(Context c) { return c.getPackageName() + ".awl.clipboard"; }
    static Uri uri(Context c, File f) {
        return new Uri.Builder().scheme("content").authority(authority(c)).appendPath(f.getName()).build();
    }
    @Override public boolean onCreate() { return true; }
    private File resolve(Uri uri) {
        Context c = getContext();
        String name = uri.getLastPathSegment();
        if (c == null || ClipFiles.type(name) == null) return null;
        File file = new File(directory(c), name);
        if (!uri.equals(uri(c, file)) || !file.isFile() || file.length() > ClipFiles.LIMIT ||
                System.currentTimeMillis() - file.lastModified() >= ClipFiles.TTL) return null;
        try { return file.equals(file.getCanonicalFile()) ? file : null; }
        catch (IOException e) { return null; }
    }
    @Override public String getType(Uri uri) {
        File file = resolve(uri);
        return file == null ? null : ClipFiles.type(file.getName());
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        if (file == null || !"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        File file = resolve(uri);
        if (file == null) return null;
        if (columns == null) columns = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor result = new MatrixCursor(columns, 1);
        MatrixCursor.RowBuilder row = result.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(file.getName());
            else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
            else row.add(null);
        }
        return result;
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String w, String[] args) { throw new UnsupportedOperationException(); }
}
