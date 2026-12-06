package org.qlprint;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Native Android Print Sheet "Add printer" activity (declared via android:addPrintersActivity).
 * Discovers Brother QL printers via mDNS and also allows adding a printer manually by IP.
 */
public class AddPrinterActivity extends Activity {

    private LinearLayout discoveredBox;
    private TextView statusText;
    private EditText ipEdit;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        setContentView(buildUi());
        runMdnsScan();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiHelper.dp(this, 16);
        root.setPadding(pad, pad, pad, pad);

        root.addView(UiHelper.headerBar(this, getString(R.string.add_printer_title),
                getString(R.string.add_printer_subtitle)));

        // Card 1: Wi-Fi Auto-Discovery
        LinearLayout discCard = UiHelper.card(this);
        discCard.addView(UiHelper.sectionTitle(this, getString(R.string.discovered_wifi_section)));
        statusText = UiHelper.bodyText(this, getString(R.string.searching_printers), true);
        discCard.addView(statusText);

        discoveredBox = new LinearLayout(this);
        discoveredBox.setOrientation(LinearLayout.VERTICAL);
        discoveredBox.setPadding(0, UiHelper.dp(this, 8), 0, UiHelper.dp(this, 8));
        discCard.addView(discoveredBox);

        discCard.addView(UiHelper.chipButton(this, getString(R.string.btn_scan_again), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runMdnsScan();
            }
        }));
        root.addView(discCard);

        // Card 2: Manual IP Entry
        LinearLayout manCard = UiHelper.card(this);
        manCard.addView(UiHelper.sectionTitle(this, getString(R.string.add_manual_section)));
        manCard.addView(UiHelper.bodyText(this,
                getString(R.string.add_manual_hint), true));

        ipEdit = new EditText(this);
        ipEdit.setHint(getString(R.string.hint_printer_ip));
        ipEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        ipEdit.setTextColor(UiHelper.color(this, R.color.text_primary));
        manCard.addView(ipEdit);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = UiHelper.dp(this, 10);
        TextView addBtn = UiHelper.primaryButton(this, getString(R.string.btn_add_printer), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addManualIp();
            }
        });
        manCard.addView(addBtn, blp);
        root.addView(manCard);

        scroll.addView(root);
        return scroll;
    }

    private void runMdnsScan() {
        statusText.setText(getString(R.string.fb_scanning_wifi));
        discoveredBox.removeAllViews();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<PrinterStore.PrinterEntry> found =
                        LanDiscovery.discoverAndSync(AddPrinterActivity.this, true);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(AddPrinterActivity.this)) return;
                        discoveredBox.removeAllViews();
                        if (found.isEmpty()) {
                            statusText.setText(getString(R.string.no_printers_try_ip));
                            return;
                        }
                        statusText.setText(getString(R.string.tap_printer_select));
                        for (final PrinterStore.PrinterEntry e : found) {
                            LinearLayout item = UiHelper.subPanel(AddPrinterActivity.this);
                            item.setClickable(true);
                            item.addView(UiHelper.bodyText(AddPrinterActivity.this,
                                    e.displayTitle() + " \u2022 " + e.effectiveMediaSummary(AddPrinterActivity.this), false));
                            item.addView(UiHelper.bodyText(AddPrinterActivity.this,
                                    e.ip + (e.hostname != null && !e.hostname.isEmpty()
                                            ? " (" + e.hostname + ")" : ""), true));
                            item.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    PrinterStore.setDefaultPrinterId(AddPrinterActivity.this, e.id);
                                    Toast.makeText(AddPrinterActivity.this,
                                            getString(R.string.selected_printer_toast, e.displayTitle()),
                                            Toast.LENGTH_SHORT).show();
                                    setResult(RESULT_OK, new Intent());
                                    finish();
                                }
                            });
                            discoveredBox.addView(item);
                        }
                    }
                });
            }
        }).start();
    }

    private void addManualIp() {
        final String ip = ipEdit.getText().toString().trim();
        if (ip.isEmpty()) {
            Toast.makeText(this, getString(R.string.enter_ip_toast), Toast.LENGTH_SHORT).show();
            return;
        }
        statusText.setText(getString(R.string.checking_ip, ip));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final PrinterStore.PrinterEntry saved =
                        LanDiscovery.addAndVerifyByIp(AddPrinterActivity.this, ip, 9100);
                final boolean ok = saved != null && saved.online;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!UiHelper.isActivityAlive(AddPrinterActivity.this)) return;
                        Toast.makeText(AddPrinterActivity.this,
                                ok ? getString(R.string.printer_saved_ok, ip)
                                        : getString(R.string.printer_saved_offline, ip),
                                Toast.LENGTH_SHORT).show();
                        setResult(RESULT_OK, new Intent());
                        finish();
                    }
                });
            }
        }).start();
    }
}
