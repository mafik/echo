package eu.mrogalski.saidit;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Storage abstraction supporting zero-permission MediaStore default storage
 * (Recordings/Echo on API 31+, Music/Echo on API 30) and custom folders chosen
 * via the Storage Access Framework (ACTION_OPEN_DOCUMENT_TREE).
 */
public final class RecordingStorage {

    private static final String TAG = "RecordingStorage";
    private static final String EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents";
    private static final String NOMEDIA_NAME = ".nomedia";
    private static final String NOMEDIA_MIME_TYPE = "application/x-nomedia";

    private RecordingStorage() {
    }

    public static final class SavedRecording {
        public final Uri uri;
        public final String displayName;
        public final String displayDirectory;
        public final Uri folderUri;
        public final long sizeBytes;
        public final boolean isSaf;
        public final String mimeType;

        public SavedRecording(Uri uri, String displayName, String displayDirectory,
                              Uri folderUri, long sizeBytes, boolean isSaf, String mimeType) {
            this.uri = uri;
            this.displayName = displayName;
            this.displayDirectory = displayDirectory;
            this.folderUri = folderUri;
            this.sizeBytes = sizeBytes;
            this.isSaf = isSaf;
            this.mimeType = (mimeType != null && !mimeType.isEmpty())
                    ? mimeType
                    : guessAudioMimeTypeFromName(displayName);
        }

        public String getExtension() {
            return extractExtension(displayName);
        }
    }

    public static final class PendingRecording {
        public final Uri uri;
        public final ParcelFileDescriptor pfd;
        public final String displayDirectory;
        public final Uri folderUri;
        public final boolean isSaf;
        public final String requestedName;
        public final String mimeType;

        PendingRecording(Uri uri, ParcelFileDescriptor pfd, String displayDirectory,
                         Uri folderUri, boolean isSaf, String requestedName, String mimeType) {
            this.uri = uri;
            this.pfd = pfd;
            this.displayDirectory = displayDirectory;
            this.folderUri = folderUri;
            this.isSaf = isSaf;
            this.requestedName = requestedName;
            this.mimeType = mimeType;
        }
    }

    public static final class RenameResult {
        public enum Status {
            SUCCESS,
            ALREADY_EXISTS,
            FAILED
        }

        public final Status status;
        public final SavedRecording recording;

        private RenameResult(Status status, SavedRecording recording) {
            this.status = status;
            this.recording = recording;
        }

        static RenameResult success(SavedRecording recording) {
            return new RenameResult(Status.SUCCESS, recording);
        }

        static RenameResult alreadyExists() {
            return new RenameResult(Status.ALREADY_EXISTS, null);
        }

        static RenameResult failed() {
            return new RenameResult(Status.FAILED, null);
        }
    }

    public static String getWavMimeType() {
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension("wav");
        return (mime != null && !mime.isEmpty()) ? mime : "audio/wav";
    }

    public static String getSafMimeTypeForExtension(String extension, String fallbackAudioMime) {
        String ext = extension.startsWith(".") ? extension.substring(1) : extension;
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.US));
        return (mime != null && !mime.isEmpty()) ? mime : fallbackAudioMime;
    }

    public static String extractExtension(String displayName) {
        if (displayName != null) {
            String lower = displayName.toLowerCase(Locale.US);
            if (lower.endsWith(".ogg")) {
                return ".ogg";
            }
            if (lower.endsWith(".wav")) {
                return ".wav";
            }
        }
        return ".wav";
    }

    public static String guessAudioMimeTypeFromName(String displayName) {
        if (".ogg".equals(extractExtension(displayName))) {
            return "audio/ogg";
        }
        return getWavMimeType();
    }

    public static String getDefaultRelativePath() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return Environment.DIRECTORY_RECORDINGS + "/Echo";
        }
        return Environment.DIRECTORY_MUSIC + "/Echo";
    }

    public static Uri getDefaultFolderDocumentUri() {
        String relativePath = getDefaultRelativePath();
        File targetDir = new File(Environment.getExternalStorageDirectory(), relativePath);
        if (targetDir.isDirectory()) {
            return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:" + relativePath);
        }
        String parentPath = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                ? Environment.DIRECTORY_RECORDINGS
                : Environment.DIRECTORY_MUSIC;
        File parentDir = new File(Environment.getExternalStorageDirectory(), parentPath);
        if (parentDir.isDirectory()) {
            return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:" + parentPath);
        }
        return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:" + relativePath);
    }

    public static Uri getCustomTreeUri(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(SaidIt.PACKAGE_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(SaidIt.STORAGE_TREE_URI_KEY, null);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Uri treeUri = Uri.parse(raw);
        if (!hasPersistedReadWritePermission(context, treeUri)) {
            Log.w(TAG, "Persisted SAF URI permission missing for " + treeUri + "; falling back to default MediaStore");
            return null;
        }
        return treeUri;
    }

    private static boolean hasPersistedReadWritePermission(Context context, Uri treeUri) {
        List<UriPermission> permissions = context.getContentResolver().getPersistedUriPermissions();
        for (UriPermission perm : permissions) {
            if (perm.getUri().equals(treeUri) && perm.isReadPermission() && perm.isWritePermission()) {
                return true;
            }
        }
        return false;
    }

    public static void setCustomTreeUri(Context context, Uri treeUri) {
        int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        context.getContentResolver().takePersistableUriPermission(treeUri, takeFlags);
        context.getSharedPreferences(SaidIt.PACKAGE_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(SaidIt.STORAGE_TREE_URI_KEY, treeUri.toString())
                .apply();
        ensureNomediaInSafTree(context, treeUri);
    }

    public static String formatTreeUriForDisplay(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && !docId.isEmpty()) {
                if (docId.startsWith("primary:")) {
                    String rest = docId.substring("primary:".length());
                    return rest.isEmpty() ? "/" : rest;
                }
                int colon = docId.indexOf(':');
                if (colon >= 0) {
                    String volume = docId.substring(0, colon);
                    String rest = docId.substring(colon + 1);
                    return rest.isEmpty() ? volume : (volume + "/" + rest);
                }
                return docId;
            }
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Could not extract tree document ID from " + treeUri, e);
        }
        String last = treeUri.getLastPathSegment();
        return (last != null && !last.isEmpty()) ? last : treeUri.toString();
    }

    public static String getDisplayDirectory(Context context) {
        Uri treeUri = getCustomTreeUri(context);
        if (treeUri != null) {
            return formatTreeUriForDisplay(treeUri);
        }
        return getDefaultRelativePath();
    }

    public static Uri getCurrentFolderUri(Context context) {
        Uri treeUri = getCustomTreeUri(context);
        if (treeUri != null) {
            return DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri));
        }
        return getDefaultFolderDocumentUri();
    }

    public static Intent createOpenDocumentTreeIntent(Context context) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        Uri initialUri = getCurrentFolderUri(context);
        if (initialUri != null) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        }
        return intent;
    }

    public static void ensureNomediaInSafTree(Context context, Uri treeUri) {
        ContentResolver resolver = context.getContentResolver();
        try {
            String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Set<String> existingNames = querySafChildDisplayNames(resolver, treeUri, treeDocId);
            if (existingNames.contains(NOMEDIA_NAME)) {
                return;
            }
            Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
            Uri created = DocumentsContract.createDocument(resolver, parentDocUri, NOMEDIA_MIME_TYPE, NOMEDIA_NAME);
            Log.d(TAG, "Created .nomedia in SAF folder: " + created);
        } catch (Exception e) {
            Log.w(TAG, "Could not ensure .nomedia in SAF tree " + treeUri, e);
        }
    }

    public static PendingRecording createPendingRecording(Context context, String rawBaseName, String extension, String audioMimeType) throws IOException {
        String baseName = sanitizeBaseName(rawBaseName);
        Uri treeUri = getCustomTreeUri(context);
        if (treeUri != null) {
            return createSafPendingRecording(context, treeUri, baseName, extension, audioMimeType);
        }
        return createMediaStorePendingRecording(context, baseName, extension, audioMimeType);
    }

    private static String sanitizeBaseName(String rawBaseName) {
        String sanitized = (rawBaseName == null ? "" : rawBaseName).trim();
        sanitized = sanitized.replace(':', '.').replace('/', '_').replace('\\', '_');
        if (sanitized.isEmpty()) {
            sanitized = "Echo";
        }
        return sanitized;
    }

    private static String pickUniqueFileName(String baseName, String extension, Set<String> existingLowerNames) {
        String candidate = baseName + extension;
        int suffix = 2;
        while (existingLowerNames.contains(candidate.toLowerCase(Locale.US))) {
            candidate = baseName + " (" + suffix + ")" + extension;
            suffix++;
        }
        return candidate;
    }

    private static Set<String> querySafChildDisplayNames(ContentResolver resolver, Uri treeScopedUri, String parentDocId) {
        Set<String> names = new HashSet<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeScopedUri, parentDocId);
        String[] projection = { DocumentsContract.Document.COLUMN_DISPLAY_NAME };
        try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
            if (cursor != null) {
                int nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                while (cursor.moveToNext()) {
                    if (nameCol >= 0) {
                        String name = cursor.getString(nameCol);
                        if (name != null) {
                            names.add(name.toLowerCase(Locale.US));
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to list SAF children for " + childrenUri, e);
        }
        return names;
    }

    private static PendingRecording createSafPendingRecording(
            Context context, Uri treeUri, String baseName, String extension, String audioMimeType) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ensureNomediaInSafTree(context, treeUri);

        String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Set<String> existingNames = querySafChildDisplayNames(resolver, treeUri, treeDocId);
        String fileName = pickUniqueFileName(baseName, extension, existingNames);

        Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
        Uri docUri;
        String safMime = getSafMimeTypeForExtension(extension, audioMimeType);
        try {
            docUri = DocumentsContract.createDocument(resolver, parentDocUri, safMime, fileName);
        } catch (SecurityException | IllegalArgumentException | FileNotFoundException e) {
            throw new IOException("Failed to create SAF document " + fileName + " in " + parentDocUri, e);
        }
        if (docUri == null) {
            throw new IOException("DocumentsContract.createDocument returned null for " + fileName);
        }

        ParcelFileDescriptor pfd;
        try {
            pfd = resolver.openFileDescriptor(docUri, "rw");
        } catch (SecurityException | FileNotFoundException e) {
            safeDeleteSafDocument(resolver, docUri);
            throw new IOException("Failed to open ParcelFileDescriptor for " + docUri, e);
        }
        if (pfd == null) {
            safeDeleteSafDocument(resolver, docUri);
            throw new IOException("openFileDescriptor returned null for " + docUri);
        }

        return new PendingRecording(
                docUri,
                pfd,
                formatTreeUriForDisplay(treeUri),
                parentDocUri,
                true,
                fileName,
                audioMimeType);
    }

    private static Set<String> queryMediaStoreDisplayNames(ContentResolver resolver, String relativePath, long excludeId) {
        Set<String> names = new HashSet<>();
        String[] projection = { MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME };
        String selection = "(" + MediaStore.Audio.Media.RELATIVE_PATH + " = ? OR "
                + MediaStore.Audio.Media.RELATIVE_PATH + " = ?)";
        String[] selectionArgs = { relativePath + "/", relativePath };
        try (Cursor cursor = resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null)) {
            if (cursor != null) {
                int idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                int nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                while (cursor.moveToNext()) {
                    if (excludeId >= 0 && idCol >= 0 && cursor.getLong(idCol) == excludeId) {
                        continue;
                    }
                    if (nameCol >= 0) {
                        String name = cursor.getString(nameCol);
                        if (name != null) {
                            names.add(name.toLowerCase(Locale.US));
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query MediaStore names in " + relativePath, e);
        }
        return names;
    }

    private static PendingRecording createMediaStorePendingRecording(
            Context context, String baseName, String extension, String audioMimeType) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String relativePath = getDefaultRelativePath();
        Set<String> existingNames = queryMediaStoreDisplayNames(resolver, relativePath, -1L);
        String fileName = pickUniqueFileName(baseName, extension, existingNames);

        ContentValues values = new ContentValues();
        values.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Audio.Media.MIME_TYPE, audioMimeType);
        values.put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath);
        values.put(MediaStore.Audio.Media.IS_MUSIC, 0);
        values.put(MediaStore.Audio.Media.IS_PENDING, 1);

        Uri uri;
        try {
            uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
        } catch (IllegalArgumentException | SecurityException e) {
            throw new IOException("Failed to insert MediaStore audio entry in " + relativePath, e);
        }
        if (uri == null) {
            throw new IOException("MediaStore insert returned null for " + relativePath + "/" + fileName);
        }

        ParcelFileDescriptor pfd;
        try {
            pfd = resolver.openFileDescriptor(uri, "rw");
        } catch (SecurityException | FileNotFoundException e) {
            safeDeleteMediaStore(resolver, uri);
            throw new IOException("Failed to open ParcelFileDescriptor for " + uri, e);
        }
        if (pfd == null) {
            safeDeleteMediaStore(resolver, uri);
            throw new IOException("openFileDescriptor returned null for " + uri);
        }

        return new PendingRecording(
                uri,
                pfd,
                relativePath,
                getDefaultFolderDocumentUri(),
                false,
                fileName,
                audioMimeType);
    }

    public static SavedRecording finalizeRecording(Context context, PendingRecording pending, long fallbackSizeBytes) {
        ContentResolver resolver = context.getContentResolver();
        if (!pending.isSaf) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.IS_PENDING, 0);
            try {
                resolver.update(pending.uri, values, null, null);
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear IS_PENDING on " + pending.uri, e);
            }
        }
        return queryRecordingMetadata(
                resolver,
                pending.uri,
                pending.requestedName,
                pending.displayDirectory,
                pending.folderUri,
                fallbackSizeBytes,
                pending.isSaf,
                pending.mimeType);
    }

    public static void deletePendingRecording(Context context, PendingRecording pending) {
        if (pending == null) {
            return;
        }
        if (pending.pfd != null) {
            try {
                pending.pfd.close();
            } catch (IOException ignored) {
            }
        }
        ContentResolver resolver = context.getContentResolver();
        if (pending.isSaf) {
            safeDeleteSafDocument(resolver, pending.uri);
        } else {
            safeDeleteMediaStore(resolver, pending.uri);
        }
    }

    private static void safeDeleteSafDocument(ContentResolver resolver, Uri docUri) {
        try {
            DocumentsContract.deleteDocument(resolver, docUri);
        } catch (Exception e) {
            Log.w(TAG, "Failed to delete SAF document " + docUri, e);
        }
    }

    private static void safeDeleteMediaStore(ContentResolver resolver, Uri uri) {
        try {
            resolver.delete(uri, null, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to delete MediaStore entry " + uri, e);
        }
    }

    private static SavedRecording queryRecordingMetadata(
            ContentResolver resolver,
            Uri uri,
            String fallbackName,
            String displayDirectory,
            Uri folderUri,
            long fallbackSizeBytes,
            boolean isSaf,
            String mimeType) {
        String name = fallbackName;
        long size = fallbackSizeBytes;
        String[] projection = { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        try (Cursor cursor = resolver.query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameCol >= 0) {
                    String queriedName = cursor.getString(nameCol);
                    if (queriedName != null && !queriedName.isEmpty()) {
                        name = queriedName;
                    }
                }
                int sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                    size = cursor.getLong(sizeCol);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query metadata for " + uri, e);
        }
        return new SavedRecording(uri, name, displayDirectory, folderUri, size, isSaf, mimeType);
    }

    public static RenameResult renameRecording(Context context, SavedRecording recording, String cleanBaseName) {
        String targetName = cleanBaseName + recording.getExtension();
        if (targetName.equals(recording.displayName)) {
            return RenameResult.success(recording);
        }
        ContentResolver resolver = context.getContentResolver();
        if (recording.isSaf) {
            return renameSafRecording(resolver, recording, targetName);
        }
        return renameMediaStoreRecording(resolver, recording, targetName);
    }

    private static RenameResult renameSafRecording(ContentResolver resolver, SavedRecording recording, String targetName) {
        try {
            String parentDocId = DocumentsContract.getDocumentId(recording.folderUri);
            Set<String> siblings = querySafChildDisplayNames(resolver, recording.uri, parentDocId);
            String targetLower = targetName.toLowerCase(Locale.US);
            String currentLower = recording.displayName.toLowerCase(Locale.US);
            if (!targetLower.equals(currentLower) && siblings.contains(targetLower)) {
                return RenameResult.alreadyExists();
            }

            Uri newUri = DocumentsContract.renameDocument(resolver, recording.uri, targetName);
            if (newUri == null) {
                return RenameResult.failed();
            }
            SavedRecording updated = queryRecordingMetadata(
                    resolver,
                    newUri,
                    targetName,
                    recording.displayDirectory,
                    recording.folderUri,
                    recording.sizeBytes,
                    true,
                    recording.mimeType);
            return RenameResult.success(updated);
        } catch (Exception e) {
            Log.e(TAG, "Failed to rename SAF recording " + recording.uri + " to " + targetName, e);
            return RenameResult.failed();
        }
    }

    private static RenameResult renameMediaStoreRecording(ContentResolver resolver, SavedRecording recording, String targetName) {
        try {
            long currentId = ContentUris.parseId(recording.uri);
            Set<String> siblings = queryMediaStoreDisplayNames(resolver, recording.displayDirectory, currentId);
            if (siblings.contains(targetName.toLowerCase(Locale.US))) {
                return RenameResult.alreadyExists();
            }

            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, targetName);
            int updatedRows = resolver.update(recording.uri, values, null, null);
            if (updatedRows <= 0) {
                return RenameResult.failed();
            }
            SavedRecording updated = queryRecordingMetadata(
                    resolver,
                    recording.uri,
                    targetName,
                    recording.displayDirectory,
                    recording.folderUri,
                    recording.sizeBytes,
                    false,
                    recording.mimeType);
            return RenameResult.success(updated);
        } catch (Exception e) {
            Log.e(TAG, "Failed to rename MediaStore recording " + recording.uri + " to " + targetName, e);
            return RenameResult.failed();
        }
    }

    public static void openFolder(Context context, Uri folderUri) {
        if (folderUri == null) {
            Toast.makeText(context, R.string.cannot_open_folder, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean isTreeUri = DocumentsContract.isTreeUri(folderUri);

        // Only attach FLAG_GRANT_READ_URI_PERMISSION when Echo holds a SAF tree grant;
        // on MediaStore-mode ExternalStorageProvider URIs Echo holds no URI grant, so
        // passing that flag causes ActivityManager to throw SecurityException before
        // launching DocumentsUI (which already has MANAGE_DOCUMENTS).
        if (isTreeUri && tryStartFolderView(context, folderUri, DocumentsContract.Document.MIME_TYPE_DIR, true)) {
            return;
        }
        if (tryStartFolderView(context, folderUri, DocumentsContract.Document.MIME_TYPE_DIR, false)) {
            return;
        }
        if (isTreeUri && tryStartFolderView(context, folderUri, null, true)) {
            return;
        }
        if (tryStartFolderView(context, folderUri, null, false)) {
            return;
        }
        Uri rootUri = DocumentsContract.buildRootUri(EXTERNAL_STORAGE_AUTHORITY, "primary");
        if (tryStartFolderView(context, rootUri, DocumentsContract.Root.MIME_TYPE_ITEM, false)) {
            return;
        }

        Toast.makeText(context, R.string.cannot_open_folder, Toast.LENGTH_SHORT).show();
    }

    private static boolean tryStartFolderView(Context context, Uri uri, String mimeType, boolean grantRead) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        if (mimeType != null) {
            intent.setDataAndType(uri, mimeType);
        } else {
            intent.setData(uri);
        }
        if (grantRead) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "Failed to open folder uri=" + uri + " mime=" + mimeType + " grantRead=" + grantRead, e);
            return false;
        }
    }
}
