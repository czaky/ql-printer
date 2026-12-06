package org.qlprint;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Private non-exported receiver handling Heads-Up Preview Notification actions
 * (1-tap "Print" or swipe-dismiss to cancel the pending Android PrintJob).
 */
public class PrintActionReceiver extends BroadcastReceiver {

    static final String ACTION_PRINT_NOW = "org.qlprint.ACTION_PRINT_NOW";
    static final String ACTION_DISMISS_PREVIEW = "org.qlprint.ACTION_DISMISS_PREVIEW";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        String token = intent.getStringExtra("ps_job_token");
        if (token == null) return;
        if (ACTION_PRINT_NOW.equals(action)) {
            QlPrintService.executePendingJobInBackground(context, token);
        } else if (ACTION_DISMISS_PREVIEW.equals(action)) {
            QlPrintService.cancelPendingJob(token);
        }
    }
}
