package com.ariana.launcher.net;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.AsyncTask;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

public class AgentNetworkClient {

    private static final String TAG = "AgentNetClient";
    private static final String PREFS_NAME = "ariana_agent_prefs";
    private static final String PREF_ENDPOINT = "agent_endpoint";
    private static final String PREF_SESSION_ID = "session_id";
    private static final String PREF_API_KEY = "api_key";

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int MAX_RETRIES = 3;
    private static final long INITIAL_BACKOFF_MS = 1000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private String mDeviceId;
    private SSLContext mSslContext;

    public AgentNetworkClient(Context context) {
        mContext = context.getApplicationContext();
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        mDeviceId = Settings.Secure.getString(mContext.getContentResolver(),
                Settings.Secure.ANDROID_ID);
        if (mDeviceId == null || mDeviceId.isEmpty()) {
            mDeviceId = "unknown_device";
        }
        initSsl();
    }

    private void initSsl() {
        try {
            mSslContext = SSLContext.getInstance("TLSv1.2");
            mSslContext.init(null, null, null);
        } catch (Exception e) {
            Log.e(TAG, "Failed to init TLS 1.2 context", e);
        }
    }

    // --- Public data types ---

    public static class ToolCall {
        public final String tool;
        public final JSONObject params;

        public ToolCall(String tool, JSONObject params) {
            this.tool = tool;
            this.params = params;
        }
    }

    public static class AgentResponse {
        public final String sessionId;
        public final String responseText;
        public final List<ToolCall> toolCalls;
        public final boolean requiresConfirmation;
        public final String riskLevel;
        public final String error;

        private AgentResponse(String sessionId, String responseText,
                              List<ToolCall> toolCalls, boolean requiresConfirmation,
                              String riskLevel, String error) {
            this.sessionId = sessionId;
            this.responseText = responseText;
            this.toolCalls = toolCalls;
            this.requiresConfirmation = requiresConfirmation;
            this.riskLevel = riskLevel;
            this.error = error;
        }

        public boolean isError() {
            return error != null;
        }

        static AgentResponse fromJson(JSONObject json) throws JSONException {
            String sessionId = json.optString("session_id", "");
            String text = json.optString("response_text", "");
            boolean confirm = json.optBoolean("requires_confirmation", false);
            String risk = json.optString("risk_level", "low");

            List<ToolCall> calls = new ArrayList<ToolCall>();
            JSONArray arr = json.optJSONArray("tool_calls");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject tc = arr.getJSONObject(i);
                    String tool = tc.getString("tool");
                    JSONObject params = tc.optJSONObject("params");
                    if (params == null) {
                        params = new JSONObject();
                    }
                    calls.add(new ToolCall(tool, params));
                }
            }

            return new AgentResponse(sessionId, text, calls, confirm, risk, null);
        }

        static AgentResponse error(String msg) {
            return new AgentResponse("", "", new ArrayList<ToolCall>(),
                    false, "none", msg);
        }
    }

    public interface AgentCallback {
        void onResponse(AgentResponse response);
    }

    // --- Endpoint config ---

    public String getEndpoint() {
        String prop = System.getProperty("ariana.agent.endpoint");
        if (prop != null && !prop.isEmpty()) {
            return prop;
        }
        return mPrefs.getString(PREF_ENDPOINT, "https://api.ariana.os/v1/agent");
    }

    public void setEndpoint(String endpoint) {
        mPrefs.edit().putString(PREF_ENDPOINT, endpoint).apply();
    }

    public String getSessionId() {
        String id = mPrefs.getString(PREF_SESSION_ID, null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            mPrefs.edit().putString(PREF_SESSION_ID, id).apply();
        }
        return id;
    }

    public void resetSession() {
        mPrefs.edit().remove(PREF_SESSION_ID).apply();
    }

    // --- Synchronous dispatch (call from background thread) ---

    public AgentResponse dispatchToAgent(String userInput, String screenContextJson)
            throws IOException, JSONException {
        JSONObject body = new JSONObject();
        body.put("user_input", userInput);

        if (screenContextJson != null && !screenContextJson.isEmpty()) {
            body.put("screen_context", new JSONObject(screenContextJson));
        } else {
            body.put("screen_context", new JSONObject());
        }

        body.put("device_id", mDeviceId);
        body.put("session_id", getSessionId());
        body.put("timestamp", System.currentTimeMillis());

        String responseBody = executePost(getEndpoint(), body.toString());
        JSONObject responseJson = new JSONObject(responseBody);

        String newSessionId = responseJson.optString("session_id", null);
        if (newSessionId != null && !newSessionId.isEmpty()) {
            mPrefs.edit().putString(PREF_SESSION_ID, newSessionId).apply();
        }

        return AgentResponse.fromJson(responseJson);
    }

    // --- Async dispatch ---

    public void dispatchToAgentAsync(final String userInput, final String screenContextJson,
                                     final AgentCallback callback) {
        new AsyncTask<Void, Void, AgentResponse>() {
            @Override
            protected AgentResponse doInBackground(Void... voids) {
                try {
                    return dispatchToAgent(userInput, screenContextJson);
                } catch (Exception e) {
                    Log.e(TAG, "Agent dispatch failed", e);
                    return AgentResponse.error(e.getMessage());
                }
            }

            @Override
            protected void onPostExecute(AgentResponse result) {
                if (callback != null) {
                    callback.onResponse(result);
                }
            }
        }.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    // --- HTTP layer ---

    private String executePost(String endpoint, String body) throws IOException {
        IOException lastError = null;
        long backoff = INITIAL_BACKOFF_MS;

        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(endpoint);
                conn = (HttpURLConnection) url.openConnection();

                if (conn instanceof HttpsURLConnection && mSslContext != null) {
                    ((HttpsURLConnection) conn).setSSLSocketFactory(
                            mSslContext.getSocketFactory());
                }

                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "ArianaOS/1.0");

                String signature = computeSignature(body);
                if (signature != null) {
                    conn.setRequestProperty("X-Ariana-Signature", signature);
                }

                String apiKey = mPrefs.getString(PREF_API_KEY, null);
                if (apiKey != null && !apiKey.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                }

                byte[] data = body.getBytes(UTF8);
                conn.setFixedLengthStreamingMode(data.length);

                OutputStream out = conn.getOutputStream();
                out.write(data);
                out.flush();
                out.close();

                int code = conn.getResponseCode();

                if (code >= 200 && code < 300) {
                    return readStream(conn);
                }

                if (code >= 500 && attempt < MAX_RETRIES - 1) {
                    lastError = new IOException("Server error: " + code);
                    Log.w(TAG, "Attempt " + (attempt + 1) + " got " + code + ", retrying");
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted during backoff");
                    }
                    backoff = Math.min(backoff * 2, 10000);
                    continue;
                }

                String errorBody = "";
                try {
                    errorBody = readErrorStream(conn);
                } catch (IOException ignored) {
                }
                throw new IOException("HTTP " + code + ": " + errorBody);

            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        throw lastError != null ? lastError : new IOException("Request failed after retries");
    }

    private String readStream(HttpURLConnection conn) throws IOException {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), UTF8));
            StringBuilder sb = new StringBuilder(4096);
            char[] buf = new char[2048];
            int read;
            while ((read = reader.read(buf)) != -1) {
                sb.append(buf, 0, read);
            }
            return sb.toString();
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private String readErrorStream(HttpURLConnection conn) throws IOException {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(
                    new InputStreamReader(conn.getErrorStream(), UTF8));
            StringBuilder sb = new StringBuilder(2048);
            char[] buf = new char[1024];
            int read;
            while ((read = reader.read(buf)) != -1) {
                sb.append(buf, 0, read);
            }
            return sb.toString();
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private String computeSignature(String body) {
        try {
            String key = mDeviceId + ":" + getSessionId();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(UTF8), "HmacSHA256"));
            byte[] hash = mac.doFinal(body.getBytes(UTF8));
            return bytesToHex(hash);
        } catch (NoSuchAlgorithmException e) {
            Log.e(TAG, "HMAC-SHA256 not available", e);
            return null;
        } catch (InvalidKeyException e) {
            Log.e(TAG, "Invalid key for HMAC", e);
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }
}
