package eu.mrogalski.saidit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

import eu.mrogalski.StringFormat;
import eu.mrogalski.android.TimeFormat;

public class RecordingDoneDialog extends ThemedDialog {

    private static final String TAG = RecordingDoneDialog.class.getSimpleName();
    private static final String KEY_RUNTIME = "runtime";
    private static final String KEY_URI = "uri";
    private static final String KEY_DISPLAY_NAME = "display_name";
    private static final String KEY_DISPLAY_DIRECTORY = "display_directory";
    private static final String KEY_FOLDER_URI = "folder_uri";
    private static final String KEY_SIZE_BYTES = "size_bytes";
    private static final String KEY_IS_SAF = "is_saf";
    private static final String KEY_MIME_TYPE = "mime_type";

    private RecordingStorage.SavedRecording recording;
    private float runtime;
    private final TimeFormat.Result timeFormatResult = new TimeFormat.Result();

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putFloat(KEY_RUNTIME, runtime);
        if (recording != null) {
            outState.putString(KEY_URI, recording.uri.toString());
            outState.putString(KEY_DISPLAY_NAME, recording.displayName);
            outState.putString(KEY_DISPLAY_DIRECTORY, recording.displayDirectory);
            if (recording.folderUri != null) {
                outState.putString(KEY_FOLDER_URI, recording.folderUri.toString());
            }
            outState.putLong(KEY_SIZE_BYTES, recording.sizeBytes);
            outState.putBoolean(KEY_IS_SAF, recording.isSaf);
            outState.putString(KEY_MIME_TYPE, recording.mimeType);
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            if (savedInstanceState.containsKey(KEY_URI)) {
                Uri uri = Uri.parse(savedInstanceState.getString(KEY_URI));
                String displayName = savedInstanceState.getString(KEY_DISPLAY_NAME, "");
                String displayDirectory = savedInstanceState.getString(KEY_DISPLAY_DIRECTORY, "");
                String folderUriStr = savedInstanceState.getString(KEY_FOLDER_URI);
                Uri folderUri = (folderUriStr != null) ? Uri.parse(folderUriStr) : null;
                long sizeBytes = savedInstanceState.getLong(KEY_SIZE_BYTES, 0L);
                boolean isSaf = savedInstanceState.getBoolean(KEY_IS_SAF, false);
                String mimeType = savedInstanceState.getString(KEY_MIME_TYPE, null);
                recording = new RecordingStorage.SavedRecording(uri, displayName, displayDirectory, folderUri, sizeBytes, isSaf, mimeType);
            }
            if (savedInstanceState.containsKey(KEY_RUNTIME)) {
                runtime = savedInstanceState.getFloat(KEY_RUNTIME);
            }
        }
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {

        final View root = inflater.inflate(R.layout.recording_done_dialog, container);
        assert root != null;

        fixFonts(root);

        final Activity activity = getActivity();
        assert activity != null;
        if (recording == null) {
            dismissAllowingStateLoss();
            return root;
        }

        final Resources resources = activity.getResources();
        TimeFormat.naturalLanguage(resources, runtime, timeFormatResult);

        final TextView filenameView = (TextView) root.findViewById(R.id.recording_done_filename);
        filenameView.setText(recording.displayName);
        ((TextView) root.findViewById(R.id.recording_done_dirname)).setText(recording.displayDirectory);
        ((TextView) root.findViewById(R.id.recording_done_runtime)).setText(timeFormatResult.text);
        ((TextView) root.findViewById(R.id.recording_done_size)).setText(StringFormat.shortFileSize(recording.sizeBytes));

        root.findViewById(R.id.recording_done_rename).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showRenameDialog(activity, filenameView);
            }
        });

        root.findViewById(R.id.recording_done_open_dir).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                RecordingStorage.openFolder(activity, recording.folderUri);
            }
        });

        root.findViewById(R.id.recording_done_send).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent shareIntent = new Intent(Intent.ACTION_SEND);
                shareIntent.putExtra(Intent.EXTRA_STREAM, recording.uri);
                String mimeType = activity.getContentResolver().getType(recording.uri);
                shareIntent.setType(mimeType != null ? mimeType : recording.mimeType);
                shareIntent.setClipData(ClipData.newRawUri(recording.displayName, recording.uri));
                shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.send)));
                } catch (ActivityNotFoundException e) {
                    Log.w(TAG, "No activity found to share recording", e);
                }
            }
        });

        root.findViewById(R.id.recording_done_play).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(recording.uri, "audio/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(intent);
                } catch (ActivityNotFoundException e) {
                    Log.w(TAG, "No activity found to play recording", e);
                }
            }
        });

        return root;
    }

    private void showRenameDialog(final Activity activity, final TextView filenameView) {
        View dialogView = View.inflate(activity, R.layout.dialog_save_recording, null);
        final EditText fileNameInput = dialogView.findViewById(R.id.recording_name);

        String currentName = recording.displayName;
        String ext = recording.getExtension();
        String baseName = currentName.toLowerCase(Locale.US).endsWith(ext)
                ? currentName.substring(0, currentName.length() - ext.length())
                : currentName;
        fileNameInput.setText(baseName);
        fileNameInput.setSelection(0, baseName.length());

        new AlertDialog.Builder(activity)
                .setView(dialogView)
                .setPositiveButton(R.string.save, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        renameRecording(activity, filenameView, fileNameInput.getText().toString());
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void renameRecording(Activity activity, TextView filenameView, String rawInput) {
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            Toast.makeText(activity, R.string.enter_file_name, Toast.LENGTH_SHORT).show();
            return;
        }
        String ext = recording.getExtension();
        if (trimmed.toLowerCase(Locale.US).endsWith(ext)) {
            trimmed = trimmed.substring(0, trimmed.length() - ext.length()).trim();
        }
        if (trimmed.isEmpty() || trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("\0")
                || trimmed.equals(".") || trimmed.equals("..")) {
            Toast.makeText(activity, R.string.invalid_file_name, Toast.LENGTH_SHORT).show();
            return;
        }

        RecordingStorage.RenameResult result = RecordingStorage.renameRecording(activity, recording, trimmed);
        if (result.status == RecordingStorage.RenameResult.Status.SUCCESS && result.recording != null) {
            recording = result.recording;
            filenameView.setText(recording.displayName);
        } else if (result.status == RecordingStorage.RenameResult.Status.ALREADY_EXISTS) {
            Toast.makeText(activity, R.string.file_already_exists, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(activity, R.string.rename_failed, Toast.LENGTH_SHORT).show();
        }
    }

    public RecordingDoneDialog setRecording(RecordingStorage.SavedRecording recording) {
        this.recording = recording;
        return this;
    }

    public RecordingDoneDialog setRuntime(float runtime) {
        this.runtime = runtime;
        return this;
    }
}
