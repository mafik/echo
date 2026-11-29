package eu.mrogalski.saidit;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.TypefaceSpan;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import eu.mrogalski.StringFormat;
import eu.mrogalski.android.TimeFormat;
import eu.mrogalski.android.Views;

public class SettingsActivity extends Activity {
    static final String TAG = SettingsActivity.class.getSimpleName();
    private static final int REQUEST_CODE_OPEN_DOCUMENT_TREE = 1001;
    private final MemoryOnClickListener memoryClickListener = new MemoryOnClickListener();
    private final QualityOnClickListener qualityClickListener = new QualityOnClickListener();
    private final AutostartOnClickListener autostartClickListener = new AutostartOnClickListener();

    private Typeface robotoCondensedBold;
    private Typeface robotoCondensedRegular;

    final WorkingDialog dialog = new WorkingDialog();

    @Override
    protected void onStart() {
        super.onStart();
        Intent intent = new Intent(this, SaidItService.class);
        bindService(intent, connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncAutostartUI();
        syncStorageUI();
    }

    @Override
    protected void onStop() {
        super.onStop();
        unbindService(connection);
    }

    SaidItService service;
    ServiceConnection connection = new ServiceConnection() {

        @Override
        public void onServiceConnected(ComponentName className,
                                       IBinder binder) {
            SaidItService.BackgroundRecorderBinder typedBinder = (SaidItService.BackgroundRecorderBinder) binder;
            service = typedBinder.getService();
            syncUI();
        }

        @Override
        public void onServiceDisconnected(ComponentName arg0) {
            service = null;
        }
    };

    final TimeFormat.Result timeFormatResult = new TimeFormat.Result();

    private long getEffectiveMemoryBytes() {
        long mem = (service != null) ? service.getMemorySize() : 0L;
        if (mem <= 0L) {
            mem = getSharedPreferences(SaidIt.PACKAGE_NAME, MODE_PRIVATE)
                    .getLong(SaidIt.AUDIO_MEMORY_SIZE_KEY, Runtime.getRuntime().maxMemory() / 4);
        }
        return mem;
    }

    private static long getLowMemoryBytes(long maxMemory) {
        return maxMemory / 4;
    }

    private static long getMediumMemoryBytes(long maxMemory) {
        return maxMemory / 2;
    }

    private static long getHighMemoryBytes(long maxMemory) {
        return (long) (maxMemory * 0.90);
    }

    private void syncUI() {
        if (service == null) {
            return;
        }
        final long maxMemory = Runtime.getRuntime().maxMemory();
        System.out.println("maxMemory = " + maxMemory);
        System.out.println("totalMemory = " + Runtime.getRuntime().totalMemory());

        ((Button) findViewById(R.id.memory_low)).setText(StringFormat.shortFileSize(getLowMemoryBytes(maxMemory)));
        ((Button) findViewById(R.id.memory_medium)).setText(StringFormat.shortFileSize(getMediumMemoryBytes(maxMemory)));
        ((Button) findViewById(R.id.memory_high)).setText(StringFormat.shortFileSize(getHighMemoryBytes(maxMemory)));

        long effectiveMemory = getEffectiveMemoryBytes();
        TimeFormat.naturalLanguage(getResources(), service.getBytesToSeconds() * effectiveMemory, timeFormatResult);
        ((TextView) findViewById(R.id.history_limit)).setText(timeFormatResult.text);

        updateQualityButtons(effectiveMemory);
        highlightButtons();
    }

    private void updateQualityButtons(long memoryBytes) {
        int lowRate = AudioPreset.OPUS_20K.resolveSampleRate();
        int highRate = AudioPreset.OPUS_64K.resolveSampleRate();
        int rawRate = AudioPreset.WAV_48K.resolveSampleRate();

        String lowDur = TimeFormat.shortDuration(memoryBytes / AudioPreset.OPUS_20K.estimatedBytesPerSecond(lowRate));
        String highDur = TimeFormat.shortDuration(memoryBytes / AudioPreset.OPUS_64K.estimatedBytesPerSecond(highRate));
        String rawDur = TimeFormat.shortDuration(memoryBytes / AudioPreset.WAV_48K.estimatedBytesPerSecond(rawRate));

        String rawTop = (rawRate == 44100) ? "WAV 44.1 kHz" : "WAV 48 kHz";

        ((Button) findViewById(R.id.quality_low)).setText(
                formatQualityButtonText("OPUS 20 kbps", getString(R.string.quality_low), lowDur));
        ((Button) findViewById(R.id.quality_high)).setText(
                formatQualityButtonText("OPUS 64 kbps", getString(R.string.quality_high), highDur));
        ((Button) findViewById(R.id.quality_raw)).setText(
                formatQualityButtonText(rawTop, getString(R.string.quality_raw), rawDur));
    }

    private CharSequence formatQualityButtonText(String topLine, String middleLine, String bottomLine) {
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        int topStart = 0;
        ssb.append(topLine);
        ssb.setSpan(new AbsoluteSizeSpan(11, true), topStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (robotoCondensedRegular != null) {
            ssb.setSpan(new TypefaceSpan(robotoCondensedRegular), topStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        ssb.append('\n');
        int midStart = ssb.length();
        ssb.append(middleLine);
        ssb.setSpan(new AbsoluteSizeSpan(19, true), midStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (robotoCondensedBold != null) {
            ssb.setSpan(new TypefaceSpan(robotoCondensedBold), midStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        ssb.append('\n');
        int botStart = ssb.length();
        ssb.append(bottomLine);
        ssb.setSpan(new AbsoluteSizeSpan(12, true), botStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (robotoCondensedRegular != null) {
            ssb.setSpan(new TypefaceSpan(robotoCondensedRegular), botStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return ssb;
    }

    void highlightButtons() {
        final long maxMemory = Runtime.getRuntime().maxMemory();
        final long effectiveMemory = getEffectiveMemoryBytes();

        int button;
        if (effectiveMemory < (getLowMemoryBytes(maxMemory) + getMediumMemoryBytes(maxMemory)) / 2) {
            button = 1;
        } else if (effectiveMemory < (getMediumMemoryBytes(maxMemory) + getHighMemoryBytes(maxMemory)) / 2) {
            button = 2;
        } else {
            button = 3;
        }
        highlightButton(R.id.memory_low, R.id.memory_medium, R.id.memory_high, button);

        AudioPreset preset = (service != null) ? service.getAudioPreset() : AudioPreset.DEFAULT;
        int qualityIndex;
        if (preset == AudioPreset.OPUS_20K) qualityIndex = 1;
        else if (preset == AudioPreset.OPUS_64K) qualityIndex = 2;
        else qualityIndex = 3;
        highlightButton(R.id.quality_low, R.id.quality_high, R.id.quality_raw, qualityIndex);
        applyQualityButtonPadding();
    }

    private void applyQualityButtonPadding() {
        final float density = getResources().getDisplayMetrics().density;
        int shadowOffset = getResources().getDimensionPixelSize(R.dimen.shadow_offset);
        int hPad = Math.round(12 * density);
        int vPad = Math.round(9 * density);
        int bottomPad = vPad + shadowOffset;
        findViewById(R.id.quality_low).setPadding(hPad, vPad, hPad, bottomPad);
        findViewById(R.id.quality_high).setPadding(hPad, vPad, hPad, bottomPad);
        findViewById(R.id.quality_raw).setPadding(hPad, vPad, hPad, bottomPad);
    }

    private void highlightButton(int button1, int button2, int button3, int i) {
        findViewById(button1).setBackgroundResource(1 == i ? R.drawable.green_button : R.drawable.gray_button);
        findViewById(button2).setBackgroundResource(2 == i ? R.drawable.green_button : R.drawable.gray_button);
        findViewById(button3).setBackgroundResource(3 == i ? R.drawable.green_button : R.drawable.gray_button);
    }

    private void syncAutostartUI() {
        final SharedPreferences preferences = getSharedPreferences(SaidIt.PACKAGE_NAME, MODE_PRIVATE);
        final boolean enabled = preferences.getBoolean(SaidIt.AUTO_START_ON_BOOT_KEY, false);

        findViewById(R.id.autostart_off).setBackgroundResource(enabled ? R.drawable.gray_button : R.drawable.green_button);
        findViewById(R.id.autostart_on).setBackgroundResource(enabled ? R.drawable.green_button : R.drawable.gray_button);

        final TextView description = (TextView) findViewById(R.id.autostart_description);
        if (!enabled) {
            description.setText(R.string.autostart_description_off);
        } else if (Settings.canDrawOverlays(this)) {
            description.setText(R.string.autostart_description_on);
        } else {
            description.setText(R.string.autostart_description_needs_overlay);
        }
    }

    private void syncStorageUI() {
        final TextView folderText = (TextView) findViewById(R.id.storage_folder_text);
        if (folderText == null) {
            return;
        }
        String folderPath = RecordingStorage.getDisplayDirectory(this);
        String fullText = getString(R.string.storage_folder_description, folderPath);
        SpannableStringBuilder ssb = new SpannableStringBuilder(fullText);
        int start = fullText.indexOf(folderPath);
        if (start >= 0 && robotoCondensedBold != null) {
            ssb.setSpan(new TypefaceSpan(robotoCondensedBold), start, start + folderPath.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        folderText.setText(ssb);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_OPEN_DOCUMENT_TREE && resultCode == RESULT_OK && data != null) {
            Uri treeUri = data.getData();
            if (treeUri != null) {
                try {
                    RecordingStorage.setCustomTreeUri(this, treeUri);
                } catch (SecurityException e) {
                    Log.e(TAG, "Failed to persist SAF folder permission for " + treeUri, e);
                    Toast.makeText(this, R.string.cannot_open_folder, Toast.LENGTH_SHORT).show();
                }
                syncStorageUI();
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final AssetManager assets = getAssets();
        final Resources resources = getResources();

        robotoCondensedBold = Typeface.createFromAsset(assets, "RobotoCondensedBold.ttf");
        robotoCondensedRegular = Typeface.createFromAsset(assets, "RobotoCondensed-Regular.ttf");

        final ViewGroup root = (ViewGroup) getLayoutInflater().inflate(R.layout.activity_settings, null);
        Views.search(root, new Views.SearchViewCallback() {
            @Override
            public void onView(View view, ViewGroup parent) {
                if(view instanceof Button) {
                    final Button button = (Button) view;
                    button.setTypeface(robotoCondensedBold);
                } else if(view instanceof TextView) {
                    final String tag = (String) view.getTag();
                    final TextView textView = (TextView) view;
                    if(tag != null) {
                        if(tag.equals("bold")) {
                            textView.setTypeface(robotoCondensedBold);
                        } else {
                            textView.setTypeface(robotoCondensedRegular);
                        }
                    } else {
                        textView.setTypeface(robotoCondensedRegular);
                    }
                }
            }
        });

        root.findViewById(R.id.settings_return).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        final LinearLayout settingsLayout = (LinearLayout) root.findViewById(R.id.settings_layout);

        final FrameLayout myFrameLayout = new FrameLayout(this);
        myFrameLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                settingsLayout.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            }
        });

        myFrameLayout.addView(root);

        root.findViewById(R.id.memory_low).setOnClickListener(memoryClickListener);
        root.findViewById(R.id.memory_medium).setOnClickListener(memoryClickListener);
        root.findViewById(R.id.memory_high).setOnClickListener(memoryClickListener);

        initQualityButton(root, R.id.quality_low, AudioPreset.OPUS_20K);
        initQualityButton(root, R.id.quality_high, AudioPreset.OPUS_64K);
        initQualityButton(root, R.id.quality_raw, AudioPreset.WAV_48K);

        root.findViewById(R.id.autostart_off).setOnClickListener(autostartClickListener);
        root.findViewById(R.id.autostart_on).setOnClickListener(autostartClickListener);

        root.findViewById(R.id.storage_open_folder).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                RecordingStorage.openFolder(SettingsActivity.this, RecordingStorage.getCurrentFolderUri(SettingsActivity.this));
            }
        });

        root.findViewById(R.id.storage_change_folder).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivityForResult(
                            RecordingStorage.createOpenDocumentTreeIntent(SettingsActivity.this),
                            REQUEST_CODE_OPEN_DOCUMENT_TREE);
                } catch (android.content.ActivityNotFoundException e) {
                    Log.w(TAG, "Document tree picker activity not found", e);
                    Toast.makeText(SettingsActivity.this, R.string.cannot_open_folder, Toast.LENGTH_SHORT).show();
                }
            }
        });

        //debugPrintCodecs();

        dialog.setDescriptionStringId(R.string.work_preparing_memory);

        setContentView(myFrameLayout);
        updateQualityButtons(getEffectiveMemoryBytes());
        applyQualityButtonPadding();
        syncAutostartUI();
        syncStorageUI();
    }

    private void debugPrintCodecs() {
        final int codecCount = MediaCodecList.getCodecCount();
        for(int i = 0; i < codecCount; ++i) {
            final MediaCodecInfo info = MediaCodecList.getCodecInfoAt(i);
            if(!info.isEncoder()) continue;
            boolean audioFound = false;
            String types = "";
            final String[] supportedTypes = info.getSupportedTypes();
            for(int j = 0; j < supportedTypes.length; ++j) {
                if(j > 0)
                    types += ", ";
                types += supportedTypes[j];
                if(supportedTypes[j].startsWith("audio")) audioFound = true;
            }
            if(!audioFound) continue;
            Log.d(TAG, "Codec " + i + ": " + info.getName() + " (" + types + ") encoder: " + info.isEncoder());
        }
    }

    private void initQualityButton(ViewGroup layout, int buttonId, AudioPreset preset) {
        Button button = (Button) layout.findViewById(buttonId);
        button.setOnClickListener(qualityClickListener);
        button.setTag(preset);
    }

    private class MemoryOnClickListener implements View.OnClickListener {
        @Override
        public void onClick(View v) {
            if (service == null) return;
            final long memory = getTargetMemoryBytes(v);
            dialog.show(getFragmentManager(), "Preparing memory");

            new Handler().post(new Runnable() {
                @Override
                public void run() {
                    service.setMemorySize(memory);
                    service.getState(new SaidItService.StateCallback() {
                        @Override
                        public void state(boolean listeningEnabled, boolean recording, float memorized, float totalMemory, float recorded) {
                            syncUI();
                            if (dialog.isVisible()) dialog.dismiss();
                        }
                    });
                }
            });
        }

        private long getTargetMemoryBytes(View button) {
            final long maxMemory = Runtime.getRuntime().maxMemory();
            switch (button.getId()) {
                case R.id.memory_high: return getHighMemoryBytes(maxMemory);
                case R.id.memory_medium: return getMediumMemoryBytes(maxMemory);
                case R.id.memory_low: return getLowMemoryBytes(maxMemory);
            }
            return getLowMemoryBytes(maxMemory);
        }
    }

    private class QualityOnClickListener implements View.OnClickListener {
        @Override
        public void onClick(View v) {
            if (service == null) return;
            final AudioPreset preset = getPreset(v);
            dialog.show(getFragmentManager(), "Preparing memory");

            new Handler().post(new Runnable() {
                @Override
                public void run() {
                    service.setAudioPreset(preset);
                    service.getState(new SaidItService.StateCallback() {
                        @Override
                        public void state(boolean listeningEnabled, boolean recording, float memorized, float totalMemory, float recorded) {
                            syncUI();
                            if (dialog.isVisible()) dialog.dismiss();
                        }
                    });
                }
            });
        }

        private AudioPreset getPreset(View button) {
            Object tag = button.getTag();
            if (tag instanceof AudioPreset) {
                return (AudioPreset) tag;
            }
            return AudioPreset.DEFAULT;
        }
    }

    private class AutostartOnClickListener implements View.OnClickListener {
        @Override
        public void onClick(View v) {
            final boolean enable = v.getId() == R.id.autostart_on;
            getSharedPreferences(SaidIt.PACKAGE_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(SaidIt.AUTO_START_ON_BOOT_KEY, enable)
                    .apply();
            syncAutostartUI();

            if (enable && !Settings.canDrawOverlays(SettingsActivity.this)) {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", getPackageName(), null));
                try {
                    startActivity(intent);
                } catch (android.content.ActivityNotFoundException e) {
                    Log.w(TAG, "Overlay permission settings activity not found", e);
                }
            }
        }
    }
}
