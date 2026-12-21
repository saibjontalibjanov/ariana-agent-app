package com.ariana.launcher.ipc;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class DaemonClient {

    private static final String TAG = "DaemonClient";
    private static final String SOCKET_NAME = "arianad";
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int MAX_CONNECT_RETRIES = 5;
    private static final long INITIAL_BACKOFF_MS = 200;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public interface ResponseCallback {
        void onResponse(JSONObject response);
        void onError(String error);
    }

    public interface ConnectionListener {
        void onConnected();
        void onDisconnected();
    }

    private final HandlerThread mWorkerThread;
    private final Handler mWorkerHandler;
    private final Handler mMainHandler;
    private final AtomicBoolean mShutdown = new AtomicBoolean(false);
    private volatile ConnectionListener mConnectionListener;

    public DaemonClient() {
        mWorkerThread = new HandlerThread("DaemonClient-IO");
        mWorkerThread.start();
        mWorkerHandler = new Handler(mWorkerThread.getLooper());
        mMainHandler = new Handler(Looper.getMainLooper());
    }

    public void connect(final ConnectionListener listener) {
        mConnectionListener = listener;
        mShutdown.set(false);
        mWorkerHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject resp = sendCommand("ping", null);
                    if ("ok".equals(resp.optString("status"))) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (mConnectionListener != null) {
                                    mConnectionListener.onConnected();
                                }
                            }
                        });
                    } else {
                        notifyDisconnected();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Initial connect ping failed", e);
                    notifyDisconnected();
                }
            }
        });
    }

    public void disconnect() {
        mConnectionListener = null;
        shutdown();
    }

    private void notifyDisconnected() {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (mConnectionListener != null) {
                    mConnectionListener.onDisconnected();
                }
            }
        });
    }

    /**
     * Sends a command synchronously. Must NOT be called from the main thread.
     */
    public JSONObject sendCommand(String cmd, JSONObject params) throws IOException, JSONException {
        JSONObject request = new JSONObject();
        request.put("cmd", cmd);
        if (params != null) {
            request.put("params", params);
        }
        request.put("ts", System.currentTimeMillis());

        String payload = request.toString() + "\n";
        byte[] data = payload.getBytes(UTF8);

        IOException lastError = null;
        long backoff = INITIAL_BACKOFF_MS;

        for (int attempt = 0; attempt < MAX_CONNECT_RETRIES; attempt++) {
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(new LocalSocketAddress(SOCKET_NAME,
                        LocalSocketAddress.Namespace.RESERVED));
                socket.setSoTimeout(READ_TIMEOUT_MS);

                OutputStream out = socket.getOutputStream();
                out.write(data);
                out.flush();

                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), UTF8));
                String line = reader.readLine();

                if (line == null || line.isEmpty()) {
                    throw new IOException("Empty response from arianad");
                }

                return new JSONObject(line);
            } catch (IOException e) {
                lastError = e;
                Log.w(TAG, "Connect attempt " + (attempt + 1) + " failed: " + e.getMessage());
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during backoff", ie);
                }
                backoff = Math.min(backoff * 2, 5000);
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }

        throw new IOException("Failed to connect to arianad after " + MAX_CONNECT_RETRIES
                + " attempts", lastError);
    }

    /**
     * Sends a command asynchronously. Callback is delivered on the main thread.
     */
    public void sendCommandAsync(final String cmd, final JSONObject params,
                                 final ResponseCallback callback) {
        if (mShutdown.get()) {
            if (callback != null) {
                callback.onError("Client is shut down");
            }
            return;
        }

        mWorkerHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject response = sendCommand(cmd, params);
                    if (callback != null) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onResponse(response);
                            }
                        });
                    }
                } catch (final Exception e) {
                    Log.e(TAG, "Async command failed: " + cmd, e);
                    if (callback != null) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onError(e.getMessage());
                            }
                        });
                    }
                }
            }
        });
    }

    // --- Convenience methods ---

    public void injectTap(int x, int y, ResponseCallback callback) {
        try {
            JSONObject params = new JSONObject();
            params.put("x", x);
            params.put("y", y);
            sendCommandAsync("inject_tap", params, callback);
        } catch (JSONException e) {
            if (callback != null) {
                callback.onError("Failed to build params: " + e.getMessage());
            }
        }
    }

    public void injectSwipe(int x1, int y1, int x2, int y2, int durationMs,
                            ResponseCallback callback) {
        try {
            JSONObject params = new JSONObject();
            params.put("x1", x1);
            params.put("y1", y1);
            params.put("x2", x2);
            params.put("y2", y2);
            params.put("duration_ms", durationMs);
            sendCommandAsync("inject_swipe", params, callback);
        } catch (JSONException e) {
            if (callback != null) {
                callback.onError("Failed to build params: " + e.getMessage());
            }
        }
    }

    public void injectKey(int keyCode, ResponseCallback callback) {
        try {
            JSONObject params = new JSONObject();
            params.put("keycode", keyCode);
            sendCommandAsync("inject_key", params, callback);
        } catch (JSONException e) {
            if (callback != null) {
                callback.onError("Failed to build params: " + e.getMessage());
            }
        }
    }

    public void launchIntent(String packageName, String action, Bundle extras,
                             ResponseCallback callback) {
        try {
            JSONObject params = new JSONObject();
            params.put("package", packageName);
            if (action != null) {
                params.put("action", action);
            }
            if (extras != null) {
                JSONObject extrasJson = new JSONObject();
                for (String key : extras.keySet()) {
                    Object val = extras.get(key);
                    if (val != null) {
                        extrasJson.put(key, val.toString());
                    }
                }
                params.put("extras", extrasJson);
            }
            sendCommandAsync("launch_intent", params, callback);
        } catch (JSONException e) {
            if (callback != null) {
                callback.onError("Failed to build params: " + e.getMessage());
            }
        }
    }

    public void executeSetting(String namespace, String key, String value,
                               ResponseCallback callback) {
        try {
            JSONObject params = new JSONObject();
            params.put("namespace", namespace);
            params.put("key", key);
            params.put("value", value);
            sendCommandAsync("set_setting", params, callback);
        } catch (JSONException e) {
            if (callback != null) {
                callback.onError("Failed to build params: " + e.getMessage());
            }
        }
    }

    public void getScreenState(ResponseCallback callback) {
        sendCommandAsync("get_screen_state", null, callback);
    }

    public void ping(ResponseCallback callback) {
        sendCommandAsync("ping", null, callback);
    }

    /**
     * Synchronous ping. Returns true if daemon is responsive.
     */
    public boolean pingSync() {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean success = new AtomicBoolean(false);

        mWorkerHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject resp = sendCommand("ping", null);
                    success.set("pong".equals(resp.optString("status")));
                } catch (Exception e) {
                    Log.w(TAG, "Ping failed", e);
                }
                latch.countDown();
            }
        });

        try {
            latch.await(READ_TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return success.get();
    }

    /**
     * Dispatches a tool call received from the cloud agent.
     */
    public void dispatchToolCall(String tool, JSONObject params, ResponseCallback callback) {
        sendCommandAsync(tool, params, callback);
    }

    public void shutdown() {
        if (mShutdown.compareAndSet(false, true)) {
            mWorkerThread.quitSafely();
        }
    }
}
