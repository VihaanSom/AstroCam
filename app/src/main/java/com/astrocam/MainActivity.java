package com.astrocam;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraMetadata;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.KeyEvent;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.documentfile.provider.DocumentFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final int REQUEST_PERMISSIONS_CODE = 1001;

    private AutoFitTextureView textureView;
    private TextView btnLensSwitch;
    private TextView btnNrMode;
    private TextView btnFormatSwitch;
    private TextView tvHudStatus;
    private TextView btnStorageLocation;
    private TextView tvCountdownOverlay;
    private TextView tvCaptureStatus;

    // Tabs
    private TextView tabSingleMode;
    private TextView tabIntervalometerMode;

    // Quick settings buttons & labels
    private LinearLayout btnSettingIso;
    private TextView tvValIso;
    private LinearLayout btnSettingShutter;
    private TextView tvValShutter;
    private LinearLayout btnSettingFocus;
    private TextView tvValFocus;
    private LinearLayout btnSettingWb;
    private TextView tvValWb;

    // Expandable Drawer
    private FrameLayout panelDrawer;

    // ISO Controls
    private LinearLayout panelIsoControls;
    private TextView btnIsoAuto;
    private TextView tvIsoSliderVal;
    private SeekBar sbIso;

    // Shutter Controls
    private LinearLayout panelShutterControls;
    private TextView btnShutterAuto;
    private TextView tvShutterSliderVal;
    private SeekBar sbShutter;

    // Focus Controls
    private LinearLayout panelFocusControls;
    private TextView btnFocusAf;
    private TextView btnFocusInfinity;
    private TextView tvFocusSliderVal;
    private SeekBar sbFocus;

    // White Balance Controls
    private LinearLayout panelWbControls;
    private TextView btnWbAuto;
    private TextView tvWbSliderVal;
    private SeekBar sbWb;

    private HorizontalScrollView hsvChips;
    private LinearLayout llChipsContainer;

    // Intervalometer Panel
    private LinearLayout panelIntervalometer;
    private LinearLayout layoutIntervalConfig;
    private TextView tvIntervalSeconds;
    private Button btnIntervalDec;
    private Button btnIntervalInc;
    private TextView tvFramesCount;
    private Button btnFramesDec;
    private Button btnFramesInc;
    private TextView chipFrames10;
    private TextView chipFrames50;
    private TextView chipFrames100;
    private TextView chipFramesInf;
    private TextView tvIntervalWarning;

    // Intervalometer Running Progress
    private LinearLayout layoutIntervalRunning;
    private TextView tvIntervalProgressFrames;
    private TextView tvIntervalProgressTime;
    private ProgressBar pbIntervalProgress;
    private TextView tvIntervalRunningStatus;

    // Shutter & Triggers
    private RelativeLayout layoutSingleShutter;
    private FrameLayout btnShutterTrigger;
    private ImageView ivLastPhotoThumbnail;
    private TextView btnDimScreenSingle;
    private TextView btnDimScreenInterval;
    private LinearLayout layoutIntervalTrigger;
    private Button btnIntervalAction;

    // Night Dim Mode Overlay
    private FrameLayout overlayDimScreen;
    private TextView tvDimStatus;
    private TextView btnWakeScreen;

    // Core Controllers
    private PhotoSaver photoSaver;
    private CameraController cameraController;
    private IntervalometerController intervalometerController;
    private Vibrator vibrator;
    private PowerManager powerManager;
    private final ExecutorService thumbnailExecutor = Executors.newSingleThreadExecutor();

    private enum ActiveDrawer {
        NONE, ISO, SHUTTER, FOCUS, WB
    }
    private ActiveDrawer currentDrawer = ActiveDrawer.NONE;
    private boolean isIntervalMode = false;
    private boolean isDimMode = false;
    private boolean isPowerSaveActive = false;
    private float savedScreenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    private String halClampedWarning = null;

    private Uri lastSavedUri;
    private CountDownTimer exposureCountdownTimer;
    private ActivityResultLauncher<Intent> openDocumentTreeLauncher;
    private long lastFallbackToastElapsedMs = 0L;
    private static final long FALLBACK_TOAST_THROTTLE_MS = 10_000L;

    private final BroadcastReceiver powerSaveReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshPowerSaveState();
        }
    };
    private boolean isPowerSaveReceiverRegistered = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            );
        }
        setContentView(R.layout.activity_main);

        android.util.Log.i("AstroCam", "MainActivity onCreate started");

        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        photoSaver = new PhotoSaver(this);
        cameraController = new CameraController(this, photoSaver);
        intervalometerController = new IntervalometerController(cameraController);

        openDocumentTreeLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                new ActivityResultCallback<ActivityResult>() {
                    @Override
                    public void onActivityResult(ActivityResult result) {
                        if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                            Uri treeUri = result.getData().getData();
                            if (treeUri != null) {
                                handlePickedTreeUri(treeUri);
                            }
                        }
                    }
                }
        );

        initViews();
        setupListeners();
        refreshPowerSaveState();
        updateAllSettingLabels();
        updateHudDisplay();
        updateStorageLocationBadge();
    }

    private void initViews() {
        textureView = findViewById(R.id.texture_view);
        cameraController.setTextureView(textureView);
        textureView.setSurfaceTextureListener(surfaceTextureListener);
        textureView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int width = right - left;
                int height = bottom - top;
                if (width > 0 && height > 0) {
                    cameraController.configureTransform(width, height);
                }
            }
        });

        btnLensSwitch = findViewById(R.id.btn_lens_switch);
        btnNrMode = findViewById(R.id.btn_nr_mode);
        btnFormatSwitch = findViewById(R.id.btn_format_switch);
        tvHudStatus = findViewById(R.id.tv_hud_status);
        btnStorageLocation = findViewById(R.id.btn_storage_location);
        tvCountdownOverlay = findViewById(R.id.tv_countdown_overlay);
        tvCaptureStatus = findViewById(R.id.tv_capture_status);

        tabSingleMode = findViewById(R.id.tab_single_mode);
        tabIntervalometerMode = findViewById(R.id.tab_intervalometer_mode);

        btnSettingIso = findViewById(R.id.btn_setting_iso);
        tvValIso = findViewById(R.id.tv_val_iso);
        btnSettingShutter = findViewById(R.id.btn_setting_shutter);
        tvValShutter = findViewById(R.id.tv_val_shutter);
        btnSettingFocus = findViewById(R.id.btn_setting_focus);
        tvValFocus = findViewById(R.id.tv_val_focus);
        btnSettingWb = findViewById(R.id.btn_setting_wb);
        tvValWb = findViewById(R.id.tv_val_wb);

        panelDrawer = findViewById(R.id.panel_drawer);

        panelIsoControls = findViewById(R.id.panel_iso_controls);
        btnIsoAuto = findViewById(R.id.btn_iso_auto);
        tvIsoSliderVal = findViewById(R.id.tv_iso_slider_val);
        sbIso = findViewById(R.id.sb_iso);

        panelShutterControls = findViewById(R.id.panel_shutter_controls);
        btnShutterAuto = findViewById(R.id.btn_shutter_auto);
        tvShutterSliderVal = findViewById(R.id.tv_shutter_slider_val);
        sbShutter = findViewById(R.id.sb_shutter);

        panelFocusControls = findViewById(R.id.panel_focus_controls);
        btnFocusAf = findViewById(R.id.btn_focus_af);
        btnFocusInfinity = findViewById(R.id.btn_focus_infinity);
        tvFocusSliderVal = findViewById(R.id.tv_focus_slider_val);
        sbFocus = findViewById(R.id.sb_focus);

        panelWbControls = findViewById(R.id.panel_wb_controls);
        btnWbAuto = findViewById(R.id.btn_wb_auto);
        tvWbSliderVal = findViewById(R.id.tv_wb_slider_val);
        sbWb = findViewById(R.id.sb_wb);

        hsvChips = findViewById(R.id.hsv_chips);
        llChipsContainer = findViewById(R.id.ll_chips_container);

        panelIntervalometer = findViewById(R.id.panel_intervalometer);
        layoutIntervalConfig = findViewById(R.id.layout_interval_config);
        tvIntervalSeconds = findViewById(R.id.tv_interval_seconds);
        btnIntervalDec = findViewById(R.id.btn_interval_dec);
        btnIntervalInc = findViewById(R.id.btn_interval_inc);
        tvFramesCount = findViewById(R.id.tv_frames_count);
        btnFramesDec = findViewById(R.id.btn_frames_dec);
        btnFramesInc = findViewById(R.id.btn_frames_inc);
        chipFrames10 = findViewById(R.id.chip_frames_10);
        chipFrames50 = findViewById(R.id.chip_frames_50);
        chipFrames100 = findViewById(R.id.chip_frames_100);
        chipFramesInf = findViewById(R.id.chip_frames_inf);
        tvIntervalWarning = findViewById(R.id.tv_interval_warning);

        layoutIntervalRunning = findViewById(R.id.layout_interval_running);
        tvIntervalProgressFrames = findViewById(R.id.tv_interval_progress_frames);
        tvIntervalProgressTime = findViewById(R.id.tv_interval_progress_time);
        pbIntervalProgress = findViewById(R.id.pb_interval_progress);
        tvIntervalRunningStatus = findViewById(R.id.tv_interval_running_status);
        btnDimScreenInterval = findViewById(R.id.btn_dim_screen_interval);

        layoutSingleShutter = findViewById(R.id.layout_single_shutter);
        btnShutterTrigger = findViewById(R.id.btn_shutter_trigger);
        ivLastPhotoThumbnail = findViewById(R.id.iv_last_photo_thumbnail);
        btnDimScreenSingle = findViewById(R.id.btn_dim_screen_single);
        layoutIntervalTrigger = findViewById(R.id.layout_interval_trigger);
        btnIntervalAction = findViewById(R.id.btn_interval_action);

        overlayDimScreen = findViewById(R.id.overlay_dim_screen);
        tvDimStatus = findViewById(R.id.tv_dim_status);
        btnWakeScreen = findViewById(R.id.btn_wake_screen);
    }

    private void setupListeners() {
        // Mode switching
        tabSingleMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(false);
            }
        });

        tabIntervalometerMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(true);
            }
        });

        // Lens switch dialog
        btnLensSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLensSelectorDialog();
            }
        });

        // Format toggle
        btnFormatSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleCaptureFormat();
            }
        });

        // Noise reduction profile toggle (Stock HQ vs Star-Safe NR)
        btnNrMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                toggleNoiseReductionProfile();
            }
        });

        // Storage location selector
        btnStorageLocation.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (intervalometerController.isRunning() || cameraController.isCapturing()) {
                    Toast.makeText(MainActivity.this, R.string.storage_active_capture_guard, Toast.LENGTH_SHORT).show();
                    return;
                }
                showStorageLocationDialog();
            }
        });

        photoSaver.setFallbackListener(new PhotoSaver.FallbackListener() {
            @Override
            public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
                updateStorageLocationBadge();
                long now = SystemClock.elapsedRealtime();
                if (lastFallbackToastElapsedMs == 0L || (now - lastFallbackToastElapsedMs) >= FALLBACK_TOAST_THROTTLE_MS) {
                    lastFallbackToastElapsedMs = now;
                    Toast.makeText(MainActivity.this,
                            getString(R.string.storage_fallback_toast, filename),
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        // Quick settings drawer toggles
        btnSettingIso.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleDrawer(ActiveDrawer.ISO);
            }
        });
        btnSettingShutter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleDrawer(ActiveDrawer.SHUTTER);
            }
        });
        btnSettingFocus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleDrawer(ActiveDrawer.FOCUS);
            }
        });
        btnSettingWb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleDrawer(ActiveDrawer.WB);
            }
        });

        // ISO Slider and Auto button
        sbIso.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                CameraCapabilities caps = cameraController.getCurrentCapabilities();
                if (caps == null || !caps.isManualSensorSupported()) return;

                int minIso = caps.getMinIso();
                int maxIso = caps.getMaxIso();
                double logMin = Math.log(minIso);
                double logMax = Math.log(maxIso);
                double rawIso = Math.exp(logMin + (progress / 1000.0) * (logMax - logMin));

                int iso;
                if (rawIso < 500) {
                    iso = (int) (Math.round(rawIso / 10.0) * 10);
                } else if (rawIso < 2000) {
                    iso = (int) (Math.round(rawIso / 50.0) * 50);
                } else {
                    iso = (int) (Math.round(rawIso / 100.0) * 100);
                }
                iso = Math.max(minIso, Math.min(iso, maxIso));

                cameraController.setIso(iso);
                tvValIso.setText(String.valueOf(iso));
                tvIsoSliderVal.setText("ISO " + iso);

                btnIsoAuto.setBackgroundResource(R.drawable.bg_chip_normal);
                btnIsoAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                updateHudDisplay();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        btnIsoAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cameraController.setIso(-1);
                tvValIso.setText("AUTO");
                tvIsoSliderVal.setText("AUTO");
                btnIsoAuto.setText("AUTO ISO");
                btnIsoAuto.setBackgroundResource(R.drawable.bg_chip_selected);
                btnIsoAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                updateHudDisplay();
            }
        });

        // Shutter Slider and Auto button
        sbShutter.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                CameraCapabilities caps = cameraController.getCurrentCapabilities();
                if (caps == null || !caps.isManualSensorSupported()) return;

                long minNs = caps.getMinExposureNs();
                long maxNs = caps.getMaxExposureNs();
                double logMin = Math.log(minNs);
                double logMax = Math.log(maxNs);
                long rawNs = (long) Math.exp(logMin + (progress / 1000.0) * (logMax - logMin));
                long snappedNs = snapShutterSpeed(rawNs, minNs, maxNs);

                cameraController.setShutterSpeed(snappedNs);
                String formatted = formatShutterSpeed(snappedNs);
                tvValShutter.setText(formatted);
                tvShutterSliderVal.setText(formatted);

                btnShutterAuto.setBackgroundResource(R.drawable.bg_chip_normal);
                btnShutterAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                updateHudDisplay();
                checkIntervalSettingsWarning();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        btnShutterAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cameraController.setShutterSpeed(-1L);
                tvValShutter.setText("AUTO");
                tvShutterSliderVal.setText("AUTO");
                btnShutterAuto.setText("AUTO SHUTTER");
                btnShutterAuto.setBackgroundResource(R.drawable.bg_chip_selected);
                btnShutterAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                updateHudDisplay();
                checkIntervalSettingsWarning();
            }
        });

        // White Balance Slider and Auto button
        sbWb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                int kelvin = 2000 + (int) ((progress / 1000.0) * 6000);
                kelvin = (kelvin / 50) * 50;

                cameraController.setKelvin(kelvin);
                tvValWb.setText(kelvin + "K");
                tvWbSliderVal.setText(formatKelvinLabel(kelvin));

                btnWbAuto.setBackgroundResource(R.drawable.bg_chip_normal);
                btnWbAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                updateHudDisplay();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        btnWbAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cameraController.setAwbAuto();
                tvValWb.setText("AUTO");
                tvWbSliderVal.setText("AUTO AWB");
                btnWbAuto.setText("AUTO AWB");
                btnWbAuto.setBackgroundResource(R.drawable.bg_chip_selected);
                btnWbAuto.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                updateHudDisplay();
            }
        });

        // Focus controls
        btnFocusAf.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cameraController.setAutoFocus();
                tvValFocus.setText("AF");
                tvFocusSliderVal.setText("Auto Focus (Continuous)");
                btnFocusAf.setBackgroundResource(R.drawable.bg_chip_selected);
                btnFocusAf.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_normal);
                btnFocusInfinity.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                updateHudDisplay();
            }
        });

        btnFocusInfinity.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cameraController.setInfinityFocus();
                sbFocus.setProgress(0);
                tvValFocus.setText("MF ∞");
                tvFocusSliderVal.setText("MF: 0.00 (Infinity)");
                btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_selected);
                btnFocusInfinity.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                btnFocusAf.setBackgroundResource(R.drawable.bg_chip_normal);
                btnFocusAf.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                updateHudDisplay();
            }
        });

        sbFocus.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                CameraCapabilities caps = cameraController.getCurrentCapabilities();
                if (caps == null || !caps.isControllableFocusSupported()) return;

                Float minDistance = caps.getMinFocusDistance();
                if (minDistance == null || minDistance <= 0f) return;

                float diopters = (progress / 1000f) * minDistance;
                cameraController.setFocusDistance(diopters);

                btnFocusAf.setBackgroundResource(R.drawable.bg_chip_normal);
                btnFocusAf.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                if (diopters == 0.0f) {
                    btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_selected);
                    btnFocusInfinity.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_primary));
                    tvValFocus.setText("MF ∞");
                    tvFocusSliderVal.setText("MF: 0.00 (Infinity)");
                } else {
                    btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_normal);
                    btnFocusInfinity.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                    tvValFocus.setText(String.format(Locale.US, "%.1fm", (diopters > 0 ? 1.0f / diopters : 99f)));
                    tvFocusSliderVal.setText(String.format(Locale.US, "MF: %.2f dpt (~%.2fm)", diopters, (1.0f / diopters)));
                }
                updateHudDisplay();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        // Intervalometer Settings Buttons
        btnIntervalDec.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = intervalometerController.getIntervalSeconds();
                if (cur > 1) {
                    intervalometerController.setIntervalSeconds(cur - 1);
                    tvIntervalSeconds.setText(intervalometerController.getIntervalSeconds() + "s");
                    checkIntervalSettingsWarning();
                }
            }
        });
        btnIntervalInc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = intervalometerController.getIntervalSeconds();
                intervalometerController.setIntervalSeconds(cur + 1);
                tvIntervalSeconds.setText(intervalometerController.getIntervalSeconds() + "s");
                checkIntervalSettingsWarning();
            }
        });

        btnFramesDec.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = intervalometerController.getTotalFrames();
                if (cur > 5) {
                    intervalometerController.setTotalFrames(cur - 5);
                    tvFramesCount.setText(String.valueOf(intervalometerController.getTotalFrames()));
                }
            }
        });
        btnFramesInc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = intervalometerController.getTotalFrames();
                if (cur == -1) cur = 0;
                intervalometerController.setTotalFrames(cur + 5);
                tvFramesCount.setText(String.valueOf(intervalometerController.getTotalFrames()));
            }
        });

        chipFrames10.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                intervalometerController.setTotalFrames(10);
                tvFramesCount.setText("10");
            }
        });
        chipFrames50.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                intervalometerController.setTotalFrames(50);
                tvFramesCount.setText("50");
            }
        });
        chipFrames100.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                intervalometerController.setTotalFrames(100);
                tvFramesCount.setText("100");
            }
        });
        chipFramesInf.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                intervalometerController.setTotalFrames(-1);
                tvFramesCount.setText("∞");
            }
        });

        // Single Shutter trigger
        btnShutterTrigger.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                halClampedWarning = null;
                tvCaptureStatus.setText("Exposing…");
                tvCaptureStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.accent_amber));
                btnShutterTrigger.setEnabled(false);
                btnShutterTrigger.setAlpha(0.5f);
                if (!cameraController.takePicture()) {
                    tvCaptureStatus.setText("READY");
                    tvCaptureStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.accent_green));
                    btnShutterTrigger.setEnabled(true);
                    btnShutterTrigger.setAlpha(1.0f);
                }
            }
        });

        // Night Dim Display toggles
        btnDimScreenSingle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                setDimDisplay(true);
            }
        });
        btnDimScreenInterval.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                setDimDisplay(true);
            }
        });
        btnWakeScreen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                setDimDisplay(false);
            }
        });

        // Intervalometer Start/Stop trigger
        btnIntervalAction.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerTactileHaptic();
                if (intervalometerController.isRunning()) {
                    intervalometerController.stopSequence();
                } else {
                    halClampedWarning = null;
                    intervalometerController.startSequence();
                }
            }
        });

        // Last photo thumbnail viewer
        ivLastPhotoThumbnail.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (lastSavedUri != null) {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(lastSavedUri, "image/*");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(intent);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Cannot open image viewer: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });

        // CameraController callbacks
        cameraController.setEventListener(new CameraController.CameraEventListener() {
            @Override
            public void onCameraReady(CameraCapabilities capabilities) {
                btnLensSwitch.setText(capabilities.getDisplayName());
                if (textureView != null && textureView.getWidth() > 0 && textureView.getHeight() > 0) {
                    cameraController.configureTransform(textureView.getWidth(), textureView.getHeight());
                }
                updateAllSettingLabels();
                updateHudDisplay();
                checkIntervalSettingsWarning();
            }

            @Override
            public void onPreviewFrameResult(int iso, long exposureNs, float focusDistance) {
                // Intentionally lightweight (throttled to <= 1 Hz in CameraController)
            }

            @Override
            public void onCaptureStarted(long estimatedDurationMs) {
                startExposureCountdown(estimatedDurationMs);
            }

            @Override
            public void onCaptureMetadata(int appliedIso, long appliedExposureNs, float appliedFocusDistance, boolean oisActive) {
                long requestedExpNs = cameraController.getCurrentExposureNs();
                if (requestedExpNs >= 1_000_000_000L && appliedExposureNs > 0
                        && appliedExposureNs < (long) (requestedExpNs * 0.75)) {
                    halClampedWarning = "HAL max: " + formatShutterSpeed(appliedExposureNs);
                } else {
                    halClampedWarning = null;
                }
                updateHudDisplay();
            }

            @Override
            public void onCaptureSaved(Uri uri, String filename, boolean isRaw) {
                lastSavedUri = uri;
                // Avoid decoding raw Bayer DNG streams or churning bitmaps during dim/power-save interval sessions
                boolean skipThumbDecode = isRaw || (intervalometerController.isRunning() && (isDimMode || isPowerSaveActive));
                if (!skipThumbDecode) {
                    updateThumbnail(uri);
                }
                if (!intervalometerController.isRunning()) {
                    Toast.makeText(MainActivity.this, "Saved: " + filename, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onCaptureFinished() {
                if (exposureCountdownTimer != null) {
                    exposureCountdownTimer.cancel();
                }
                tvCaptureStatus.setText("READY");
                tvCaptureStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.accent_green));
                btnShutterTrigger.setEnabled(true);
                btnShutterTrigger.setAlpha(1.0f);
                if (isDimMode) {
                    updateDimOverlayStatus("READY");
                }

                if (intervalometerController.isRunning()) {
                    intervalometerController.onCameraCaptureFinished();
                }
            }

            @Override
            public void onError(String message) {
                if (exposureCountdownTimer != null) {
                    exposureCountdownTimer.cancel();
                }
                tvCaptureStatus.setText("ERROR");
                tvCaptureStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.accent_red));
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                btnShutterTrigger.setEnabled(true);
                btnShutterTrigger.setAlpha(1.0f);
                if (isDimMode) {
                    updateDimOverlayStatus("ERROR: " + message);
                }
            }
        });

        // IntervalometerController callbacks
        intervalometerController.setListener(new IntervalometerController.IntervalometerListener() {
            @Override
            public void onStateChanged(IntervalometerController.State state) {
                switch (state) {
                    case IDLE:
                        layoutIntervalConfig.setVisibility(View.VISIBLE);
                        layoutIntervalRunning.setVisibility(View.GONE);
                        tvCountdownOverlay.setVisibility(View.GONE);
                        btnIntervalAction.setText("START SEQUENCE (3s Delay)");
                        btnIntervalAction.setBackgroundResource(R.drawable.bg_button_action);
                        break;
                    case COUNTDOWN:
                        layoutIntervalConfig.setVisibility(View.GONE);
                        layoutIntervalRunning.setVisibility(View.VISIBLE);
                        tvCountdownOverlay.setVisibility(View.VISIBLE);
                        btnIntervalAction.setText("STOP SEQUENCE");
                        btnIntervalAction.setBackgroundResource(R.drawable.bg_button_stop);
                        break;
                    case EXPOSING:
                    case INTERVAL_WAIT:
                    case SAVING:
                        layoutIntervalConfig.setVisibility(View.GONE);
                        layoutIntervalRunning.setVisibility(View.VISIBLE);
                        tvCountdownOverlay.setVisibility(View.GONE);
                        btnIntervalAction.setText("STOP SEQUENCE");
                        btnIntervalAction.setBackgroundResource(R.drawable.bg_button_stop);
                        break;
                    case STOPPING:
                        btnIntervalAction.setText("STOPPING…");
                        btnIntervalAction.setEnabled(false);
                        break;
                }
            }

            @Override
            public void onProgressUpdate(int currentFrame, int totalFrames, long elapsedMs, long estimatedRemainingMs, String statusMessage) {
                if (intervalometerController.getState() == IntervalometerController.State.COUNTDOWN) {
                    // Update big countdown text
                    tvCountdownOverlay.setText(statusMessage.contains("in ") ? statusMessage.replaceAll("[^0-9]", "") : "");
                }

                String frameStr = (totalFrames > 0) ? (currentFrame + " / " + totalFrames) : (currentFrame + " / ∞");
                String elapsedStr = formatTime(elapsedMs);
                String remStr = (totalFrames > 0) ? formatTime(estimatedRemainingMs) : "--:--";

                if (isDimMode) {
                    updateDimOverlayStatus(frameStr + "\n" + statusMessage + "\nElapsed: " + elapsedStr + " • Left: ~" + remStr);
                    return;
                }

                tvIntervalProgressFrames.setText(frameStr);
                tvIntervalProgressTime.setText("Elapsed: " + elapsedStr + " • Left: ~" + remStr);

                if (totalFrames > 0) {
                    int percent = (int) ((currentFrame / (float) totalFrames) * 100);
                    pbIntervalProgress.setProgress(percent);
                } else {
                    pbIntervalProgress.setProgress(50);
                }

                tvIntervalRunningStatus.setText(statusMessage);
            }

            @Override
            public void onSequenceFinished(int completedFrames, boolean cancelled) {
                btnIntervalAction.setEnabled(true);
                String msg = cancelled ? "Sequence cancelled after " + completedFrames + " frames." :
                        "Sequence complete! Captured " + completedFrames + " frames.";
                if (isDimMode) {
                    updateDimOverlayStatus(msg);
                }
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }

            @Override
            public void onWarning(String warning) {
                tvIntervalWarning.setVisibility(View.VISIBLE);
                tvIntervalWarning.setText(warning);
            }
        });
    }

    private void switchMode(boolean intervalMode) {
        if (intervalometerController.isRunning()) {
            Toast.makeText(this, "Stop intervalometer sequence first.", Toast.LENGTH_SHORT).show();
            return;
        }

        this.isIntervalMode = intervalMode;
        if (intervalMode) {
            tabSingleMode.setBackgroundResource(R.drawable.bg_chip_normal);
            tabSingleMode.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            tabIntervalometerMode.setBackgroundResource(R.drawable.bg_chip_selected);
            tabIntervalometerMode.setTextColor(ContextCompat.getColor(this, R.color.text_primary));

            panelIntervalometer.setVisibility(View.VISIBLE);
            layoutSingleShutter.setVisibility(View.GONE);
            layoutIntervalTrigger.setVisibility(View.VISIBLE);
            closeDrawer();
        } else {
            tabSingleMode.setBackgroundResource(R.drawable.bg_chip_selected);
            tabSingleMode.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tabIntervalometerMode.setBackgroundResource(R.drawable.bg_chip_normal);
            tabIntervalometerMode.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));

            panelIntervalometer.setVisibility(View.GONE);
            layoutSingleShutter.setVisibility(View.VISIBLE);
            layoutIntervalTrigger.setVisibility(View.GONE);
        }
    }

    private void toggleDrawer(ActiveDrawer drawer) {
        if (currentDrawer == drawer) {
            closeDrawer();
            return;
        }

        currentDrawer = drawer;
        panelDrawer.setVisibility(View.VISIBLE);
        panelIsoControls.setVisibility(View.GONE);
        panelShutterControls.setVisibility(View.GONE);
        panelFocusControls.setVisibility(View.GONE);
        panelWbControls.setVisibility(View.GONE);
        hsvChips.setVisibility(View.GONE);

        CameraCapabilities caps = cameraController.getCurrentCapabilities();
        if (caps == null) return;

        switch (drawer) {
            case ISO:
                panelIsoControls.setVisibility(View.VISIBLE);
                setupIsoDrawer(caps);
                break;
            case SHUTTER:
                panelShutterControls.setVisibility(View.VISIBLE);
                setupShutterDrawer(caps);
                break;
            case FOCUS:
                panelFocusControls.setVisibility(View.VISIBLE);
                setupFocusDrawer(caps);
                break;
            case WB:
                panelWbControls.setVisibility(View.VISIBLE);
                setupWbDrawer(caps);
                break;
            default:
                closeDrawer();
                break;
        }
    }

    private void closeDrawer() {
        currentDrawer = ActiveDrawer.NONE;
        panelDrawer.setVisibility(View.GONE);
        panelIsoControls.setVisibility(View.GONE);
        panelShutterControls.setVisibility(View.GONE);
        panelFocusControls.setVisibility(View.GONE);
        panelWbControls.setVisibility(View.GONE);
        hsvChips.setVisibility(View.GONE);
    }

    private void setupIsoDrawer(CameraCapabilities caps) {
        if (!caps.isManualSensorSupported()) {
            btnIsoAuto.setEnabled(false);
            sbIso.setEnabled(false);
            tvIsoSliderVal.setText("Manual ISO not supported");
            return;
        }

        btnIsoAuto.setEnabled(true);
        sbIso.setEnabled(true);
        btnIsoAuto.setText("AUTO ISO");

        int minIso = caps.getMinIso();
        int maxIso = caps.getMaxIso();
        int curIso = cameraController.getCurrentIso();

        if (curIso <= 0) {
            btnIsoAuto.setBackgroundResource(R.drawable.bg_chip_selected);
            btnIsoAuto.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvIsoSliderVal.setText("AUTO");

            double logMin = Math.log(minIso);
            double logMax = Math.log(maxIso);
            int defProgress = (int) Math.round(((Math.log(800) - logMin) / (logMax - logMin)) * 1000);
            sbIso.setProgress(Math.max(0, Math.min(1000, defProgress)));
        } else {
            btnIsoAuto.setBackgroundResource(R.drawable.bg_chip_normal);
            btnIsoAuto.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            tvIsoSliderVal.setText("ISO " + curIso);

            double logMin = Math.log(minIso);
            double logMax = Math.log(maxIso);
            int progress = (int) Math.round(((Math.log(curIso) - logMin) / (logMax - logMin)) * 1000);
            sbIso.setProgress(Math.max(0, Math.min(1000, progress)));
        }
    }

    private void setupShutterDrawer(CameraCapabilities caps) {
        if (!caps.isManualSensorSupported()) {
            btnShutterAuto.setEnabled(false);
            sbShutter.setEnabled(false);
            tvShutterSliderVal.setText("Manual Shutter not supported");
            return;
        }

        btnShutterAuto.setEnabled(true);
        sbShutter.setEnabled(true);
        btnShutterAuto.setText("AUTO SHUTTER");

        long minNs = caps.getMinExposureNs();
        long maxNs = caps.getMaxExposureNs();
        long curExp = cameraController.getCurrentExposureNs();

        if (curExp <= 0) {
            btnShutterAuto.setBackgroundResource(R.drawable.bg_chip_selected);
            btnShutterAuto.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvShutterSliderVal.setText("AUTO");

            double logMin = Math.log(minNs);
            double logMax = Math.log(maxNs);
            int defProgress = (int) Math.round(((Math.log(16_666_666L) - logMin) / (logMax - logMin)) * 1000);
            sbShutter.setProgress(Math.max(0, Math.min(1000, defProgress)));
        } else {
            btnShutterAuto.setBackgroundResource(R.drawable.bg_chip_normal);
            btnShutterAuto.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            tvShutterSliderVal.setText(formatShutterSpeed(curExp));

            double logMin = Math.log(minNs);
            double logMax = Math.log(maxNs);
            int progress = (int) Math.round(((Math.log(curExp) - logMin) / (logMax - logMin)) * 1000);
            sbShutter.setProgress(Math.max(0, Math.min(1000, progress)));
        }
    }

    private void setupFocusDrawer(CameraCapabilities caps) {
        btnFocusAf.setText("Auto Focus");
        btnFocusInfinity.setText("∞ Infinity");

        if (!caps.isControllableFocusSupported()) {
            btnFocusInfinity.setEnabled(false);
            btnFocusAf.setEnabled(false);
            sbFocus.setEnabled(false);
            tvFocusSliderVal.setText("Fixed focus camera (not controllable).");
            return;
        }

        btnFocusInfinity.setEnabled(true);
        btnFocusAf.setEnabled(true);
        sbFocus.setEnabled(true);
        float curFocus = cameraController.getCurrentFocusDistance();
        Float minDistance = caps.getMinFocusDistance();

        if (curFocus < 0f || minDistance == null || minDistance <= 0f) {
            sbFocus.setProgress(0);
            tvFocusSliderVal.setText("Auto Focus (Continuous)");
            btnFocusAf.setBackgroundResource(R.drawable.bg_chip_selected);
            btnFocusAf.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_normal);
            btnFocusInfinity.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            int progress = (int) ((curFocus / minDistance) * 1000);
            sbFocus.setProgress(progress);
            btnFocusAf.setBackgroundResource(R.drawable.bg_chip_normal);
            btnFocusAf.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            if (curFocus == 0.0f) {
                btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_selected);
                btnFocusInfinity.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
                tvFocusSliderVal.setText("MF: 0.00 (Infinity)");
            } else {
                btnFocusInfinity.setBackgroundResource(R.drawable.bg_chip_normal);
                btnFocusInfinity.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tvFocusSliderVal.setText(String.format(Locale.US, "MF: %.2f dpt (~%.2fm)", curFocus, (1.0f / curFocus)));
            }
        }
    }

    private void setupWbDrawer(CameraCapabilities caps) {
        btnWbAuto.setEnabled(true);
        sbWb.setEnabled(true);
        btnWbAuto.setText("AUTO AWB");

        int curKelvin = cameraController.getCurrentKelvin();

        if (curKelvin <= 0) {
            btnWbAuto.setBackgroundResource(R.drawable.bg_chip_selected);
            btnWbAuto.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvWbSliderVal.setText("AUTO AWB");
            sbWb.setProgress(500);
        } else {
            btnWbAuto.setBackgroundResource(R.drawable.bg_chip_normal);
            btnWbAuto.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            tvWbSliderVal.setText(formatKelvinLabel(curKelvin));

            int progress = (int) Math.round(((curKelvin - 2000) / 6000.0) * 1000);
            sbWb.setProgress(Math.max(0, Math.min(1000, progress)));
        }
    }

    private void updateAllSettingLabels() {
        int iso = cameraController.getCurrentIso();
        tvValIso.setText(iso > 0 ? String.valueOf(iso) : "AUTO");

        long expNs = cameraController.getCurrentExposureNs();
        tvValShutter.setText(expNs > 0 ? formatShutterSpeed(expNs) : "AUTO");

        float focus = cameraController.getCurrentFocusDistance();
        if (focus < 0f) {
            tvValFocus.setText("AF");
        } else if (focus == 0.0f) {
            tvValFocus.setText("MF ∞");
        } else {
            tvValFocus.setText(String.format(Locale.US, "%.1fm", (1.0f / focus)));
        }

        int kelvin = cameraController.getCurrentKelvin();
        tvValWb.setText(kelvin > 0 ? kelvin + "K" : "AUTO");
    }

    private String formatShutterSpeed(long ns) {
        if (ns <= 0) return "AUTO";
        if (ns >= 1_000_000_000L) {
            double sec = ns / 1_000_000_000.0;
            if (Math.abs(sec - Math.round(sec)) < 0.05) {
                return Math.round(sec) + "s";
            } else {
                return String.format(Locale.US, "%.1fs", sec);
            }
        } else {
            long denom = Math.round(1_000_000_000.0 / ns);
            return "1/" + denom + "s";
        }
    }

    private long snapShutterSpeed(long rawNs, long minNs, long maxNs) {
        if (rawNs >= 1_000_000_000L) {
            double sec = rawNs / 1_000_000_000.0;
            if (sec >= 10.0) {
                sec = Math.round(sec);
            } else if (sec >= 3.0) {
                sec = Math.round(sec * 2.0) / 2.0;
            } else {
                sec = Math.round(sec * 4.0) / 4.0;
            }
            long snapped = (long) (sec * 1_000_000_000L);
            return Math.max(minNs, Math.min(snapped, maxNs));
        } else {
            double denom = 1_000_000_000.0 / rawNs;
            long cleanDenom;
            if (denom >= 1000) {
                cleanDenom = Math.round(denom / 250.0) * 250;
            } else if (denom >= 200) {
                cleanDenom = Math.round(denom / 50.0) * 50;
            } else if (denom >= 50) {
                cleanDenom = Math.round(denom / 10.0) * 10;
            } else if (denom >= 10) {
                cleanDenom = Math.round(denom / 2.0) * 2;
            } else {
                cleanDenom = Math.round(denom);
            }
            if (cleanDenom <= 0) cleanDenom = 1;
            long snapped = 1_000_000_000L / cleanDenom;
            return Math.max(minNs, Math.min(snapped, maxNs));
        }
    }

    private String formatKelvinLabel(int kelvin) {
        String desc;
        if (kelvin < 2600) desc = "Candle";
        else if (kelvin < 3400) desc = "Tungsten";
        else if (kelvin < 4500) desc = "Fluores.";
        else if (kelvin < 5800) desc = "Daylight";
        else if (kelvin < 6800) desc = "Cloudy";
        else if (kelvin < 7800) desc = "Shade";
        else desc = "Deep Shade";
        return kelvin + "K (" + desc + ")";
    }

    private String getAwbModeName(int mode) {
        switch (mode) {
            case CameraMetadata.CONTROL_AWB_MODE_AUTO: return "Auto";
            case CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT: return "Daylight (5500K)";
            case CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT: return "Cloudy (6500K)";
            case CameraMetadata.CONTROL_AWB_MODE_SHADE: return "Shade (7500K)";
            case CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT: return "Tungsten (3000K)";
            case CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT: return "Fluorescent (4000K)";
            case CameraMetadata.CONTROL_AWB_MODE_TWILIGHT: return "Twilight";
            default: return "AWB " + mode;
        }
    }

    private String getAwbShortName(int mode) {
        switch (mode) {
            case CameraMetadata.CONTROL_AWB_MODE_AUTO: return "AUTO";
            case CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT: return "Daylight";
            case CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT: return "Cloudy";
            case CameraMetadata.CONTROL_AWB_MODE_SHADE: return "Shade";
            case CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT: return "Tungsten";
            case CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT: return "Fluores.";
            case CameraMetadata.CONTROL_AWB_MODE_TWILIGHT: return "Twilight";
            default: return "WB";
        }
    }

    private TextView createChipView(String text, boolean isSelected) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (int) (36 * getResources().getDisplayMetrics().density)
        );
        lp.setMargins(0, 0, (int) (8 * getResources().getDisplayMetrics().density), 0);
        tv.setLayoutParams(lp);
        tv.setPadding((int) (14 * getResources().getDisplayMetrics().density), 0, (int) (14 * getResources().getDisplayMetrics().density), 0);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(ContextCompat.getColor(this, isSelected ? R.color.text_primary : R.color.text_secondary));
        tv.setBackgroundResource(isSelected ? R.drawable.bg_chip_selected : R.drawable.bg_chip_normal);
        return tv;
    }

    private void addDisabledNotice(String msg) {
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
        tv.setTextSize(12);
        tv.setPadding(16, 16, 16, 16);
        llChipsContainer.addView(tv);
    }

    private void cycleCaptureFormat() {
        CameraCapabilities caps = cameraController.getCurrentCapabilities();
        if (caps == null) return;

        if (!caps.isRawSupported()) {
            cameraController.setCaptureFormat(CameraController.CaptureFormat.JPEG);
            btnFormatSwitch.setText("JPEG");
            Toast.makeText(this, "This camera does not support RAW capture.", Toast.LENGTH_SHORT).show();
            updateHudDisplay();
            return;
        }

        CameraController.CaptureFormat current = cameraController.getCaptureFormat();
        switch (current) {
            case RAW_AND_JPEG:
                cameraController.setCaptureFormat(CameraController.CaptureFormat.RAW);
                btnFormatSwitch.setText("RAW (DNG)");
                break;
            case RAW:
                cameraController.setCaptureFormat(CameraController.CaptureFormat.JPEG);
                btnFormatSwitch.setText("JPEG");
                break;
            case JPEG:
            default:
                cameraController.setCaptureFormat(CameraController.CaptureFormat.RAW_AND_JPEG);
                btnFormatSwitch.setText("RAW + JPG");
                break;
        }
        updateHudDisplay();
    }

    private void showLensSelectorDialog() {
        final List<CameraCapabilities> cameras = cameraController.getAvailableCameras();
        if (cameras.isEmpty()) {
            Toast.makeText(this, "No cameras detected.", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] names = new String[cameras.size()];
        int selectedIndex = 0;
        String curId = cameraController.getCurrentCapabilities() != null ?
                cameraController.getCurrentCapabilities().getCameraId() : "";

        for (int i = 0; i < cameras.size(); i++) {
            names[i] = cameras.get(i).getDisplayName();
            if (cameras.get(i).getCameraId().equals(curId)) {
                selectedIndex = i;
            }
        }

        new AlertDialog.Builder(this)
                .setTitle("Select Camera Lens")
                .setSingleChoiceItems(names, selectedIndex, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        CameraCapabilities chosen = cameras.get(which);
                        cameraController.switchCamera(chosen.getCameraId());
                        btnLensSwitch.setText(chosen.getDisplayName());
                        closeDrawer();
                        dialog.dismiss();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showStorageLocationDialog() {
        final StorageLocationStore store = photoSaver.getStorageLocationStore();
        final String currentUri = store.getTreeUri();

        String statusMessage;
        if (currentUri == null || currentUri.isEmpty()) {
            statusMessage = getString(R.string.storage_dialog_status_internal);
        } else {
            String folderName = getResolvedFolderName(store);
            if (photoSaver.isExternalLocationAvailable()) {
                statusMessage = getString(R.string.storage_dialog_status_external_available, folderName);
            } else {
                statusMessage = getString(R.string.storage_dialog_status_external_unavailable, folderName);
            }
        }

        new AlertDialog.Builder(this)
                .setTitle(R.string.storage_dialog_title)
                .setMessage(statusMessage)
                .setPositiveButton(R.string.storage_action_choose_folder, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (intervalometerController.isRunning() || cameraController.isCapturing()) {
                            Toast.makeText(MainActivity.this, R.string.storage_active_capture_guard, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        launchFolderPicker();
                    }
                })
                .setNeutralButton(R.string.storage_action_use_default, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (intervalometerController.isRunning() || cameraController.isCapturing()) {
                            Toast.makeText(MainActivity.this, R.string.storage_active_capture_guard, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        resetToDefaultStorage();
                    }
                })
                .setNegativeButton(R.string.storage_action_cancel, null)
                .show();
    }

    private void launchFolderPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            openDocumentTreeLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.storage_picker_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void handlePickedTreeUri(@NonNull Uri treeUri) {
        final int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(treeUri, takeFlags);
        } catch (SecurityException e) {
            Toast.makeText(this, R.string.storage_unpersistable_uri_error, Toast.LENGTH_LONG).show();
            updateStorageLocationBadge();
            return;
        }

        StorageLocationStore store = photoSaver.getStorageLocationStore();
        String previousUri = store.getTreeUri();
        String newUriStr = treeUri.toString();
        if (previousUri != null && !previousUri.equals(newUriStr)) {
            releasePersistableUriPermissionQuietly(previousUri);
        }

        String displayName = extractFolderDisplayName(treeUri);
        store.setLocation(newUriStr, displayName);
        lastFallbackToastElapsedMs = 0L;
        updateStorageLocationBadge();
        Toast.makeText(this, getString(R.string.storage_selected_toast, displayName), Toast.LENGTH_SHORT).show();
    }

    private void resetToDefaultStorage() {
        StorageLocationStore store = photoSaver.getStorageLocationStore();
        String previousUri = store.getTreeUri();
        if (previousUri != null) {
            releasePersistableUriPermissionQuietly(previousUri);
        }
        store.clear();
        lastFallbackToastElapsedMs = 0L;
        updateStorageLocationBadge();
        Toast.makeText(this, R.string.storage_reset_toast, Toast.LENGTH_SHORT).show();
    }

    private void releasePersistableUriPermissionQuietly(String uriString) {
        if (uriString == null || uriString.isEmpty()) return;
        try {
            Uri uri = Uri.parse(uriString);
            getContentResolver().releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            );
        } catch (Exception ignored) {
        }
    }

    private String extractFolderDisplayName(@NonNull Uri treeUri) {
        try {
            DocumentFile doc = DocumentFile.fromTreeUri(this, treeUri);
            if (doc != null) {
                String name = doc.getName();
                if (name != null && !name.trim().isEmpty()) {
                    return name.trim();
                }
            }
        } catch (Exception ignored) {
        }
        String lastSegment = treeUri.getLastPathSegment();
        if (lastSegment != null && !lastSegment.trim().isEmpty()) {
            int colonIdx = lastSegment.lastIndexOf(':');
            if (colonIdx >= 0 && colonIdx + 1 < lastSegment.length()) {
                String sub = lastSegment.substring(colonIdx + 1).trim();
                if (!sub.isEmpty()) {
                    int slashIdx = sub.lastIndexOf('/');
                    return (slashIdx >= 0 && slashIdx + 1 < sub.length()) ? sub.substring(slashIdx + 1) : sub;
                }
            }
            return lastSegment.trim();
        }
        return getString(R.string.storage_folder_default_name);
    }

    private String getResolvedFolderName(@NonNull StorageLocationStore store) {
        String name = store.getDisplayName();
        if (name != null && !name.trim().isEmpty()) {
            return name.trim();
        }
        return getString(R.string.storage_folder_default_name);
    }

    private void updateStorageLocationBadge() {
        if (btnStorageLocation == null || photoSaver == null) return;
        StorageLocationStore store = photoSaver.getStorageLocationStore();
        String treeUri = store.getTreeUri();
        if (treeUri == null || treeUri.isEmpty()) {
            btnStorageLocation.setText(R.string.storage_location_internal);
            btnStorageLocation.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            String folderName = getResolvedFolderName(store);
            if (photoSaver.isExternalLocationAvailable()) {
                btnStorageLocation.setText(getString(R.string.storage_location_folder, folderName));
                btnStorageLocation.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan));
            } else {
                btnStorageLocation.setText(getString(R.string.storage_location_fallback, folderName));
                btnStorageLocation.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
            }
        }
    }

    private void toggleNoiseReductionProfile() {
        if (cameraController.getNoiseReductionProfile() == CameraController.NoiseReductionProfile.STOCK_HQ) {
            cameraController.setNoiseReductionProfile(CameraController.NoiseReductionProfile.STAR_SAFE);
            btnNrMode.setText("Star-Safe");
            btnNrMode.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
            Toast.makeText(this, "NR: Astro Star-Safe (Minimal NR for Pinpoint Stars)", Toast.LENGTH_SHORT).show();
        } else {
            cameraController.setNoiseReductionProfile(CameraController.NoiseReductionProfile.STOCK_HQ);
            btnNrMode.setText("Stock HQ");
            btnNrMode.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan));
            Toast.makeText(this, "NR: Stock HQ (High Quality Denoising)", Toast.LENGTH_SHORT).show();
        }
        updateHudDisplay();
    }

    private void updateHudDisplay() {
        int iso = cameraController.getCurrentIso();
        String isoStr = (iso > 0) ? "ISO " + iso : "ISO AUTO";

        long expNs = cameraController.getCurrentExposureNs();
        String expStr = (expNs > 0) ? formatShutterSpeed(expNs) : "AUTO";

        float focus = cameraController.getCurrentFocusDistance();
        String focusStr;
        if (focus < 0f) {
            focusStr = "AF";
        } else if (focus == 0.0f) {
            focusStr = "MF ∞";
        } else {
            focusStr = String.format(Locale.US, "MF %.1fm", (1.0f / focus));
        }

        int kelvin = cameraController.getCurrentKelvin();
        String wbStr = (kelvin > 0) ? kelvin + "K" : "WB AUTO";

        String formatStr;
        switch (cameraController.getCaptureFormat()) {
            case RAW: formatStr = "RAW"; break;
            case JPEG: formatStr = "JPEG"; break;
            case RAW_AND_JPEG: default: formatStr = "RAW+JPG"; break;
        }

        String nrStr = (cameraController.getNoiseReductionProfile() == CameraController.NoiseReductionProfile.STOCK_HQ)
                ? "HQ NR" : "Star-Safe";

        StringBuilder sb = new StringBuilder();
        sb.append(isoStr).append(" • ")
          .append(expStr).append(" • ")
          .append(focusStr).append(" • ")
          .append(wbStr).append(" • ")
          .append(formatStr).append(" • ")
          .append(nrStr);
        if (isPowerSaveActive) {
            sb.append(" • PWR SAVE");
        }
        if (halClampedWarning != null) {
            sb.append(" • ").append(halClampedWarning);
        }

        tvHudStatus.setText(sb.toString());
    }

    private void refreshPowerSaveState() {
        boolean active = (powerManager != null && powerManager.isPowerSaveMode());
        if (active != isPowerSaveActive) {
            isPowerSaveActive = active;
            updateHudDisplay();
        } else {
            isPowerSaveActive = active;
        }
    }

    private void setDimDisplay(boolean dim) {
        if (isDimMode == dim) return;
        isDimMode = dim;

        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (dim) {
            savedScreenBrightness = lp.screenBrightness;
            lp.screenBrightness = 0.01f;
            getWindow().setAttributes(lp);

            // Keeping TextureView INVISIBLE preserves SurfaceTexture without reconfiguring CameraCaptureSession
            if (textureView != null) {
                textureView.setVisibility(View.INVISIBLE);
            }
            closeDrawer();
            overlayDimScreen.setVisibility(View.VISIBLE);
            updateDimOverlayStatus(tvCaptureStatus.getText().toString());
        } else {
            lp.screenBrightness = savedScreenBrightness;
            getWindow().setAttributes(lp);

            overlayDimScreen.setVisibility(View.GONE);
            if (textureView != null) {
                textureView.setVisibility(View.VISIBLE);
                if (textureView.getWidth() > 0 && textureView.getHeight() > 0) {
                    cameraController.configureTransform(textureView.getWidth(), textureView.getHeight());
                }
            }
            updateHudDisplay();
        }
    }

    private void updateDimOverlayStatus(String status) {
        if (tvDimStatus == null) return;
        if (isPowerSaveActive) {
            tvDimStatus.setText(status + "\n[Battery Saver Active • Quality Locked]");
        } else {
            tvDimStatus.setText(status);
        }
    }

    private void checkIntervalSettingsWarning() {
        String warning = intervalometerController.validateSettings();
        if (warning != null) {
            tvIntervalWarning.setVisibility(View.VISIBLE);
            tvIntervalWarning.setText(warning);
        } else {
            tvIntervalWarning.setVisibility(View.GONE);
        }
    }

    private void startExposureCountdown(long totalDurationMs) {
        if (exposureCountdownTimer != null) {
            exposureCountdownTimer.cancel();
        }

        if (totalDurationMs >= 1000) {
            // Update at 1 Hz (instead of 5 Hz) to avoid unnecessary main-thread UI redraws
            exposureCountdownTimer = new CountDownTimer(totalDurationMs, 1000) {
                @Override
                public void onTick(long millisUntilFinished) {
                    long secLeft = (long) Math.ceil(millisUntilFinished / 1000.0);
                    String text = "Exposing… " + secLeft + "s";
                    if (isDimMode) {
                        updateDimOverlayStatus(text);
                    } else {
                        tvCaptureStatus.setText(text);
                    }
                }

                @Override
                public void onFinish() {
                    if (isDimMode) {
                        updateDimOverlayStatus("Saving…");
                    } else {
                        tvCaptureStatus.setText("Saving…");
                    }
                }
            }.start();
        } else {
            if (isDimMode) {
                updateDimOverlayStatus("Processing…");
            } else {
                tvCaptureStatus.setText("Processing…");
            }
        }
    }

    private void updateThumbnail(final Uri imageUri) {
        if (imageUri == null || thumbnailExecutor.isShutdown()) return;
        thumbnailExecutor.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap decoded = null;
                try {
                    BitmapFactory.Options boundsOpts = new BitmapFactory.Options();
                    boundsOpts.inJustDecodeBounds = true;
                    try (InputStream boundsStream = getContentResolver().openInputStream(imageUri)) {
                        if (boundsStream == null) return;
                        BitmapFactory.decodeStream(boundsStream, null, boundsOpts);
                    }

                    int sample = 1;
                    while ((boundsOpts.outWidth / (sample * 2)) >= 128
                            && (boundsOpts.outHeight / (sample * 2)) >= 128) {
                        sample *= 2;
                    }

                    BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
                    decodeOpts.inSampleSize = sample;
                    try (InputStream imgStream = getContentResolver().openInputStream(imageUri)) {
                        if (imgStream != null) {
                            decoded = BitmapFactory.decodeStream(imgStream, null, decodeOpts);
                        }
                    }
                } catch (Exception ignored) {
                }

                final Bitmap finalBm = decoded;
                if (finalBm != null) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                ivLastPhotoThumbnail.setImageBitmap(finalBm);
                            } else {
                                finalBm.recycle();
                            }
                        }
                    });
                }
            }
        });
    }

    private String formatTime(long millis) {
        long sec = (millis / 1000) % 60;
        long min = (millis / (1000 * 60)) % 60;
        long hours = (millis / (1000 * 60 * 60));
        if (hours > 0) {
            return String.format(Locale.US, "%02d:%02d:%02d", hours, min, sec);
        } else {
            return String.format(Locale.US, "%02d:%02d", min, sec);
        }
    }

    private void triggerTactileHaptic() {
        if (vibrator != null && vibrator.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(40);
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    triggerCaptureFromHardwareButton();
                }
                return true;
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void triggerCaptureFromHardwareButton() {
        if (isIntervalMode) {
            if (btnIntervalAction != null && btnIntervalAction.isEnabled()) {
                btnIntervalAction.performClick();
            }
        } else {
            if (btnShutterTrigger != null && btnShutterTrigger.isEnabled()) {
                btnShutterTrigger.performClick();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPowerSaveState();
        updateStorageLocationBadge();
        if (!isPowerSaveReceiverRegistered) {
            registerReceiver(powerSaveReceiver, new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED));
            isPowerSaveReceiverRegistered = true;
        }
        cameraController.startBackgroundThread();

        boolean perm = hasRequiredPermissions();
        boolean texAvail = textureView != null && textureView.isAvailable();
        android.util.Log.i("AstroCam", "onResume: hasPerm=" + perm + ", texAvail=" + texAvail);

        if (perm) {
            if (texAvail) {
                cameraController.openCamera();
            }
        } else {
            requestRequiredPermissions();
        }
    }

    @Override
    protected void onPause() {
        if (isPowerSaveReceiverRegistered) {
            try {
                unregisterReceiver(powerSaveReceiver);
            } catch (IllegalArgumentException ignored) {}
            isPowerSaveReceiverRegistered = false;
        }
        if (isDimMode) {
            setDimDisplay(false);
        }
        if (exposureCountdownTimer != null) {
            exposureCountdownTimer.cancel();
            exposureCountdownTimer = null;
        }
        if (intervalometerController.isRunning()) {
            intervalometerController.stopSequence();
        }
        cameraController.closeCamera();
        cameraController.stopBackgroundThread();
        btnShutterTrigger.setEnabled(true);
        btnShutterTrigger.setAlpha(1.0f);
        tvCaptureStatus.setText("READY");
        tvCaptureStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        cameraController.setEventListener(null);
        intervalometerController.setListener(null);
        thumbnailExecutor.shutdown();
        photoSaver.release();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (textureView != null && textureView.getWidth() > 0 && textureView.getHeight() > 0) {
            cameraController.configureTransform(textureView.getWidth(), textureView.getHeight());
        }
    }

    private final TextureView.SurfaceTextureListener surfaceTextureListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
            cameraController.openCamera();
            cameraController.configureTransform(width, height);
        }

        @Override
        public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
            cameraController.configureTransform(width, height);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {}
    };

    private boolean hasRequiredPermissions() {
        boolean camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            boolean storage = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            return camera && storage;
        }
        return camera;
    }

    private void requestRequiredPermissions() {
        List<String> list = new ArrayList<>();
        list.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        ActivityCompat.requestPermissions(this, list.toArray(new String[0]), REQUEST_PERMISSIONS_CODE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS_CODE) {
            if (hasRequiredPermissions()) {
                if (textureView.isAvailable()) {
                    cameraController.openCamera();
                } else {
                    textureView.setSurfaceTextureListener(surfaceTextureListener);
                }
            } else {
                Toast.makeText(this, "Camera permission is necessary for AstroCam to operate.", Toast.LENGTH_LONG).show();
            }
        }
    }
}
