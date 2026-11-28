package eu.mrogalski.saidit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.net.URLConnection;
import java.util.Locale;

import eu.mrogalski.StringFormat;
import eu.mrogalski.android.TimeFormat;

public class RecordingDoneDialog extends ThemedDialog {

    private static final String KEY_RUNTIME = "runtime";
    private static final String KEY_FILE = "file";

    private File file;
    private float runtime;
    private final TimeFormat.Result timeFormatResult = new TimeFormat.Result();

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putFloat(KEY_RUNTIME, runtime);
        outState.putString(KEY_FILE, file.getPath());
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if(savedInstanceState != null) {
            if(savedInstanceState.containsKey(KEY_FILE))
                file = new File(savedInstanceState.getString(KEY_FILE));
            if(savedInstanceState.containsKey(KEY_RUNTIME))
                runtime = savedInstanceState.getFloat(KEY_RUNTIME);
        }
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {

        final View root = inflater.inflate(R.layout.recording_done_dialog, container);
        assert root != null;

        fixFonts(root);

        final Activity activity = getActivity();
        assert activity != null;
        final Resources resources = activity.getResources();
        TimeFormat.naturalLanguage(resources, runtime, timeFormatResult);

        final TextView filenameView = (TextView) root.findViewById(R.id.recording_done_filename);
        filenameView.setText(file.getName());
        ((TextView) root.findViewById(R.id.recording_done_dirname)).setText(file.getParent());
        ((TextView) root.findViewById(R.id.recording_done_runtime)).setText(timeFormatResult.text);
        ((TextView) root.findViewById(R.id.recording_done_size)).setText(StringFormat.shortFileSize(file.length()));

        root.findViewById(R.id.recording_done_rename).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showRenameDialog(activity, filenameView);
            }
        });

        root.findViewById(R.id.recording_done_open_dir).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFolder();
            }
        });

        root.findViewById(R.id.recording_done_send).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent shareIntent = new Intent();
                shareIntent.setAction(Intent.ACTION_SEND);
                Uri fileUri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".provider", file);
                shareIntent.putExtra(Intent.EXTRA_STREAM, fileUri);
                shareIntent.setType(activity.getContentResolver().getType(fileUri)); // Get MIME type from content resolver
                shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); // Grant read permission
                startActivity(Intent.createChooser(shareIntent, "Send to"));

            }
        });

        root.findViewById(R.id.recording_done_play).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent();
                intent.setAction(android.content.Intent.ACTION_VIEW);
                Uri fileUri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".provider", file);
                intent.setDataAndType(fileUri, "audio/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); // Grant read permission
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }
        });

        return root;
    }

    private void showRenameDialog(final Activity activity, final TextView filenameView) {
        View dialogView = View.inflate(activity, R.layout.dialog_save_recording, null);
        final EditText fileNameInput = dialogView.findViewById(R.id.recording_name);

        String currentName = file.getName();
        String baseName = currentName.toLowerCase(Locale.US).endsWith(".wav")
                ? currentName.substring(0, currentName.length() - 4)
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
        if (trimmed.toLowerCase(Locale.US).endsWith(".wav")) {
            trimmed = trimmed.substring(0, trimmed.length() - 4).trim();
        }
        if (trimmed.isEmpty() || trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("\0")
                || trimmed.equals(".") || trimmed.equals("..")) {
            Toast.makeText(activity, R.string.invalid_file_name, Toast.LENGTH_SHORT).show();
            return;
        }

        String targetName = trimmed + ".wav";
        if (targetName.equals(file.getName())) {
            return;
        }

        File targetFile = new File(file.getParentFile(), targetName);
        if (targetFile.exists()) {
            Toast.makeText(activity, R.string.file_already_exists, Toast.LENGTH_SHORT).show();
            return;
        }

        if (file.renameTo(targetFile)) {
            file = targetFile;
            filenameView.setText(file.getName());
        } else {
            Toast.makeText(activity, R.string.rename_failed, Toast.LENGTH_SHORT).show();
        }
    }

    public RecordingDoneDialog setFile(File file) {
        this.file = file;
        return this;
    }

    public RecordingDoneDialog setRuntime(float runtime) {
        this.runtime = runtime;
        return this;
    }

    public void openFolder() {
        File folder = file.getParentFile();
        if (folder.exists() && folder.isDirectory()) {
            Uri uri = Uri.parse(folder.getAbsolutePath());
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "*/*");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } else {
            Log.e("OpenFolder", "Folder does not exist or is not a directory");
        }
    }


    private static boolean isExternalStorageWritable() {
        String state = Environment.getExternalStorageState();
        return Environment.MEDIA_MOUNTED.equals(state);
    }
}
