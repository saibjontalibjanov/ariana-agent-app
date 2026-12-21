package com.ariana.launcher;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.ariana.launcher.agent.AgentOrchestrator;
import com.ariana.launcher.ipc.DaemonClient;
import com.ariana.launcher.net.AgentNetworkClient;
import com.ariana.launcher.ui.AgentTaskAdapter;
import com.ariana.launcher.ui.ConfirmationCardView;
import com.ariana.launcher.ui.CoreVisualizerView;

import java.util.ArrayList;

public class MainActivity extends Activity {

    private static final String TAG = "ArianaMain";
    private static final int REQ_AUDIO_PERMISSION = 1001;

    private CoreVisualizerView coreVisualizer;
    private ListView taskList;
    private AgentTaskAdapter taskAdapter;
    private ConfirmationCardView confirmationCard;
    private EditText inputField;
    private ImageButton micButton;
    private ImageButton sendButton;
    private TextView responseText;
    private View connectionDot;

    private AgentOrchestrator orchestrator;
    private DaemonClient daemonClient;
    private AgentNetworkClient networkClient;
    private SpeechRecognizer speechRecognizer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean isListening = false;

    private AgentOrchestrator.ConfirmationCallback pendingConfirmation;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setupSystemUi();
        setContentView(R.layout.activity_main);

        coreVisualizer = (CoreVisualizerView) findViewById(R.id.core_visualizer);
        taskList = (ListView) findViewById(R.id.task_list);
        confirmationCard = (ConfirmationCardView) findViewById(R.id.confirmation_card);
        inputField = (EditText) findViewById(R.id.command_input);
        micButton = (ImageButton) findViewById(R.id.mic_button);
        sendButton = (ImageButton) findViewById(R.id.send_button);
        responseText = (TextView) findViewById(R.id.response_text);
        connectionDot = findViewById(R.id.connection_dot);

        taskAdapter = new AgentTaskAdapter();
        taskList.setAdapter(taskAdapter);

        taskAdapter.setOnTaskClickListener(new AgentTaskAdapter.OnTaskClickListener() {
            @Override
            public void onTaskClick(AgentTaskAdapter.AgentTask task) {
                responseText.setText(task.detail);
            }
        });

        inputField.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND
                        || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    submitInput();
                    return true;
                }
                return false;
            }
        });

        sendButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                submitInput();
            }
        });

        micButton.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startListening();
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        stopListening();
                        return true;
                }
                return false;
            }
        });

        confirmationCard.setOnConfirmationResultListener(
                new ConfirmationCardView.OnConfirmationResultListener() {
                    @Override
                    public void onAuthorized() {
                        if (pendingConfirmation != null) {
                            pendingConfirmation.onConfirmed();
                            pendingConfirmation = null;
                        }
                    }

                    @Override
                    public void onDenied() {
                        if (pendingConfirmation != null) {
                            pendingConfirmation.onDenied();
                            pendingConfirmation = null;
                        }
                    }
                });

        daemonClient = new DaemonClient();
        networkClient = new AgentNetworkClient(this);
        orchestrator = new AgentOrchestrator(this, daemonClient, networkClient);
        orchestrator.setTaskStateListener(new OrchestratorListener());
    }

    private void setupSystemUi() {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(0xFF060A10);
        window.setNavigationBarColor(0xFF060A10);
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    protected void onResume() {
        super.onResume();
        daemonClient.connect(new DaemonClient.ConnectionListener() {
            @Override
            public void onConnected() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        connectionDot.setBackgroundColor(0xFF00E676);
                    }
                });
            }

            @Override
            public void onDisconnected() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        connectionDot.setBackgroundColor(0xFFFF1744);
                    }
                });
            }
        });
        coreVisualizer.setState(CoreVisualizerView.AgentState.IDLE);
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopListening();
    }

    @Override
    protected void onDestroy() {
        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
        if (orchestrator != null) {
            orchestrator.shutdown();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Launcher should not finish on back press
    }

    private void submitInput() {
        String text = inputField.getText().toString().trim();
        if (TextUtils.isEmpty(text)) return;
        inputField.setText("");

        coreVisualizer.setState(CoreVisualizerView.AgentState.PROCESSING);
        responseText.setText("Processing...");
        orchestrator.processUserInput(text);
    }

    private void startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    REQ_AUDIO_PERMISSION);
            return;
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available", Toast.LENGTH_SHORT).show();
            return;
        }

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(new SpeechListener());
        }

        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);

        isListening = true;
        coreVisualizer.setState(CoreVisualizerView.AgentState.LISTENING);
        speechRecognizer.startListening(intent);
    }

    private void stopListening() {
        if (speechRecognizer != null && isListening) {
            speechRecognizer.stopListening();
        }
        isListening = false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        if (requestCode == REQ_AUDIO_PERMISSION) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startListening();
            } else {
                Toast.makeText(this, "Microphone permission required for voice input",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    private AgentTaskAdapter.TaskStatus mapStatus(AgentOrchestrator.TaskStatus status) {
        switch (status) {
            case PENDING:
                return AgentTaskAdapter.TaskStatus.PENDING;
            case EXECUTING:
                return AgentTaskAdapter.TaskStatus.ACTIVE;
            case AWAITING_CONFIRMATION:
                return AgentTaskAdapter.TaskStatus.PENDING;
            case COMPLETED:
                return AgentTaskAdapter.TaskStatus.COMPLETED;
            case FAILED:
                return AgentTaskAdapter.TaskStatus.FAILED;
            default:
                return AgentTaskAdapter.TaskStatus.PENDING;
        }
    }

    private ConfirmationCardView.RiskLevel mapRiskLevel(String riskLevel) {
        if ("critical".equals(riskLevel)) return ConfirmationCardView.RiskLevel.CRITICAL;
        if ("high".equals(riskLevel)) return ConfirmationCardView.RiskLevel.HIGH;
        if ("medium".equals(riskLevel)) return ConfirmationCardView.RiskLevel.MEDIUM;
        return ConfirmationCardView.RiskLevel.LOW;
    }

    // --- Orchestrator listener ---

    private class OrchestratorListener implements AgentOrchestrator.TaskStateListener {

        @Override
        public void onTaskAdded(AgentOrchestrator.PendingTask task) {
            AgentTaskAdapter.AgentTask uiTask = new AgentTaskAdapter.AgentTask(
                    task.id,
                    task.description != null ? task.description : "Agent Task",
                    "Status: " + task.status.name(),
                    mapStatus(task.status),
                    android.R.drawable.ic_menu_manage,
                    task.createdAt);
            taskAdapter.addTask(uiTask);
        }

        @Override
        public void onTaskStatusChanged(AgentOrchestrator.PendingTask task) {
            String detail = "Status: " + task.status.name();
            if (task.errorMessage != null) {
                detail = detail + " - " + task.errorMessage;
            }
            taskAdapter.updateTask(task.id, mapStatus(task.status), detail);

            if (task.status == AgentOrchestrator.TaskStatus.EXECUTING) {
                coreVisualizer.setState(CoreVisualizerView.AgentState.EXECUTING);
            } else if (task.status == AgentOrchestrator.TaskStatus.COMPLETED) {
                coreVisualizer.setState(CoreVisualizerView.AgentState.IDLE);
            } else if (task.status == AgentOrchestrator.TaskStatus.FAILED) {
                coreVisualizer.setState(CoreVisualizerView.AgentState.ERROR);
            }
        }

        @Override
        public void onAgentResponse(String text) {
            coreVisualizer.setState(CoreVisualizerView.AgentState.IDLE);
            responseText.setText(text);
        }

        @Override
        public void onConfirmationRequired(AgentOrchestrator.PendingTask task,
                                           AgentOrchestrator.ConfirmationCallback callback) {
            pendingConfirmation = callback;
            coreVisualizer.setState(CoreVisualizerView.AgentState.EXECUTING);
            confirmationCard.show(
                    "Authorization Required",
                    task.description != null ? task.description : "Agent requests permission",
                    "Risk Level: " + task.riskLevel,
                    mapRiskLevel(task.riskLevel));
        }

        @Override
        public void onError(String error) {
            coreVisualizer.setState(CoreVisualizerView.AgentState.ERROR);
            responseText.setText("Error: " + error);
        }
    }

    // --- SpeechRecognizer listener ---

    private class SpeechListener implements RecognitionListener {
        @Override
        public void onReadyForSpeech(Bundle params) { }

        @Override
        public void onBeginningOfSpeech() { }

        @Override
        public void onRmsChanged(float rmsdB) { }

        @Override
        public void onBufferReceived(byte[] buffer) { }

        @Override
        public void onEndOfSpeech() {
            isListening = false;
        }

        @Override
        public void onError(int error) {
            isListening = false;
            coreVisualizer.setState(CoreVisualizerView.AgentState.IDLE);
            Log.w(TAG, "Speech recognition error: " + error);
        }

        @Override
        public void onResults(Bundle results) {
            isListening = false;
            ArrayList<String> matches = results.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION);
            if (matches != null && !matches.isEmpty()) {
                String spokenText = matches.get(0);
                inputField.setText(spokenText);
                submitInput();
            } else {
                coreVisualizer.setState(CoreVisualizerView.AgentState.IDLE);
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            ArrayList<String> partial = partialResults.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION);
            if (partial != null && !partial.isEmpty()) {
                inputField.setText(partial.get(0));
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) { }
    }
}
