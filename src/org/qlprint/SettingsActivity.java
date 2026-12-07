package org.qlprint;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.print.PrintAttributes;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Modern Day/Night Cards UI for QL-Printer:
 * 1. Onboarding banner (auto-hides once enabled in Android Printing)
 * 2. Dedicated Printer Status & Diagnostics Card (live loaded media, print
 * engine state,
 * queued jobs, port health, firmware, uptime, and actionable error hints)
 * 3. Multi-Printer mDNS Discovery & Management Card
 * 4. Instant-saving Print Defaults Card (auto-crop, auto-length, Atkinson
 * dithering, cutter mode)
 * 5. Collapsible Advanced & Diagnostics Card (threshold, length guard,
 * self-test, crash log)
 */
public class SettingsActivity extends Activity {

    private static final Integer[] ROLL_WIDTHS = { 12, 29, 38, 50, 54, 62, 102, 103 };

    private SharedPreferences prefs;
    private String selectedPrinterId;
    private QlNet.PortHealth lastPortHealth;
    private BrotherRaster.DetectedMedia lastLiveTelemetry;
    private volatile boolean scanning = false;
    private volatile boolean pollInFlight = false;
    private final Handler pollHandler = new Handler(Looper.getMainLooper());

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!UiHelper.isActivityAlive(SettingsActivity.this))
                return;
            PrinterStore.PrinterEntry cur = activePrinter();
            if (cur != null && !scanning && !pollInFlight) {
                pollInFlight = true;
                final PrinterStore.PrinterEntry target = cur;
                final int timeoutMs = PrinterStore.readNetTimeoutMs(prefs);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            final BrotherRaster.DetectedMedia det = QlNet.detectMedia(target.ip, target.port,
                                    target.model, timeoutMs, timeoutMs);
                            boolean reachable = det != null || QlNet.probe(target.ip, target.port, Math.min(800, timeoutMs));
                            PrinterStore.updateSensor(SettingsActivity.this, target.id, det, reachable);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (!UiHelper.isActivityAlive(SettingsActivity.this))
                                        return;
                                    lastLiveTelemetry = det;
                                    refreshStatusCard();
                                    refreshPrintersList();
                                }
                            });
                        } finally {
                            pollInFlight = false;
                        }
                    }
                }).start();
            }
            pollHandler.postDelayed(this, PrinterStore.readPollIntervalMs(prefs));
        }
    };

    // Onboarding card
    private LinearLayout onboardingCard;

    // Dedicated Printer Status & Diagnostics Card views
    private LinearLayout statusSwitcherRow;
    private TextView stPrinterName, stStatePill;
    private TextView stMediaTitle, stMediaGeom, stMediaSource;
    private TextView stPrintQueue, stReasons, stNetwork, stPorts, stFirmware, stServiceCheck;
    private LinearLayout reprintPanel;
    private TextView stReprintDetails, stReprintBtn;
    private TextView stActionFeedback;

    // Printers list card
    private LinearLayout printersListBox;
    private TextView printersHint;

    // Collapsible advanced section
    private LinearLayout advancedContent;
    private TextView advToggleChip;
    private boolean advancedExpanded = false;
    private TextView advDarkVal, advGammaVal, advSharpVal, advCropVal, advPollVal;
    private EditText maxLenEdit, netTimeoutEdit;
    private Switch autoContrastSw, allowLongSw;
    private boolean suppressAdvWatchers = false;
    private TextView diagLogOut;
    private LinearLayout previewPermBanner;
    private TextView permStatusBtn;
    private Runnable activePermDialogRefresh = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("ql", MODE_PRIVATE);
        CrashLog.install(this);
        Rasterizer.initLabelNet(this);

        if (savedInstanceState != null) {
            selectedPrinterId = savedInstanceState.getString("selected_printer_id", selectedPrinterId);
            advancedExpanded = savedInstanceState.getBoolean("advanced_expanded", false);
        } else if (getIntent() != null && getIntent().hasExtra("printer_id")) {
            selectedPrinterId = getIntent().getStringExtra("printer_id");
        }
        setContentView(buildUi());
        if (advancedExpanded && advancedContent != null && advToggleChip != null) {
            advancedContent.setVisibility(View.VISIBLE);
            advToggleChip.setText("\u25B4");
        }
        scanning = true;
        refreshAllUi();
        runMdnsAndRefreshStatus(false);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (selectedPrinterId != null) {
            outState.putString("selected_printer_id", selectedPrinterId);
        }
        outState.putBoolean("advanced_expanded", advancedExpanded);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionUi();
        refreshAllUi();
        PrinterStore.PrinterEntry cur = activePrinter();
        if (!scanning && (cur == null || !cur.online)) {
            runMdnsAndRefreshStatus(false);
        }
        pollHandler.removeCallbacksAndMessages(null);
        pollHandler.postDelayed(pollRunnable, PrinterStore.readPollIntervalMs(prefs));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPermissionUi();
    }

    private void refreshPermissionUi() {
        if (previewPermBanner != null) {
            UiHelper.refreshPreviewPermBanner(this, previewPermBanner, prefs, new Runnable() {
                @Override
                public void run() {
                    showPermissionsDialog();
                }
            });
        }
        if (permStatusBtn != null) {
            int granted = UiHelper.countGrantedSetupItems(this);
            permStatusBtn.setText(granted >= 3
                    ? getString(R.string.btn_perm_all_ok, granted, 3)
                    : getString(R.string.btn_perm_progress_fmt, granted, 3));
        }
        if (activePermDialogRefresh != null) {
            activePermDialogRefresh.run();
        }
    }

    @Override
    protected void onPause() {
        pollHandler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    private boolean isServiceEnabled() {
        return QlPrintService.isServiceEnabled(this);
    }

    private PrinterStore.PrinterEntry activePrinter() {
        if (selectedPrinterId != null && !selectedPrinterId.isEmpty()) {
            PrinterStore.PrinterEntry e = PrinterStore.getById(this, selectedPrinterId);
            if (e != null)
                return e;
        }
        PrinterStore.PrinterEntry def = PrinterStore.getDefaultPrinter(this);
        if (def != null)
            selectedPrinterId = def.id;
        return def;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiHelper.dp(this, 16);
        root.setPadding(pad, pad, pad, pad);

        root.addView(UiHelper.headerBar(this, getString(R.string.app_name),
                getString(R.string.app_subtitle)));

        // ---- 1. Onboarding Banner Card (auto-hides when service is enabled) ----
        onboardingCard = UiHelper.card(this);
        onboardingCard.addView(UiHelper.sectionTitle(this, getString(R.string.onboarding_title)));
        onboardingCard.addView(UiHelper.bodyText(this, getString(R.string.onboarding_body), true));
        LinearLayout.LayoutParams enableLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        enableLp.topMargin = UiHelper.dp(this, 10);
        onboardingCard.addView(UiHelper.primaryButton(this, getString(R.string.btn_open_print_settings),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAndroidPrintSettings();
                    }
                }), enableLp);
        LinearLayout.LayoutParams permObLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        permObLp.topMargin = UiHelper.dp(this, 8);
        onboardingCard.addView(UiHelper.chipButton(this, getString(R.string.btn_setup_permissions),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showPermissionsDialog();
                    }
                }), permObLp);
        root.addView(onboardingCard);

        // ---- 2. Dedicated Printer Status & Diagnostics Card ----
        LinearLayout statusCard = UiHelper.card(this);

        HorizontalScrollView switcherScroll = new HorizontalScrollView(this);
        switcherScroll.setHorizontalScrollBarEnabled(false);
        statusSwitcherRow = new LinearLayout(this);
        statusSwitcherRow.setOrientation(LinearLayout.HORIZONTAL);
        switcherScroll.addView(statusSwitcherRow);
        statusCard.addView(switcherScroll);

        stPrinterName = new TextView(this);
        stPrinterName.setTextSize(17);
        stPrinterName.setTypeface(null, Typeface.BOLD);
        stPrinterName.setTextColor(UiHelper.color(this, R.color.text_primary));
        stStatePill = UiHelper.pill(this, getString(R.string.pill_checking),
                R.drawable.bg_pill_info, R.color.status_info_fg);
        LinearLayout stTop = UiHelper.headerWithAction(this, stPrinterName, stStatePill);
        stTop.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 6));
        statusCard.addView(stTop);

        // Highlighted Loaded Media Sub-panel
        LinearLayout mediaPanel = UiHelper.subPanel(this);
        TextView mediaLbl = UiHelper.bodyText(this, getString(R.string.loaded_media_header), true);
        mediaLbl.setTextSize(11);
        mediaLbl.setTypeface(null, Typeface.BOLD);
        mediaPanel.addView(mediaLbl);

        stMediaTitle = new TextView(this);
        stMediaTitle.setTextSize(16);
        stMediaTitle.setTypeface(null, Typeface.BOLD);
        stMediaTitle.setTextColor(UiHelper.color(this, R.color.text_primary));
        stMediaTitle.setPadding(0, UiHelper.dp(this, 2), 0, UiHelper.dp(this, 2));
        mediaPanel.addView(stMediaTitle);

        stMediaGeom = UiHelper.bodyText(this, "", true);
        mediaPanel.addView(stMediaGeom);

        stMediaSource = UiHelper.bodyText(this, "", true);
        stMediaSource.setTextSize(12);
        mediaPanel.addView(stMediaSource);
        statusCard.addView(mediaPanel);

        // Diagnostic Telemetry Key-Value Rows
        stPrintQueue = new TextView(this);
        stReasons = new TextView(this);
        stNetwork = new TextView(this);
        stPorts = new TextView(this);
        stFirmware = new TextView(this);
        stServiceCheck = new TextView(this);

        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_print_status), stPrintQueue));
        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_diagnostics), stReasons));
        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_network), stNetwork));
        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_ports), stPorts));
        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_firmware), stFirmware));
        statusCard.addView(UiHelper.kvRow(this, getString(R.string.kv_android_service), stServiceCheck));

        permStatusBtn = UiHelper.chipButton(this, getString(R.string.btn_setup_permissions),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showPermissionsDialog();
                    }
                });
        LinearLayout.LayoutParams permBtnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        permBtnLp.topMargin = UiHelper.dp(this, 8);
        statusCard.addView(permStatusBtn, permBtnLp);

        // Quick Actions Row (responsive: horizontal on normal fonts, stacked full-width on large fonts)
        TextView btnRefresh = UiHelper.chipButton(this, getString(R.string.btn_refresh), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshActivePrinterLive(true);
            }
        });
        TextView btnTest = UiHelper.chipButton(this, getString(R.string.btn_test_print), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                testPrintActive();
            }
        });
        TextView btnWeb = UiHelper.chipButton(this, getString(R.string.btn_web_ui), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openWebUi();
            }
        });
        LinearLayout stActions = UiHelper.buttonRow(this, btnRefresh, btnTest, btnWeb);
        stActions.setPadding(0, UiHelper.dp(this, 10), 0, 0);
        statusCard.addView(stActions);

        LinearLayout.LayoutParams qtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qtLp.topMargin = UiHelper.dp(this, 8);
        statusCard.addView(UiHelper.primaryButton(this, getString(R.string.btn_quick_text), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(SettingsActivity.this, SharePrintActivity.class);
                i.putExtra("quick_text_mode", true);
                startActivity(i);
            }
        }), qtLp);

        // Dedicated Last Printed Label Panel (clean separation of details + 1-tap Reprint button)
        reprintPanel = UiHelper.subPanel(this);
        reprintPanel.setVisibility(View.GONE);
        TextView rpHdr = UiHelper.bodyText(this, getString(R.string.reprint_section_label), true);
        rpHdr.setTextSize(11);
        rpHdr.setTypeface(null, Typeface.BOLD);
        reprintPanel.addView(rpHdr);

        stReprintDetails = UiHelper.bodyText(this, "", false);
        stReprintDetails.setPadding(0, UiHelper.dp(this, 2), 0, UiHelper.dp(this, 8));
        reprintPanel.addView(stReprintDetails);

        stReprintBtn = UiHelper.chipButton(this, getString(R.string.btn_reprint_last), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reprintLastJob();
            }
        });
        reprintPanel.addView(stReprintBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        statusCard.addView(reprintPanel);

        stActionFeedback = UiHelper.bodyText(this, "", true);
        stActionFeedback.setPadding(0, UiHelper.dp(this, 8), 0, 0);
        stActionFeedback.setVisibility(View.GONE);
        statusCard.addView(stActionFeedback);

        root.addView(statusCard);

        // ---- 3. Saved & Discovered Printers Card ----
        LinearLayout printersCard = UiHelper.card(this);
        printersCard.addView(UiHelper.sectionTitle(this, getString(R.string.printers_section)));
        printersHint = UiHelper.bodyText(this, getString(R.string.printers_hint), true);
        printersCard.addView(printersHint);

        printersListBox = new LinearLayout(this);
        printersListBox.setOrientation(LinearLayout.VERTICAL);
        printersListBox.setPadding(0, UiHelper.dp(this, 6), 0, UiHelper.dp(this, 6));
        printersCard.addView(printersListBox);

        TextView btnDiscover = UiHelper.chipButton(this, getString(R.string.btn_auto_discover), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runMdnsAndRefreshStatus(true);
            }
        });
        TextView btnAddIp = UiHelper.chipButton(this, getString(R.string.btn_add_ip), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddByIpDialog();
            }
        });
        printersCard.addView(UiHelper.buttonRow(this, btnDiscover, btnAddIp));
        root.addView(printersCard);

        // ---- 4. Print Defaults Card (instant-save toggles) ----
        LinearLayout defCard = UiHelper.card(this);
        defCard.addView(UiHelper.sectionTitle(this, getString(R.string.print_defaults_section)));

        defCard.addView(UiHelper.switchRow(this, getString(R.string.sw_preview_print),
                getString(R.string.sw_preview_print_sub),
                PrinterStore.readPreviewPrintService(prefs),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("preview_print_service", checked).apply();
                        refreshPermissionUi();
                        if (checked && !QlPrintService.canOverlayPopup(SettingsActivity.this)) {
                            showPermissionsDialog();
                        }
                    }
                }));

        previewPermBanner = UiHelper.buildPreviewPermBanner(this);
        UiHelper.refreshPreviewPermBanner(this, previewPermBanner, prefs, new Runnable() {
            @Override
            public void run() {
                showPermissionsDialog();
            }
        });
        defCard.addView(previewPermBanner);

        defCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_crop),
                getString(R.string.sw_auto_crop_sub),
                prefs.getBoolean("auto_crop", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("auto_crop", checked).apply();
                    }
                }));

        defCard.addView(UiHelper.switchRow(this, getString(R.string.sw_auto_length),
                getString(R.string.sw_auto_length_sub),
                prefs.getBoolean("auto_doc_length", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("auto_doc_length", checked).apply();
                    }
                }));

        defCard.addView(UiHelper.switchRow(this, getString(R.string.sw_split_multi),
                getString(R.string.sw_split_multi_sub),
                prefs.getBoolean("split_multi", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("split_multi", checked).apply();
                    }
                }));

        defCard.addView(UiHelper.switchRow(this, getString(R.string.sw_hq),
                getString(R.string.sw_hq_sub),
                prefs.getBoolean("hq", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("hq", checked).apply();
                    }
                }));

        defCard.addView(UiHelper.divider(this));
        Spinner scopeSpin = UiHelper.addLabeledSpinner(this, defCard,
                getString(R.string.lbl_print_scope),
                getResources().getStringArray(R.array.print_scope_modes),
                PrinterStore.readPrintScope(prefs));
        scopeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("print_scope", pos).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        Spinner cropSpin = UiHelper.addLabeledSpinner(this, defCard,
                getString(R.string.lbl_crop_mode),
                getResources().getStringArray(R.array.crop_modes),
                PrinterStore.readCropMode(prefs));
        cropSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("crop_mode", pos).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        Spinner halftoneSpin = UiHelper.addLabeledSpinner(this, defCard,
                getString(R.string.lbl_graphics_mode),
                getResources().getStringArray(R.array.halftone_modes),
                PrinterStore.readDefaultHalftoneMode(prefs));
        halftoneSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("halftone_mode", pos)
                        .putBoolean("dither", pos == BrotherRaster.HALFTONE_DITHER).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        Spinner cutSpin = UiHelper.addLabeledSpinner(this, defCard,
                getString(R.string.lbl_cutter_mode),
                getResources().getStringArray(R.array.cut_modes),
                QlPrintService.readDefaultCutMode(prefs));
        cutSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putInt("cut_mode", pos)
                        .putBoolean("cut", pos != BrotherRaster.CUT_NONE).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(defCard);

        // ---- 5. Collapsible Advanced & Diagnostics Card ----
        LinearLayout advCard = UiHelper.card(this);
        TextView advTitle = UiHelper.sectionTitle(this, getString(R.string.advanced_section));
        advTitle.setPadding(0, 0, 0, 0);
        View.OnClickListener toggleAdv = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                advancedExpanded = !advancedExpanded;
                advancedContent.setVisibility(advancedExpanded ? View.VISIBLE : View.GONE);
                advToggleChip.setText(advancedExpanded ? "\u25B4" : "\u25BE");
            }
        };
        advToggleChip = UiHelper.chipButton(this, "\u25BE", toggleAdv);
        advToggleChip.setMinWidth(UiHelper.dp(this, 42));
        advToggleChip.setMinHeight(UiHelper.dp(this, 36));
        advToggleChip.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                UiHelper.dp(this, 10), UiHelper.dp(this, 4));
        LinearLayout advHdrRow = UiHelper.headerWithAction(this, advTitle, advToggleChip);
        advHdrRow.setClickable(true);
        advHdrRow.setOnClickListener(toggleAdv);
        advCard.addView(advHdrRow);

        advancedContent = new LinearLayout(this);
        advancedContent.setOrientation(LinearLayout.VERTICAL);
        advancedContent.setPadding(0, UiHelper.dp(this, 8), 0, 0);
        advancedContent.setVisibility(View.GONE);

        TextView[] darkOut = new TextView[1];
        advancedContent.addView(UiHelper.stepperRow(this, getString(R.string.lbl_darkness_short),
                PrinterStore.readThresholdPct(prefs) + "%",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.max(10, PrinterStore.readThresholdPct(prefs) - 5);
                        prefs.edit().putInt("threshold", nv).apply();
                        advDarkVal.setText(nv + "%");
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.min(95, PrinterStore.readThresholdPct(prefs) + 5);
                        prefs.edit().putInt("threshold", nv).apply();
                        advDarkVal.setText(nv + "%");
                    }
                }, darkOut));
        advDarkVal = darkOut[0];

        TextView[] gammaOut = new TextView[1];
        advancedContent.addView(UiHelper.stepperRow(this, getString(R.string.lbl_photo_gamma_short),
                String.format(Locale.US, "%.2f", PrinterStore.readPhotoGammaX100(prefs) / 100.0),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.max(80, PrinterStore.readPhotoGammaX100(prefs) - 5);
                        prefs.edit().putInt("photo_gamma_x100", nv).apply();
                        advGammaVal.setText(String.format(Locale.US, "%.2f", nv / 100.0));
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.min(240, PrinterStore.readPhotoGammaX100(prefs) + 5);
                        prefs.edit().putInt("photo_gamma_x100", nv).apply();
                        advGammaVal.setText(String.format(Locale.US, "%.2f", nv / 100.0));
                    }
                }, gammaOut));
        advGammaVal = gammaOut[0];

        TextView[] sharpOut = new TextView[1];
        advancedContent.addView(UiHelper.stepperRow(this, getString(R.string.lbl_photo_sharpen),
                PrinterStore.readPhotoSharpenPct(prefs) + "%",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.max(0, PrinterStore.readPhotoSharpenPct(prefs) - 5);
                        prefs.edit().putInt("photo_sharpen_pct", nv).apply();
                        advSharpVal.setText(nv + "%");
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.min(100, PrinterStore.readPhotoSharpenPct(prefs) + 5);
                        prefs.edit().putInt("photo_sharpen_pct", nv).apply();
                        advSharpVal.setText(nv + "%");
                    }
                }, sharpOut));
        advSharpVal = sharpOut[0];

        LinearLayout contrastRow = UiHelper.switchRow(this, getString(R.string.sw_photo_contrast),
                getString(R.string.sw_photo_contrast_sub),
                PrinterStore.readPhotoAutoContrast(prefs),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (!suppressAdvWatchers) {
                            prefs.edit().putBoolean("photo_auto_contrast", checked).apply();
                        }
                    }
                });
        autoContrastSw = findSwitch(contrastRow);
        advancedContent.addView(contrastRow);

        advancedContent.addView(UiHelper.divider(this));

        TextView[] cropOut = new TextView[1];
        advancedContent.addView(UiHelper.stepperRow(this, getString(R.string.lbl_crop_margin),
                PrinterStore.readCropMarginMm(prefs) + " mm",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.max(0, PrinterStore.readCropMarginMm(prefs) - 1);
                        prefs.edit().putInt("crop_margin_mm", nv).apply();
                        advCropVal.setText(nv + " mm");
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int nv = Math.min(10, PrinterStore.readCropMarginMm(prefs) + 1);
                        prefs.edit().putInt("crop_margin_mm", nv).apply();
                        advCropVal.setText(nv + " mm");
                    }
                }, cropOut));
        advCropVal = cropOut[0];

        TextView[] pollOut = new TextView[1];
        advancedContent.addView(UiHelper.stepperRow(this, getString(R.string.lbl_poll_interval),
                PrinterStore.readPollIntervalSec(prefs) + " s",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int curV = PrinterStore.readPollIntervalSec(prefs);
                        int nv = Math.max(2, curV > 10 ? curV - 5 : curV - 1);
                        prefs.edit().putInt("poll_interval_sec", nv).apply();
                        advPollVal.setText(nv + " s");
                        pollHandler.removeCallbacksAndMessages(null);
                        pollHandler.postDelayed(pollRunnable, nv * 1000L);
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int curV = PrinterStore.readPollIntervalSec(prefs);
                        int nv = Math.min(60, curV >= 10 ? curV + 5 : curV + 1);
                        prefs.edit().putInt("poll_interval_sec", nv).apply();
                        advPollVal.setText(nv + " s");
                        pollHandler.removeCallbacksAndMessages(null);
                        pollHandler.postDelayed(pollRunnable, nv * 1000L);
                    }
                }, pollOut));
        advPollVal = pollOut[0];

        advancedContent.addView(UiHelper.divider(this));

        TextView maxLenLbl = UiHelper.bodyText(this, getString(R.string.lbl_max_len), true);
        maxLenLbl.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 4));
        advancedContent.addView(maxLenLbl);
        maxLenEdit = UiHelper.styledInput(this, "250", InputType.TYPE_CLASS_NUMBER);
        maxLenEdit.setText(String.valueOf(PrinterStore.readMaxLenMm(prefs)));
        maxLenEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressAdvWatchers) return;
                int v = parseInt(maxLenEdit, PrinterStore.DEFAULT_MAX_LEN_MM);
                if (v >= 30 && v <= 3000) prefs.edit().putInt("max_len_mm", v).apply();
            }
        });
        advancedContent.addView(maxLenEdit);

        LinearLayout longRow = UiHelper.switchRow(this, getString(R.string.sw_allow_long),
                getString(R.string.sw_allow_long_sub),
                prefs.getBoolean("allow_long", false),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (!suppressAdvWatchers) {
                            prefs.edit().putBoolean("allow_long", checked).apply();
                        }
                    }
                });
        allowLongSw = findSwitch(longRow);
        advancedContent.addView(longRow);

        TextView netToLbl = UiHelper.bodyText(this, getString(R.string.lbl_net_timeout), true);
        netToLbl.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 4));
        advancedContent.addView(netToLbl);
        netTimeoutEdit = UiHelper.styledInput(this, "1500", InputType.TYPE_CLASS_NUMBER);
        netTimeoutEdit.setText(String.valueOf(PrinterStore.readNetTimeoutMs(prefs)));
        netTimeoutEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressAdvWatchers) return;
                int v = parseInt(netTimeoutEdit, PrinterStore.DEFAULT_NET_TIMEOUT_MS);
                if (v >= 500 && v <= 10000) prefs.edit().putInt("net_timeout_ms", v).apply();
            }
        });
        advancedContent.addView(netTimeoutEdit);

        TextView btnResetAdv = UiHelper.chipButton(this, getString(R.string.btn_reset_adv), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                PrinterStore.resetAdvancedDefaults(prefs);
                syncAdvancedFields();
                Toast.makeText(SettingsActivity.this, getString(R.string.fb_defaults_reset),
                        Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams rstLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rstLp.topMargin = UiHelper.dp(this, 10);
        advancedContent.addView(btnResetAdv, rstLp);

        TextView btnSelfTest = UiHelper.chipButton(this, getString(R.string.btn_run_self_test), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runSelfTest();
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = UiHelper.dp(this, 8);
        stLp.bottomMargin = UiHelper.dp(this, 8);
        advancedContent.addView(btnSelfTest, stLp);

        TextView btnViewLog = UiHelper.chipButton(this, getString(R.string.btn_view_log), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String log = CrashLog.read(SettingsActivity.this);
                diagLogOut.setText(log.isEmpty() ? getString(R.string.no_log_entries) : log);
            }
        });
        TextView btnShareLog = UiHelper.chipButton(this, getString(R.string.btn_share_log), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String log = CrashLog.read(SettingsActivity.this);
                if (log.isEmpty()) {
                    Toast.makeText(SettingsActivity.this, getString(R.string.no_log_entries), Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, log);
                startActivity(Intent.createChooser(i, getString(R.string.share_log_title)));
            }
        });
        TextView btnClearLog = UiHelper.chipButton(this, getString(R.string.btn_clear_log), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CrashLog.clear(SettingsActivity.this);
                diagLogOut.setText(getString(R.string.log_cleared));
            }
        });
        advancedContent.addView(UiHelper.buttonRow(this, btnViewLog, btnShareLog, btnClearLog));

        diagLogOut = UiHelper.bodyText(this, "", true);
        diagLogOut.setTextSize(12);
        diagLogOut.setPadding(0, UiHelper.dp(this, 8), 0, 0);
        advancedContent.addView(diagLogOut);

        advCard.addView(advancedContent);
        root.addView(advCard);

        String verFull = UiHelper.appVersionFull(this);
        if (!verFull.isEmpty()) {
            TextView verFooter = UiHelper.bodyText(this,
                    getString(R.string.app_name) + " " + verFull, true);
            verFooter.setTextSize(12);
            verFooter.setGravity(Gravity.CENTER);
            verFooter.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 8));
            root.addView(verFooter);
        }

        scroll.addView(root);
        return scroll;
    }

    private void refreshAllUi() {
        onboardingCard.setVisibility(isServiceEnabled() ? View.GONE : View.VISIBLE);
        refreshPermissionUi();
        refreshStatusCard();
        refreshPrintersList();
    }

    private void refreshStatusCard() {
        List<PrinterStore.PrinterEntry> all = PrinterStore.loadAll(this);
        PrinterStore.PrinterEntry cur = activePrinter();

        // Printer switcher pills (when 2+ printers exist)
        statusSwitcherRow.removeAllViews();
        if (all.size() > 1) {
            for (final PrinterStore.PrinterEntry e : all) {
                boolean selected = cur != null && e.id.equals(cur.id);
                TextView pill = UiHelper.pill(this, e.displayTitle(),
                        selected ? R.drawable.bg_btn_primary : R.drawable.bg_chip,
                        selected ? R.color.accent_text : R.color.chip_fg);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = UiHelper.dp(this, 8);
                lp.bottomMargin = UiHelper.dp(this, 8);
                pill.setClickable(true);
                pill.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        selectedPrinterId = e.id;
                        lastPortHealth = null;
                        lastLiveTelemetry = null;
                        refreshAllUi();
                        refreshActivePrinterLive(false);
                    }
                });
                statusSwitcherRow.addView(pill, lp);
            }
        }

        boolean svcOn = isServiceEnabled();
        if (cur == null) {
            if (scanning) {
                stPrinterName.setText(getString(R.string.searching_wifi));
                UiHelper.applyLedStyle(this, stStatePill, getString(R.string.pill_scanning),
                        BrotherRaster.LED_BLUE, BrotherRaster.BLINK_SLOW);
                stMediaTitle.setText(getString(R.string.auto_finding_printer));
                stMediaGeom.setText(getString(R.string.checking_mdns_subnet));
                stMediaSource.setText("");
                stReasons.setText(getString(R.string.scanning_network_auto));
                stReasons.setTextColor(UiHelper.color(this, R.color.text_primary));
            } else {
                stPrinterName.setText(getString(R.string.no_printer_found_title));
                UiHelper.applyLedStyle(this, stStatePill, getString(R.string.pill_not_found),
                        BrotherRaster.LED_ORANGE, BrotherRaster.BLINK_STEADY);
                stMediaTitle.setText(getString(R.string.no_printer_found_hint));
                stMediaGeom.setText(getString(R.string.supports_dk_rolls));
                stMediaSource.setText("");
                stReasons.setText(getString(R.string.no_printer_responded));
                stReasons.setTextColor(UiHelper.color(this, R.color.status_warn_fg));
            }
            stPrintQueue.setText("\u2014");
            stNetwork.setText("\u2014");
            stPorts.setText("\u2014");
            stFirmware.setText("\u2014");
            stServiceCheck.setText(getString(svcOn ? R.string.service_enabled_full : R.string.service_disabled_full));
            reprintPanel.setVisibility(View.GONE);
            return;
        }

        stPrinterName.setText(cur.displayTitle());

        BrotherRaster.IssueInfo issue = cur.classifyIssue();
        UiHelper.applyStatusPill(this, stStatePill, issue, null);

        // Loaded media panel (Metric/Imperial auto-unit, no protocol clutter)
        boolean imp = UiHelper.isImperial(this);
        if (cur.effectiveIsDieCut()) {
            BrotherRaster.DieCutSpec spec = BrotherRaster.lookupDieCut(cur.effectiveDieCutId());
            int[] dims = BrotherRaster.dieCutDimsMm(spec);
            stMediaTitle.setText(getString(R.string.media_diecut_fmt,
                    BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true)));
            stMediaGeom.setText(getString(R.string.media_diecut_geom, spec.printablePx, spec.rows));
        } else {
            int rMm = cur.effectiveRollMm();
            int[] rp = BrotherRaster.rollParams(rMm);
            String wFmt = BrotherRaster.formatMeasure(rMm, imp, true);
            stMediaTitle.setText(cur.effectiveTwoColor()
                    ? getString(R.string.media_twocolor_fmt, wFmt)
                    : getString(R.string.media_roll_fmt, wFmt));
            stMediaGeom.setText(getString(R.string.media_roll_geom, rp[1]));
        }
        String srcLine = cur.autoDetect
                ? (cur.detSource != null && !cur.detSource.isEmpty()
                        ? getString(R.string.sensor_auto_short)
                        : getString(R.string.sensor_auto_hint))
                : getString(R.string.manual_media_active);
        stMediaSource.setText(srcLine);

        // Print queue & state
        String stateWord = getString(cur.printerState == 4 ? R.string.state_printing
                : (cur.printerState == 5 ? R.string.state_stopped
                        : (cur.printerState == 3 ? R.string.state_idle
                                : (cur.online ? R.string.state_online : R.string.state_unknown))));
        StringBuilder qSb = new StringBuilder(stateWord);
        if (cur.queuedJobs >= 0) {
            qSb.append(" \u2022 ").append(getString(R.string.queue_count_fmt, cur.queuedJobs));
        }
        if (lastLiveTelemetry != null && lastLiveTelemetry.acceptingJobs != null) {
            qSb.append(" \u2022 ").append(getString(
                    lastLiveTelemetry.acceptingJobs ? R.string.accepting_jobs : R.string.paused_jobs));
        }
        stPrintQueue.setText(qSb.toString());

        // Diagnostics & localized troubleshooting hint (color-matched to hardware LED)
        if (issue.isErrorOrWarning()) {
            stReasons.setText(UiHelper.formatIssue(this, issue, true));
            stReasons.setTextColor(UiHelper.color(this, UiHelper.ledFgColorRes(issue.ledColor)));
        } else {
            stReasons.setText(getString(R.string.no_active_errors));
            stReasons.setTextColor(UiHelper.color(this, R.color.text_primary));
        }

        // Network
        stNetwork.setText(cur.ip + (cur.hostname != null && !cur.hostname.isEmpty()
                ? " (" + cur.hostname + ")"
                : ""));

        // Ports
        if (lastPortHealth != null) {
            stPorts.setText("SNMP :161" + (lastPortHealth.snmpOpen ? " \u2714" : " \u2716")
                    + "   IPP :631" + (lastPortHealth.ippOpen ? " \u2714" : " \u2716")
                    + "   HTTP :80" + (lastPortHealth.httpOpen ? " \u2714" : " \u2716")
                    + "   Raw :" + lastPortHealth.rawPort + (lastPortHealth.rawOpen ? " \u2714" : " \u2716"));
        } else {
            stPorts.setText(getString(R.string.ports_probe_hint, cur.port));
        }

        // Firmware & uptime
        String fw = (cur.firmware != null && !cur.firmware.isEmpty()) ? ("v" + cur.firmware) : "\u2014";
        String up = cur.upTimeSec >= 0 ? BrotherRaster.DetectedMedia.formatUptime(cur.upTimeSec) : "";
        stFirmware.setText(up.isEmpty() ? fw : (fw + " \u2022 " + getString(R.string.up_fmt, up)));

        // Android service + last checked timestamp
        String checkedStr = cur.lastSeenMs > 0
                ? " \u2022 " + getString(R.string.checked_time_fmt,
                        DateFormat.getTimeFormat(this).format(new Date(cur.lastSeenMs)))
                : "";
        stServiceCheck.setText(getString(svcOn ? R.string.service_active : R.string.service_disabled) + checkedStr);

        // Dedicated Last Printed Label Panel
        if (PrinterStore.hasLastJob(this)) {
            stReprintDetails.setText(PrinterStore.formatLastJobDetails(this));
            stReprintBtn.setText(getString(R.string.btn_reprint_last));
            stReprintBtn.setEnabled(true);
            reprintPanel.setVisibility(View.VISIBLE);
        } else {
            reprintPanel.setVisibility(View.GONE);
        }
    }

    private void refreshPrintersList() {
        printersListBox.removeAllViews();
        List<PrinterStore.PrinterEntry> all = PrinterStore.loadAll(this);
        String defId = PrinterStore.getDefaultPrinterId(this);

        if (all.isEmpty()) {
            printersListBox.addView(UiHelper.bodyText(this, getString(R.string.no_printers_saved), true));
            return;
        }

        PrinterStore.PrinterEntry curActive = activePrinter();
        for (final PrinterStore.PrinterEntry e : all) {
            LinearLayout row = UiHelper.subPanel(this);
            if (all.size() > 1 && curActive != null && e.id.equals(curActive.id)) {
                GradientDrawable selBg = new GradientDrawable();
                selBg.setColor(UiHelper.color(this, R.color.bg_subpanel));
                selBg.setCornerRadius(UiHelper.dp(this, 10));
                selBg.setStroke(Math.max(2, UiHelper.dp(this, 2)), UiHelper.color(this, R.color.accent));
                row.setBackground(selBg);
            }
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedPrinterId = e.id;
                    lastPortHealth = null;
                    lastLiveTelemetry = null;
                    refreshAllUi();
                    refreshActivePrinterLive(false);
                }
            });

            String title = e.displayTitle() + (e.id.equals(defId) ? "  " + getString(R.string.default_badge) : "");
            TextView tvTitle = new TextView(this);
            tvTitle.setText(title);
            tvTitle.setTextSize(14);
            tvTitle.setTypeface(null, Typeface.BOLD);
            tvTitle.setTextColor(UiHelper.color(this, R.color.text_primary));

            TextView cfg = UiHelper.chipButton(this, getString(R.string.btn_configure), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showConfigurePrinterDialog(e);
                }
            });
            cfg.setTextSize(12);
            cfg.setMinHeight(UiHelper.dp(this, 36));
            cfg.setPadding(UiHelper.dp(this, 10), UiHelper.dp(this, 4),
                    UiHelper.dp(this, 10), UiHelper.dp(this, 4));
            row.addView(UiHelper.headerWithAction(this, tvTitle, cfg));

            BrotherRaster.IssueInfo rowIssue = e.classifyIssue();
            TextView rowPill = UiHelper.pill(this, "", R.drawable.bg_pill_ok, R.color.status_ok_fg);
            rowPill.setTextSize(11);
            UiHelper.applyStatusPill(this, rowPill, rowIssue, null);

            LinearLayout metaRow = new LinearLayout(this);
            metaRow.setOrientation(UiHelper.fontScale(this) >= 1.35f
                    ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            metaRow.setGravity(Gravity.CENTER_VERTICAL);
            metaRow.setPadding(0, UiHelper.dp(this, 6), 0, 0);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.rightMargin = UiHelper.dp(this, 8);
            metaRow.addView(rowPill, plp);
            TextView subTv = UiHelper.bodyText(this,
                    e.ip + " \u2022 " + e.effectiveMediaSummary(this), true);
            metaRow.addView(subTv, new LinearLayout.LayoutParams(
                    UiHelper.fontScale(this) >= 1.35f ? ViewGroup.LayoutParams.MATCH_PARENT : 0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    UiHelper.fontScale(this) >= 1.35f ? 0f : 1f));
            row.addView(metaRow);

            if (rowIssue.isErrorOrWarning()) {
                TextView errTv = UiHelper.bodyText(this,
                        UiHelper.formatIssue(this, rowIssue, true), true);
                errTv.setTextSize(12);
                errTv.setTypeface(null, Typeface.BOLD);
                errTv.setTextColor(UiHelper.color(this, UiHelper.ledFgColorRes(rowIssue.ledColor)));
                errTv.setPadding(0, UiHelper.dp(this, 4), 0, 0);
                row.addView(errTv);
            }
            printersListBox.addView(row);
        }
    }

    private void runMdnsAndRefreshStatus(final boolean forceSubnetSweep) {
        scanning = true;
        refreshStatusCard();
        if (forceSubnetSweep)
            showFeedback(getString(R.string.fb_scanning_wifi));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<PrinterStore.PrinterEntry> all = LanDiscovery.discoverAndSync(SettingsActivity.this,
                        forceSubnetSweep);
                PrinterStore.PrinterEntry active = activePrinter();
                BrotherRaster.DetectedMedia det = null;
                QlNet.PortHealth ph = null;
                if (active != null && active.ip != null && !active.ip.trim().isEmpty()) {
                    det = QlNet.detectMedia(active.ip, active.port, active.model);
                    ph = QlNet.checkPorts(active.ip, active.port, 900);
                    PrinterStore.updateSensor(SettingsActivity.this, active.id, det,
                            det != null || ph.snmpOpen || ph.rawOpen || ph.ippOpen || ph.httpOpen);
                }
                final BrotherRaster.DetectedMedia fDet = det;
                final QlNet.PortHealth fPh = ph;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        scanning = false;
                        if (!UiHelper.isActivityAlive(SettingsActivity.this))
                            return;
                        lastLiveTelemetry = fDet;
                        lastPortHealth = fPh;
                        refreshAllUi();
                        if (forceSubnetSweep) {
                            showFeedback(all.isEmpty()
                                    ? getString(R.string.fb_scan_none)
                                    : getString(R.string.fb_scan_found, all.size()));
                        }
                    }
                });
            }
        }).start();
    }

    private void refreshActivePrinterLive(final boolean showFeedbackMsg) {
        final PrinterStore.PrinterEntry cur = activePrinter();
        if (cur == null) {
            Toast.makeText(this, getString(R.string.fb_add_printer_first), Toast.LENGTH_SHORT).show();
            return;
        }
        if (showFeedbackMsg)
            showFeedback(getString(R.string.fb_querying_sensors, cur.ip));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final BrotherRaster.DetectedMedia det = QlNet.detectMedia(cur.ip, cur.port, cur.model);
                final QlNet.PortHealth ph = QlNet.checkPorts(cur.ip, cur.port, 900);
                boolean reachable = det != null || ph.snmpOpen || ph.rawOpen || ph.ippOpen || ph.httpOpen;
                final PrinterStore.PrinterEntry updated =
                        PrinterStore.updateSensor(SettingsActivity.this, cur.id, det, reachable);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SettingsActivity.this))
                            return;
                        lastLiveTelemetry = det;
                        lastPortHealth = ph;
                        refreshAllUi();
                        if (showFeedbackMsg) {
                            showFeedback(det != null
                                    ? getString(R.string.fb_live_sensor,
                                            updated != null ? updated.effectiveMediaSummary(SettingsActivity.this) : det.describe())
                                    : getString(R.string.fb_no_sensor_resp, cur.ip));
                        }
                    }
                });
            }
        }).start();
    }

    private void showAddByIpDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiHelper.dp(this, 18);
        box.setPadding(p, p, p, 0);

        final EditText ipField = UiHelper.styledInput(this, getString(R.string.hint_printer_ip),
                InputType.TYPE_CLASS_TEXT);
        box.addView(ipField);

        final EditText portField = UiHelper.styledInput(this, getString(R.string.hint_printer_port),
                InputType.TYPE_CLASS_NUMBER);
        portField.setText("9100");
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        portLp.topMargin = UiHelper.dp(this, 10);
        box.addView(portField, portLp);

        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.add_ip_dialog_title))
                .setView(box)
                .setPositiveButton(getString(R.string.btn_add_detect), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String ip = ipField.getText().toString().trim();
                        final int port = parseInt(portField, 9100);
                        if (ip.isEmpty())
                            return;
                        showFeedback(getString(R.string.fb_connecting, ip));
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                final PrinterStore.PrinterEntry saved = LanDiscovery
                                        .addAndVerifyByIp(SettingsActivity.this, ip, port);
                                final QlNet.PortHealth fPh = QlNet.checkPorts(ip, port, 900);
                                if (saved != null)
                                    selectedPrinterId = saved.id;
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!UiHelper.isActivityAlive(SettingsActivity.this))
                                            return;
                                        lastLiveTelemetry = null;
                                        lastPortHealth = fPh;
                                        refreshAllUi();
                                        showFeedback(saved != null && saved.online
                                                ? getString(R.string.fb_added_media, ip,
                                                        saved.effectiveMediaSummary(SettingsActivity.this))
                                                : getString(R.string.fb_saved_ip, ip));
                                    }
                                });
                            }
                        }).start();
                    }
                })
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show();
    }

    private void showConfigurePrinterDialog(final PrinterStore.PrinterEntry entry) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiHelper.dp(this, 18);
        box.setPadding(p, p, p, 0);

        TextView nickLbl = UiHelper.bodyText(this, getString(R.string.lbl_nickname), true);
        nickLbl.setPadding(0, 0, 0, UiHelper.dp(this, 4));
        box.addView(nickLbl);
        final EditText nickEdit = UiHelper.styledInput(this, "", InputType.TYPE_CLASS_TEXT);
        nickEdit.setText(entry.nickname != null ? entry.nickname : "");
        box.addView(nickEdit);

        int modelIdx = 0;
        for (int i = 0; i < BrotherRaster.MODELS.length; i++) {
            if (BrotherRaster.MODELS[i].equals(entry.model)) {
                modelIdx = i;
                break;
            }
        }
        final Spinner modelSpin = UiHelper.addLabeledSpinner(this, box,
                getString(R.string.lbl_printer_model), BrotherRaster.MODELS, modelIdx);

        final boolean[] twoColorVal = { entry.twoColorRoll };
        final LinearLayout twoColorRow = UiHelper.switchRow(this, getString(R.string.sw_twocolor), null,
                entry.twoColorRoll, new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        twoColorVal[0] = checked;
                    }
                });
        twoColorRow.setVisibility(BrotherRaster.supportsTwoColor(entry.model)
                ? View.VISIBLE : View.GONE);
        box.addView(twoColorRow);

        modelSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                String selModel = (String) modelSpin.getSelectedItem();
                twoColorRow.setVisibility(BrotherRaster.supportsTwoColor(selModel)
                        ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        final boolean[] autoDetectVal = { entry.autoDetect };
        final LinearLayout manualBox = new LinearLayout(this);
        manualBox.setOrientation(LinearLayout.VERTICAL);
        manualBox.setVisibility(entry.autoDetect ? View.GONE : View.VISIBLE);

        box.addView(UiHelper.switchRow(this, getString(R.string.sw_autodetect), null,
                entry.autoDetect, new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        autoDetectVal[0] = checked;
                        manualBox.setVisibility(checked ? View.GONE : View.VISIBLE);
                    }
                }));

        final Spinner mediaSpin = UiHelper.addLabeledSpinner(this, manualBox,
                getString(R.string.lbl_manual_media_type),
                getResources().getStringArray(R.array.manual_media_types),
                "diecut".equals(entry.mediaType) ? 1 : 0);

        boolean imp = UiHelper.isImperial(this);
        String[] rollLabels = new String[ROLL_WIDTHS.length];
        int rollIdx = 0;
        for (int i = 0; i < ROLL_WIDTHS.length; i++) {
            rollLabels[i] = BrotherRaster.formatMeasure(ROLL_WIDTHS[i], imp, true);
            if (ROLL_WIDTHS[i] == entry.rollMm) rollIdx = i;
        }
        final Spinner rollSpin = UiHelper.addLabeledSpinner(this, manualBox,
                getString(R.string.lbl_manual_roll_width), rollLabels, rollIdx);

        String[] dcIds = new String[BrotherRaster.DIE_CUTS.length];
        int dcSel = 0;
        for (int i = 0; i < dcIds.length; i++) {
            int[] dims = BrotherRaster.dieCutDimsMm(BrotherRaster.DIE_CUTS[i]);
            dcIds[i] = BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true);
            if (BrotherRaster.DIE_CUTS[i].id.equals(entry.diecutId))
                dcSel = i;
        }
        final Spinner dcSpin = UiHelper.addLabeledSpinner(this, manualBox,
                getString(R.string.lbl_manual_diecut), dcIds, dcSel);

        box.addView(manualBox);
        sv.addView(box);

        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.configure_title, entry.ip))
                .setView(sv)
                .setPositiveButton(getString(R.string.btn_save), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        entry.nickname = nickEdit.getText().toString().trim();
                        entry.model = (String) modelSpin.getSelectedItem();
                        entry.twoColorRoll = BrotherRaster.supportsTwoColor(entry.model)
                                && twoColorVal[0];
                        entry.autoDetect = autoDetectVal[0];
                        entry.mediaType = mediaSpin.getSelectedItemPosition() == 1 ? "diecut" : "roll";
                        entry.rollMm = ROLL_WIDTHS[rollSpin.getSelectedItemPosition()];
                        entry.diecutId = BrotherRaster.DIE_CUTS[dcSpin.getSelectedItemPosition()].id;
                        PrinterStore.upsert(SettingsActivity.this, entry);
                        refreshAllUi();
                    }
                })
                .setNeutralButton(getString(R.string.btn_set_default), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        PrinterStore.setDefaultPrinterId(SettingsActivity.this, entry.id);
                        selectedPrinterId = entry.id;
                        refreshAllUi();
                    }
                })
                .setNegativeButton(getString(R.string.btn_remove), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        PrinterStore.remove(SettingsActivity.this, entry.id);
                        if (entry.id.equals(selectedPrinterId))
                            selectedPrinterId = null;
                        refreshAllUi();
                    }
                })
                .show();
    }

    private void openWebUi() {
        PrinterStore.PrinterEntry cur = activePrinter();
        if (cur == null)
            return;
        String url = cur.effectiveWebUrl();
        if (url.isEmpty())
            return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.fb_browser_error, e.getMessage()),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void openAndroidPrintSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_PRINT_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.fb_settings_error, e.getMessage()),
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Interactive, live-refreshing Setup & Permissions Checklist dialog covering:
     *   1. Android Print Service
     *   2. Display Over Other Apps (with pure-Canvas annotated mini-screen visual guide
     *      for Android 13+ "Restricted setting" unlock + overlay toggle)
     *   3. Preview Notifications fallback
     */
    private void showPermissionsDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiHelper.dp(this, 16);
        root.setPadding(pad, UiHelper.dp(this, 10), pad, UiHelper.dp(this, 6));

        final TextView summaryPill = UiHelper.pill(this, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sumLp.bottomMargin = UiHelper.dp(this, 10);
        root.addView(summaryPill, sumLp);

        // ---- 1. Android Print Service ----
        LinearLayout p1 = UiHelper.subPanel(this);
        TextView t1 = UiHelper.bodyText(this, getString(R.string.perm_print_title), false);
        t1.setTypeface(null, Typeface.BOLD);
        final TextView pill1 = UiHelper.pill(this, "", R.drawable.bg_pill_warn, R.color.status_warn_fg);
        p1.addView(UiHelper.headerWithAction(this, t1, pill1));
        TextView d1 = UiHelper.bodyText(this, getString(R.string.perm_print_desc), true);
        d1.setTextSize(12);
        d1.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 8));
        p1.addView(d1);
        final TextView btn1 = UiHelper.chipButton(this, getString(R.string.btn_open_print_settings),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAndroidPrintSettings();
                    }
                });
        p1.addView(btn1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(p1);

        // ---- 2. Display Over Other Apps (+ Visual Mini-Screen Walkthrough) ----
        LinearLayout p2 = UiHelper.subPanel(this);
        TextView t2 = UiHelper.bodyText(this, getString(R.string.perm_overlay_title), false);
        t2.setTypeface(null, Typeface.BOLD);
        final TextView pill2 = UiHelper.pill(this, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        p2.addView(UiHelper.headerWithAction(this, t2, pill2));
        TextView d2 = UiHelper.bodyText(this, getString(R.string.perm_overlay_desc), true);
        d2.setTextSize(12);
        d2.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 8));
        p2.addView(d2);

        final PermissionGuideView guideView = new PermissionGuideView(this);
        LinearLayout.LayoutParams gvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gvLp.bottomMargin = UiHelper.dp(this, 8);
        p2.addView(guideView, gvLp);

        final TextView restrictedTip = UiHelper.bodyText(this, getString(R.string.perm_restricted_tip), true);
        restrictedTip.setTextSize(11.5f);
        restrictedTip.setPadding(0, 0, 0, UiHelper.dp(this, 8));
        p2.addView(restrictedTip);

        final TextView btnAppInfo = UiHelper.chipButton(this, getString(R.string.btn_perm_step1_appinfo),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        UiHelper.openAppInfoSettings(SettingsActivity.this);
                    }
                });
        LinearLayout.LayoutParams s1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        s1Lp.bottomMargin = UiHelper.dp(this, 6);
        p2.addView(btnAppInfo, s1Lp);

        final TextView btnOverlay = UiHelper.primaryButton(this, getString(R.string.btn_perm_step2_overlay),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        UiHelper.openOverlayPermissionSettings(SettingsActivity.this);
                    }
                });
        p2.addView(btnOverlay, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(p2);

        // ---- 3. Preview Notifications ----
        LinearLayout p3 = UiHelper.subPanel(this);
        TextView t3 = UiHelper.bodyText(this, getString(R.string.perm_notif_title), false);
        t3.setTypeface(null, Typeface.BOLD);
        final TextView pill3 = UiHelper.pill(this, "", R.drawable.bg_pill_info, R.color.status_info_fg);
        p3.addView(UiHelper.headerWithAction(this, t3, pill3));
        TextView d3 = UiHelper.bodyText(this, getString(R.string.perm_notif_desc), true);
        d3.setTextSize(12);
        d3.setPadding(0, UiHelper.dp(this, 4), 0, UiHelper.dp(this, 8));
        p3.addView(d3);
        final TextView btn3 = UiHelper.chipButton(this, getString(R.string.btn_perm_allow_notif),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        UiHelper.openPreviewPermissionSetup(SettingsActivity.this);
                    }
                });
        p3.addView(btn3, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(p3);

        sv.addView(root);

        final Runnable refreshDialog = new Runnable() {
            @Override
            public void run() {
                boolean svcOk = isServiceEnabled();
                boolean ovlOk = QlPrintService.canOverlayPopup(SettingsActivity.this);
                boolean ntfOk = QlPrintService.canPostNotifications(SettingsActivity.this);
                int count = (svcOk ? 1 : 0) + (ovlOk ? 1 : 0) + (ntfOk ? 1 : 0);

                summaryPill.setText(getString(R.string.perm_summary_fmt, count, 3));
                summaryPill.setBackgroundResource(count == 3 ? R.drawable.bg_pill_ok : R.drawable.bg_pill_info);
                summaryPill.setTextColor(UiHelper.color(SettingsActivity.this,
                        count == 3 ? R.color.status_ok_fg : R.color.status_info_fg));

                applyPermPill(pill1, svcOk, true);
                applyPermPill(pill2, ovlOk, false);
                applyPermPill(pill3, ntfOk, false);

                boolean showRestricted = Build.VERSION.SDK_INT >= 33 && !ovlOk;
                guideView.setState(showRestricted, ovlOk);
                restrictedTip.setVisibility(showRestricted ? View.VISIBLE : View.GONE);
                btnAppInfo.setVisibility(showRestricted ? View.VISIBLE : View.GONE);
                btnOverlay.setText(getString(showRestricted
                        ? R.string.btn_perm_step2_overlay : R.string.btn_perm_open_overlay));
            }
        };
        refreshDialog.run();
        activePermDialogRefresh = refreshDialog;

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.perm_dialog_title))
                .setView(sv)
                .setPositiveButton(getString(R.string.btn_done), null)
                .create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (activePermDialogRefresh == refreshDialog) {
                    activePermDialogRefresh = null;
                }
            }
        });
        dlg.show();
    }

    private void applyPermPill(TextView pill, boolean granted, boolean required) {
        if (granted) {
            pill.setText("\u2714 " + getString(R.string.perm_pill_ok));
            pill.setBackgroundResource(R.drawable.bg_pill_ok);
            pill.setTextColor(UiHelper.color(this, R.color.status_ok_fg));
        } else if (required) {
            pill.setText(getString(R.string.perm_pill_req));
            pill.setBackgroundResource(R.drawable.bg_pill_warn);
            pill.setTextColor(UiHelper.color(this, R.color.status_warn_fg));
        } else {
            pill.setText(getString(R.string.perm_pill_opt));
            pill.setBackgroundResource(R.drawable.bg_pill_info);
            pill.setTextColor(UiHelper.color(this, R.color.status_info_fg));
        }
    }

    private void reprintLastJob() {
        final byte[] stream = PrinterStore.loadLastJobStream(this);
        if (stream == null) {
            Toast.makeText(this, getString(R.string.reprint_no_cache), Toast.LENGTH_SHORT).show();
            refreshStatusCard();
            return;
        }
        String lastPid = PrinterStore.getLastJobPrinterId(this);
        PrinterStore.PrinterEntry target = PrinterStore.getById(this, lastPid);
        if (target == null)
            target = activePrinter();
        if (target == null) {
            Toast.makeText(this, getString(R.string.reprint_no_printer), Toast.LENGTH_SHORT).show();
            return;
        }
        final PrinterStore.PrinterEntry initial = target;
        stReprintBtn.setEnabled(false);
        stReprintBtn.setText(getString(R.string.btn_reprinting));
        if (stStatePill != null) {
            UiHelper.applyStatusPill(this, stStatePill,
                    BrotherRaster.issueForCode(BrotherRaster.ISSUE_PRINTING), null);
        }
        showFeedback(getString(R.string.reprint_sending, initial.displayTitle()));
        new Thread(new Runnable() {
            @Override
            public void run() {
                PrinterStore.PrinterEntry cur = initial;
                String errText = null;
                try {
                    LanDiscovery.PreflightResult pf = LanDiscovery.preflightAndHeal(
                            SettingsActivity.this, cur, PrinterStore.readNetTimeoutMs(prefs));
                    if (pf.entry != null) cur = pf.entry;
                    if (pf.media != null) {
                        if (pf.media.error != null) {
                            throw new Exception(UiHelper.localizeError(SettingsActivity.this, pf.media.error, false));
                        }
                        if (pf.media.mediaType == 0x00) {
                            throw new Exception(getString(R.string.err_no_media));
                        }
                    }
                    String err = QlNet.send(cur.ip, cur.port, stream);
                    if (err != null) errText = UiHelper.localizeError(SettingsActivity.this, err, false);
                } catch (Exception e) {
                    errText = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }
                final String fErr = errText;
                final String targetName = cur.displayTitle();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SettingsActivity.this)) return;
                        stReprintBtn.setEnabled(true);
                        stReprintBtn.setText(getString(R.string.btn_reprint_last));
                        if (fErr == null) {
                            String okMsg = getString(R.string.reprint_ok, targetName);
                            showFeedback(okMsg);
                            Toast.makeText(SettingsActivity.this, okMsg, Toast.LENGTH_SHORT).show();
                            schedulePostPrintRefresh();
                        } else {
                            String failMsg = getString(R.string.reprint_failed, fErr);
                            showFeedback(failMsg);
                            Toast.makeText(SettingsActivity.this, failMsg, Toast.LENGTH_LONG).show();
                            refreshAllUi();
                        }
                    }
                });
            }
        }).start();
    }

    private void testPrintActive() {
        final PrinterStore.PrinterEntry cur = activePrinter();
        if (cur == null) {
            Toast.makeText(this, getString(R.string.fb_add_printer_first), Toast.LENGTH_LONG).show();
            return;
        }
        showFeedback(getString(R.string.fb_sending_test, cur.displayTitle()));
        if (stStatePill != null) {
            UiHelper.applyStatusPill(this, stStatePill,
                    BrotherRaster.issueForCode(BrotherRaster.ISSUE_PRINTING), null);
        }
        final int thrPct = PrinterStore.readThresholdPct(prefs);
        final int cutMode = QlPrintService.readDefaultCutMode(prefs);
        final boolean hq = prefs.getBoolean("hq", true);

        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    PrinterStore.PrinterEntry target = cur;
                    String activeModel = target.model;
                    boolean dcMode = target.effectiveIsDieCut();
                    int rollMm = target.effectiveRollMm();
                    BrotherRaster.DieCutSpec spec = BrotherRaster.lookupDieCut(target.effectiveDieCutId());

                    if (target.autoDetect) {
                        LanDiscovery.PreflightResult pf = LanDiscovery.preflightAndHeal(
                                SettingsActivity.this, target, PrinterStore.readNetTimeoutMs(prefs));
                        if (pf.entry != null) target = pf.entry;
                        BrotherRaster.DetectedMedia det = pf.media;
                        if (det != null) {
                            if (det.error != null) {
                                throw new Exception(UiHelper.localizeError(SettingsActivity.this, det.error, false));
                            }
                            if (det.mediaType == 0x00) {
                                throw new Exception(getString(R.string.err_no_media));
                            }
                            if (det.model != null)
                                activeModel = det.model;
                            if (det.isUsable()) {
                                dcMode = det.dieCut;
                                if (dcMode)
                                    spec = det.dieCutSpec;
                                else
                                    rollMm = det.rollMm;
                            } else {
                                throw new Exception(det.describe());
                            }
                        }
                    }

                    BrotherRaster.TargetGeometry geom =
                            BrotherRaster.resolveGeometry(activeModel, dcMode, spec, rollMm);
                    int rows = dcMode ? geom.fixedRows : (int) Math.round(60 / 25.4 * 300);
                    int areaW = geom.printablePx;
                    int areaLeft = geom.devicePx - geom.rightMargin - areaW;

                    Bitmap bmp = Bitmap.createBitmap(geom.devicePx, rows, Bitmap.Config.ARGB_8888);
                    bmp.eraseColor(Color.WHITE);
                    Canvas c = new Canvas(bmp);
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setColor(Color.BLACK);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(4);
                    c.drawRect(areaLeft + 10, 10, areaLeft + areaW - 11, rows - 11, p);
                    p.setStyle(Paint.Style.FILL);
                    p.setTextSize(Math.min(64, rows / 4f));
                    p.setTextAlign(Paint.Align.CENTER);
                    c.drawText("QL-Printer Test OK", areaLeft + areaW / 2f, rows / 2f - 20, p);
                    p.setTextSize(Math.min(40, rows / 6f));
                    c.drawText(activeModel + " / " + (dcMode ? spec.id + " mm" : rollMm + " mm roll"),
                            areaLeft + areaW / 2f, rows / 2f + 56, p);

                    byte[] raster = Rasterizer.pack(bmp, Rasterizer.thresholdPercentToByte(thrPct), false);
                    bmp.recycle();
                    byte[] stream = dcMode
                            ? BrotherRaster.encodeDieCut(Collections.singletonList(raster),
                                    new int[] { rows }, activeModel, spec, cutMode, hq)
                            : BrotherRaster.encode(Collections.singletonList(raster),
                                    new int[] { rows }, activeModel, rollMm, cutMode, hq, Rasterizer.MAX_ROWS);
                    String err = QlNet.send(target.ip, target.port, stream);
                    boolean imp = UiHelper.isImperial(SettingsActivity.this);
                    String mediaStr;
                    if (dcMode) {
                        int[] dims = BrotherRaster.dieCutDimsMm(spec);
                        mediaStr = BrotherRaster.formatAreaMeasure(dims[0], dims[1], imp, true);
                    } else {
                        mediaStr = getString(R.string.media_roll_fmt,
                                BrotherRaster.formatMeasure(rollMm, imp, true));
                    }
                    msg = err != null ? UiHelper.localizeError(SettingsActivity.this, err, false)
                            : getString(R.string.fb_test_sent, activeModel, mediaStr);
                } catch (Exception e) {
                    msg = getString(R.string.fb_test_failed, e.getMessage());
                }
                final String fMsg = msg;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(SettingsActivity.this))
                            return;
                        showFeedback(fMsg);
                        refreshAllUi();
                        schedulePostPrintRefresh();
                    }
                });
            }
        }).start();
    }

    private void runSelfTest() {
        StringBuilder sb = new StringBuilder();
        PrinterStore.PrinterEntry cur = activePrinter();
        int roll = cur != null ? cur.effectiveRollMm() : 62;
        try {
            List<PrintAttributes.MediaSize> sizes = QlPrintService.buildMediaSizes(
                    roll, false, UiHelper.isImperial(this));
            sb.append(getString(R.string.selftest_sizes_ok, sizes.size(),
                    sizes.get(0).getId(), sizes.get(sizes.size() - 1).getId())).append("\n");
        } catch (Throwable t) {
            sb.append("\u2716 ").append(t).append("\n");
        }
        sb.append(getString(isServiceEnabled()
                ? R.string.service_enabled_full : R.string.service_disabled_full)).append("\n");
        sb.append(getString(R.string.selftest_saved_printers, PrinterStore.loadAll(this).size())).append("\n");
        diagLogOut.setText(sb.toString());
        refreshActivePrinterLive(true);
    }

    private void schedulePostPrintRefresh() {
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (UiHelper.isActivityAlive(SettingsActivity.this)) {
                    refreshActivePrinterLive(false);
                }
            }
        };
        pollHandler.postDelayed(r, 1200L);
        pollHandler.postDelayed(r, 3600L);
    }

    private void showFeedback(String msg) {
        stActionFeedback.setText(msg);
        stActionFeedback.setVisibility(msg == null || msg.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private Switch findSwitch(ViewGroup vg) {
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child instanceof Switch) return (Switch) child;
        }
        return null;
    }

    private void syncAdvancedFields() {
        suppressAdvWatchers = true;
        try {
            if (advDarkVal != null) advDarkVal.setText(PrinterStore.readThresholdPct(prefs) + "%");
            if (advGammaVal != null) {
                advGammaVal.setText(String.format(Locale.US, "%.2f", PrinterStore.readPhotoGammaX100(prefs) / 100.0));
            }
            if (advSharpVal != null) advSharpVal.setText(PrinterStore.readPhotoSharpenPct(prefs) + "%");
            if (autoContrastSw != null) autoContrastSw.setChecked(PrinterStore.readPhotoAutoContrast(prefs));
            if (advCropVal != null) advCropVal.setText(PrinterStore.readCropMarginMm(prefs) + " mm");
            if (advPollVal != null) advPollVal.setText(PrinterStore.readPollIntervalSec(prefs) + " s");
            if (maxLenEdit != null) maxLenEdit.setText(String.valueOf(PrinterStore.readMaxLenMm(prefs)));
            if (allowLongSw != null) allowLongSw.setChecked(prefs.getBoolean("allow_long", false));
            if (netTimeoutEdit != null) netTimeoutEdit.setText(String.valueOf(PrinterStore.readNetTimeoutMs(prefs)));
        } finally {
            suppressAdvWatchers = false;
        }
    }

    private int parseInt(EditText e, int fallback) {
        try {
            return Integer.parseInt(e.getText().toString().trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
