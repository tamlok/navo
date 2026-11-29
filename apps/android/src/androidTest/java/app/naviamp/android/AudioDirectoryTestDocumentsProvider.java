package app.naviamp.android;

import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Separate test-APK process: uses only Android/Java, not the target APK's Kotlin runtime. */
public final class AudioDirectoryTestDocumentsProvider extends DocumentsProvider {
    public static final String AUTHORITY = "app.naviamp.android.audio-directory-fixture";
    public static final int GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] ROOT_COLUMNS = {Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES};
    private static final String[] DOCUMENT_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS};
    private static final class Entry {
        final String id, parent, name, mime;
        final File bytes;
        Entry(String id, String parent, String name, String mime, File bytes) {
            this.id = id; this.parent = parent; this.name = name; this.mime = mime; this.bytes = bytes;
        }
    }
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final AtomicInteger openDescriptors = new AtomicInteger();
    private boolean duplicateCreate, duplicateRename, failQueries, pipeReads;
    private File storage;

    @Override public boolean onCreate() {
        storage = new File(getContext().getFilesDir(), "audio-directory-provider");
        require(storage.isDirectory() || storage.mkdirs(), "Cannot create fixture directory");
        return true;
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        switch (method) {
            case "newTree": {
                Entry root = createEntry(null, "Fixture " + UUID.randomUUID(), Document.MIME_TYPE_DIR);
                android.net.Uri tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, root.id);
                long identity = Binder.clearCallingIdentity();
                try {
                    getContext().grantUriPermission(Objects.requireNonNull(arg), tree,
                        GRANT_FLAGS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                } finally { Binder.restoreCallingIdentity(identity); }
                Bundle result = new Bundle(); result.putString("tree", tree.toString()); return result;
            }
            case "duplicateCreate": duplicateCreate = true; break;
            case "duplicateRename": duplicateRename = true; break;
            case "failQueries": failQueries = extras.getBoolean("enabled"); break;
            case "pipeReads": pipeReads = extras.getBoolean("enabled"); break;
            case "stats": { Bundle result = new Bundle(); result.putInt("openDescriptors", openDescriptors.get()); return result; }
            case "removeTree": removeTree(arg); break;
            default: return super.call(method, arg, extras);
        }
        return Bundle.EMPTY;
    }

    @Override public synchronized Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        for (Entry root : entries.values()) if (root.parent == null) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : cursor.getColumnNames()) {
                Object value = null;
                if (Root.COLUMN_ROOT_ID.equals(column) || Root.COLUMN_DOCUMENT_ID.equals(column)) value = root.id;
                else if (Root.COLUMN_TITLE.equals(column)) value = root.name;
                else if (Root.COLUMN_FLAGS.equals(column)) value = Root.FLAG_SUPPORTS_CREATE | Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_IS_CHILD;
                else if (Root.COLUMN_MIME_TYPES.equals(column)) value = "*/*";
                row.add(value);
            }
        }
        return cursor;
    }

    @Override public synchronized Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        require(!failQueries, "Fixture volume unavailable");
        MatrixCursor cursor = new MatrixCursor(projection == null ? DOCUMENT_COLUMNS : projection);
        addEntry(cursor, entry(id)); return cursor;
    }
    @Override public synchronized Cursor queryChildDocuments(String id, String[] projection, String sortOrder) throws FileNotFoundException {
        require(!failQueries, "Fixture volume unavailable");
        require(Document.MIME_TYPE_DIR.equals(entry(id).mime), "Not a directory");
        MatrixCursor cursor = new MatrixCursor(projection == null ? DOCUMENT_COLUMNS : projection);
        for (Entry value : entries.values()) if (id.equals(value.parent)) addEntry(cursor, value);
        return cursor;
    }
    @Override public synchronized boolean isChildDocument(String parent, String id) {
        for (Entry current = entries.get(id); current != null; current = entries.get(current.parent))
            if (current.id.equals(parent)) return true;
        return false;
    }
    @Override public synchronized String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        require(Document.MIME_TYPE_DIR.equals(entry(parent).mime), "Not a directory");
        if (duplicateCreate && !Document.MIME_TYPE_DIR.equals(mime)) {
            duplicateCreate = false;
            writeForeign(createEntry(parent, name, mime).bytes);
        }
        return createEntry(parent, name, mime).id;
    }
    @Override public synchronized String renameDocument(String id, String name) throws FileNotFoundException {
        Entry original = entry(id);
        if (duplicateRename) { duplicateRename = false; writeForeign(createEntry(original.parent, name, original.mime).bytes); }
        Entry renamed = createEntry(original.parent, name, original.mime);
        require(original.bytes.renameTo(renamed.bytes), "Could not rename fixture file");
        entries.remove(id); return renamed.id;
    }
    @Override public synchronized void deleteDocument(String id) throws FileNotFoundException {
        Entry value = entry(id);
        for (Entry child : entries.values()) require(!id.equals(child.parent), "Fixture directory is not empty");
        require(value.bytes.delete() || !value.bytes.exists(), "Could not delete fixture file");
        entries.remove(id);
    }
    @Override public synchronized ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        Entry value = entry(id);
        if (pipeReads && "r".equals(mode)) {
            try {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) { out.write(new byte[]{1, 2, 3}); }
                return pipe[0];
            } catch (IOException failure) { throw new IllegalStateException(failure); }
        }
        openDescriptors.incrementAndGet();
        try {
            return ParcelFileDescriptor.open(value.bytes, ParcelFileDescriptor.parseMode(mode), new Handler(Looper.getMainLooper()),
                error -> openDescriptors.decrementAndGet());
        } catch (IOException failure) {
            openDescriptors.decrementAndGet(); throw new IllegalStateException(failure);
        }
    }
    private Entry createEntry(String parent, String name, String mime) {
        String id = UUID.randomUUID().toString(); File file = new File(storage, id);
        try { require(file.createNewFile(), "Fixture name collision"); } catch (IOException failure) { throw new IllegalStateException(failure); }
        Entry result = new Entry(id, parent, name, mime, file); entries.put(id, result); return result;
    }
    private Entry entry(String id) throws FileNotFoundException {
        Entry result = entries.get(id); if (result == null) throw new FileNotFoundException(id); return result;
    }
    private void removeTree(String id) {
        for (Entry child : new ArrayList<>(entries.values())) if (id.equals(child.parent)) removeTree(child.id);
        Entry value = entries.remove(id); if (value != null) value.bytes.delete();
    }
    private void addEntry(MatrixCursor cursor, Entry value) {
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) {
            Object cell = null;
            if (Document.COLUMN_DOCUMENT_ID.equals(column)) cell = value.id;
            else if (Document.COLUMN_DISPLAY_NAME.equals(column)) cell = value.name;
            else if (Document.COLUMN_MIME_TYPE.equals(column)) cell = value.mime;
            else if (Document.COLUMN_SIZE.equals(column)) cell = Document.MIME_TYPE_DIR.equals(value.mime) ? 0L : value.bytes.length();
            else if (Document.COLUMN_FLAGS.equals(column)) cell = Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE |
                Document.FLAG_SUPPORTS_RENAME | (Document.MIME_TYPE_DIR.equals(value.mime) ? Document.FLAG_DIR_SUPPORTS_CREATE : 0);
            row.add(cell);
        }
    }
    private static void writeForeign(File file) {
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(new byte[]{9, 8, 7}); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
}
