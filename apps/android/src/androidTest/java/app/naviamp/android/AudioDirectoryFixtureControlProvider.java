package app.naviamp.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

/** Test-only same-APK bootstrap. Audio operations still require the target app's persisted tree grant. */
public final class AudioDirectoryFixtureControlProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        long identity = Binder.clearCallingIdentity();
        try {
            return getContext().getContentResolver().call(Uri.parse("content://" + AudioDirectoryTestDocumentsProvider.AUTHORITY), method, arg, extras);
        } finally { Binder.restoreCallingIdentity(identity); }
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sortOrder) { throw new UnsupportedOperationException("Control calls only"); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Control calls only"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("Control calls only"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("Control calls only"); }
}
