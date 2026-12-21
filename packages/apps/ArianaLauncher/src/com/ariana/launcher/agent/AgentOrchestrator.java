package com.ariana.launcher.agent;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.ariana.launcher.ipc.DaemonClient;
import com.ariana.launcher.net.AgentNetworkClient;
import com.ariana.launcher.net.AgentNetworkClient.AgentResponse;
import com.ariana.launcher.net.AgentNetworkClient.ToolCall;
import com.ariana.launcher.service.ArianaAssistService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

public class AgentOrchestrator {

    private static final String TAG = "AgentOrch";
    private static final int MAX_CONVERSATION_HISTORY = 10;
    private static final int MAX_TASK_HISTORY = 50;

    public enum TaskStatus {
        PENDING,
        EXECUTING,
        AWAITING_CONFIRMATION,
        COMPLETED,
        FAILED
    }

    public static class PendingTask {
        public final String id;
        public final String description;
        public final long createdAt;
        public final List<ToolCall> toolCalls;
        public final String riskLevel;
        public volatile TaskStatus status;
        public volatile String errorMessage;

        PendingTask(String description, List<ToolCall> toolCalls, String riskLevel) {
            this.id = UUID.randomUUID().toString().substring(0, 8);
            this.description = description;
            this.createdAt = System.currentTimeMillis();
            this.toolCalls = toolCalls;
            this.riskLevel = riskLevel;
            this.status = TaskStatus.PENDING;
        }
    }

    public interface TaskStateListener {
        void onTaskAdded(PendingTask task);
        void onTaskStatusChanged(PendingTask task);
        void onAgentResponse(String responseText);
        void onConfirmationRequired(PendingTask task, ConfirmationCallback callback);
        void onError(String error);
    }

    public interface ConfirmationCallback {
        void onConfirmed();
        void onDenied();
    }

    private static class ConversationTurn {
        final String role;
        final String content;
        final long timestamp;

        ConversationTurn(String role, String content) {
            this.role = role;
            this.content = content;
            this.timestamp = System.currentTimeMillis();
        }
    }

    private final Context mContext;
    private final DaemonClient mDaemonClient;
    private final AgentNetworkClient mNetworkClient;
    private final Handler mMainHandler;

    private final LinkedList<PendingTask> mTaskQueue = new LinkedList<PendingTask>();
    private final LinkedList<ConversationTurn> mConversation = new LinkedList<ConversationTurn>();
    private volatile TaskStateListener mListener;

    public AgentOrchestrator(Context context, DaemonClient daemonClient,
                             AgentNetworkClient networkClient) {
        mContext = context.getApplicationContext();
        mDaemonClient = daemonClient;
        mNetworkClient = networkClient;
        mMainHandler = new Handler(Looper.getMainLooper());
    }

    public void setTaskStateListener(TaskStateListener listener) {
        mListener = listener;
    }

    /**
     * Main entry point. Accepts user text input or voice transcript,
     * captures screen context, dispatches to cloud agent, and processes
     * the resulting tool calls.
     */
    public void processUserInput(final String input) {
        if (input == null || input.trim().isEmpty()) {
            return;
        }

        addConversationTurn("user", input);

        String screenContext = "";
        ArianaAssistService assist = ArianaAssistService.getInstance();
        if (assist != null) {
            screenContext = assist.captureScreenContext();
        } else {
            Log.w(TAG, "AssistService not available; dispatching without screen context");
        }

        final String capturedContext = screenContext;

        mNetworkClient.dispatchToAgentAsync(input, capturedContext,
                new AgentNetworkClient.AgentCallback() {
                    @Override
                    public void onResponse(AgentResponse response) {
                        handleAgentResponse(response);
                    }
                });
    }

    private void handleAgentResponse(AgentResponse response) {
        if (response.isError()) {
            notifyError("Agent error: " + response.error);
            return;
        }

        if (response.responseText != null && !response.responseText.isEmpty()) {
            addConversationTurn("assistant", response.responseText);
            TaskStateListener l = mListener;
            if (l != null) {
                l.onAgentResponse(response.responseText);
            }
        }

        if (response.toolCalls.isEmpty()) {
            return;
        }

        final PendingTask task = new PendingTask(
                response.responseText,
                response.toolCalls,
                response.riskLevel
        );

        synchronized (mTaskQueue) {
            mTaskQueue.addLast(task);
            trimTaskHistory();
        }

        TaskStateListener l = mListener;
        if (l != null) {
            l.onTaskAdded(task);
        }

        if (response.requiresConfirmation || isHighRisk(response.riskLevel)) {
            task.status = TaskStatus.AWAITING_CONFIRMATION;
            notifyStatusChanged(task);

            if (l != null) {
                l.onConfirmationRequired(task, new ConfirmationCallback() {
                    @Override
                    public void onConfirmed() {
                        executeTask(task);
                    }

                    @Override
                    public void onDenied() {
                        task.status = TaskStatus.FAILED;
                        task.errorMessage = "User denied";
                        notifyStatusChanged(task);
                    }
                });
            }
        } else {
            executeTask(task);
        }
    }

    private void executeTask(final PendingTask task) {
        task.status = TaskStatus.EXECUTING;
        notifyStatusChanged(task);

        executeToolCallsSequentially(task, 0);
    }

    private void executeToolCallsSequentially(final PendingTask task, final int index) {
        if (index >= task.toolCalls.size()) {
            task.status = TaskStatus.COMPLETED;
            notifyStatusChanged(task);
            return;
        }

        ToolCall call = task.toolCalls.get(index);
        Log.i(TAG, "Executing tool: " + call.tool + " [" + (index + 1)
                + "/" + task.toolCalls.size() + "]");

        mDaemonClient.dispatchToolCall(call.tool, call.params,
                new DaemonClient.ResponseCallback() {
                    @Override
                    public void onResponse(JSONObject response) {
                        String status = response.optString("status", "");
                        if ("error".equals(status)) {
                            task.status = TaskStatus.FAILED;
                            task.errorMessage = response.optString("error",
                                    "Unknown daemon error");
                            notifyStatusChanged(task);
                            return;
                        }
                        executeToolCallsSequentially(task, index + 1);
                    }

                    @Override
                    public void onError(String error) {
                        task.status = TaskStatus.FAILED;
                        task.errorMessage = error;
                        notifyStatusChanged(task);
                    }
                });
    }

    private boolean isHighRisk(String riskLevel) {
        return "high".equals(riskLevel) || "critical".equals(riskLevel);
    }

    // --- Conversation history ---

    private void addConversationTurn(String role, String content) {
        synchronized (mConversation) {
            mConversation.addLast(new ConversationTurn(role, content));
            while (mConversation.size() > MAX_CONVERSATION_HISTORY) {
                mConversation.removeFirst();
            }
        }
    }

    public JSONArray getConversationHistory() {
        JSONArray arr = new JSONArray();
        synchronized (mConversation) {
            Iterator<ConversationTurn> it = mConversation.iterator();
            while (it.hasNext()) {
                ConversationTurn turn = it.next();
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("role", turn.role);
                    obj.put("content", turn.content);
                    obj.put("ts", turn.timestamp);
                    arr.put(obj);
                } catch (JSONException ignored) {
                }
            }
        }
        return arr;
    }

    // --- Task management ---

    public List<PendingTask> getActiveTasks() {
        List<PendingTask> active = new ArrayList<PendingTask>();
        synchronized (mTaskQueue) {
            Iterator<PendingTask> it = mTaskQueue.iterator();
            while (it.hasNext()) {
                PendingTask t = it.next();
                if (t.status == TaskStatus.PENDING
                        || t.status == TaskStatus.EXECUTING
                        || t.status == TaskStatus.AWAITING_CONFIRMATION) {
                    active.add(t);
                }
            }
        }
        return active;
    }

    public List<PendingTask> getAllTasks() {
        synchronized (mTaskQueue) {
            return new ArrayList<PendingTask>(mTaskQueue);
        }
    }

    public PendingTask getTaskById(String id) {
        synchronized (mTaskQueue) {
            Iterator<PendingTask> it = mTaskQueue.iterator();
            while (it.hasNext()) {
                PendingTask t = it.next();
                if (t.id.equals(id)) {
                    return t;
                }
            }
        }
        return null;
    }

    private void trimTaskHistory() {
        while (mTaskQueue.size() > MAX_TASK_HISTORY) {
            PendingTask oldest = mTaskQueue.peekFirst();
            if (oldest != null
                    && (oldest.status == TaskStatus.COMPLETED
                    || oldest.status == TaskStatus.FAILED)) {
                mTaskQueue.removeFirst();
            } else {
                break;
            }
        }
    }

    private void notifyStatusChanged(final PendingTask task) {
        final TaskStateListener l = mListener;
        if (l != null) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    l.onTaskStatusChanged(task);
                }
            });
        }
    }

    private void notifyError(final String error) {
        Log.e(TAG, error);
        final TaskStateListener l = mListener;
        if (l != null) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    l.onError(error);
                }
            });
        }
    }

    public void shutdown() {
        mListener = null;
        mDaemonClient.shutdown();
    }
}
