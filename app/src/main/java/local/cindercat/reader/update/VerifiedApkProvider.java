package local.cindercat.reader.update;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Grants read access only to the exact verified update staged in app-private cache. */
public final class VerifiedApkProvider extends ContentProvider {
    public static Uri uri(String authority, File file) {
        return new Uri.Builder().scheme("content").authority(authority)
                .appendPath(file.getName()).build();
    }

    private File file(Uri uri) throws FileNotFoundException {
        if (getContext() == null || uri.getPathSegments().size() != 1
                || !uri.getLastPathSegment().matches("cinderliber-[0-9]+\\.apk")) {
            throw new FileNotFoundException("Unknown update");
        }
        File file = new File(UpdateClient.directory(getContext()), uri.getLastPathSegment());
        if (!file.isFile()) throw new FileNotFoundException("Update is unavailable");
        return file;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "application/vnd.android.package-archive"; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Updates are read-only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] args, String order) {
        try {
            File file = file(uri);
            String[] columns = projection == null
                    ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            MatrixCursor cursor = new MatrixCursor(columns, 1);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : columns) {
                if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add("CinderLiber-update.apk");
                else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
                else row.add(null);
            }
            return cursor;
        } catch (FileNotFoundException error) {
            return null;
        }
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
}
