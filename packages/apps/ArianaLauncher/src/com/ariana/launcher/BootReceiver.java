/*
 * BootReceiver.java - Ariana OS boot completion handler
 * Target: Android 6.0 Marshmallow (API 23)
 *
 * Verifies arianad socket availability on boot and notifies the user
 * that the Ariana AI agent layer is operational.
 */
package com.ariana.launcher;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;

public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "ArianaBootReceiver";
    private static final String SOCKET_NAME = "arianad";
    private static final int NOTIFICATION_ID = 0xA01;
    private static final int MAX_RETRIES = 5;
    private static final long RETRY_DELAY_MS = 2000;

    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }

        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }

        Log.i(TAG, "Boot completed signal received, verifying arianad...");

        final PendingResult pendingResult = goAsync();

        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean daemonReady = verifyDaemonWithRetry();
                if (daemonReady) {
                    Log.i(TAG, "arianad daemon verified and responding");
                    showReadyNotification(context);
                } else {
                    Log.e(TAG, "arianad daemon not responding after retries");
                    showErrorNotification(context);
                }
                pendingResult.finish();
            }
        }, "ariana-boot-verify").start();
    }

    private boolean verifyDaemonWithRetry() {
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            Log.d(TAG, "Daemon connectivity check attempt " + attempt + "/" + MAX_RETRIES);
            if (pingDaemon()) {
                return true;
            }
            if (attempt < MAX_RETRIES) {
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    private boolean pingDaemon() {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(SOCKET_NAME,
                    LocalSocketAddress.Namespace.RESERVED));

            OutputStream out = socket.getOutputStream();
            String pingCmd = "{\"cmd\":\"ping\"}\n";
            out.write(pingCmd.getBytes("UTF-8"));
            out.flush();

            byte[] buf = new byte[256];
            socket.setSoTimeout(3000);
            int bytesRead = socket.getInputStream().read(buf);
            if (bytesRead > 0) {
                String response = new String(buf, 0, bytesRead, "UTF-8");
                Log.d(TAG, "Daemon ping response: " + response);
                return response.contains("\"status\":\"ok\"");
            }
        } catch (IOException e) {
            Log.w(TAG, "Daemon ping failed: " + e.getMessage());
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    private void showReadyNotification(Context context) {
        NotificationManager nm = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        Intent launchIntent = new Intent(context, MainActivity.class);
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(context, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notification = new Notification.Builder(context)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("Ariana OS")
                .setContentText("AI agent layer active and ready")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();

        nm.notify(NOTIFICATION_ID, notification);
    }

    private void showErrorNotification(Context context) {
        NotificationManager nm = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        Notification notification = new Notification.Builder(context)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Ariana OS")
                .setContentText("Agent daemon not responding - limited functionality")
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .build();

        nm.notify(NOTIFICATION_ID, notification);
    }
}
