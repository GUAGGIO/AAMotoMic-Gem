package com.valerio.aamotomic.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;

import java.util.List;
import java.util.Set;

/**
 * Event-Driven + Watchdog Foreground Service for routing Android Auto voice commands
 * to the motorcycle Bluetooth intercom (Cardo, Sena, UClear, etc.).
 *
 * Specific fixes in v10.1-Pro (POCO X7 Pro / HyperOS optimization):
 * 1. Fixed music interruption loop: USAGE_MEDIA is completely separated from voice triggers.
 * 2. Proper release cleanup: clearCommunicationDevice() is always invoked on Android 12+,
 *    restoring full-fidelity A2DP stereo when speech ends instead of staying trapped in mono HFP/SCO.
 * 3. MediaTek / Snapdragon dual-routing fix: on API 31+, uses setCommunicationDevice() exclusively,
 *    preventing legacy startBluetoothSco() race conditions on Dimensity 8300 / HyperOS.
 * 4. Advanced Hotword filter: filters out AudioSource.HOTWORD (1999) and silenced clients (isClientSilenced),
 *    preventing background keyword detectors from falsely activating voice mode.
 * 5. Smart Navigation Filter: ignores USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (12) when mic is idle.
 */
public class AudioRouterService extends Service {
    private static final String CHANNEL_ID = "aamotomic_pro_channel";
    private static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_PREARM_AA_MIC = "com.valerio.aamotomic.pro.ACTION_PREARM_AA_MIC";
    public static final String ACTION_INTERRUPT_SPEECH = "com.valerio.aamotomic.pro.ACTION_INTERRUPT_SPEECH";
    public static final String EXTRA_FROM_BT_CONNECT = "from_bt_connect";
    private static final int MODE_ASSISTANT_CONVERSATION = 7;
    private static final long CONNECTION_GRACE_PERIOD_MS = 25_000L;

    private static volatile BluetoothHeadset headsetProxy = null;
    private static volatile BluetoothA2dp a2dpProxy = null;

    public static volatile boolean isRunning = false;
    public static volatile boolean isSessionOpen = false;
    public static volatile boolean isScoForced = false;
    public static volatile boolean isSpeakingNow = false;
    public static volatile String activeDeviceSummary = "In attesa...";

    public static boolean isAssistantCurrentlySpeaking() {
        return isSessionOpen && isSpeakingNow;
    }

    private AudioManager audioManager;
    private Handler mainHandler;
    private PowerManager.WakeLock cpuWakeLock;
    private AudioTrack scoKeepAliveTrack;

    private String targetMac = "";
    private long idleIntervalMs = 1000L;
    private long releaseDelayMs = 5000L;

    private int lastMode = -1;
    private boolean lastRecState = false;
    private boolean lastSpeakState = false;
    private boolean lastScoState = false;
    private int lastRecordingUid = -1;

    private long lastActiveTimestamp = 0L;
    private long cooldownUntilTimestamp = 0L;
    private long lastSpeechDetectedTimestamp = 0L;
    private long lastLogThrottleTimestamp = 0L;
    private long lastForceScoTimestamp = 0L;
    private boolean wasMusicActiveOnOpen = false;
    private boolean hasAssistantSpokenInSession = false;
    private boolean scoConnectedInSession = false;
    private boolean speechInterruptedByUser = false;
    private long speechInterruptedTimestamp = 0L;
    private boolean releaseInProgress = false;
    private boolean modeForcedByUs = false;
    private boolean sawAssistantMode7InSession = false;
    private boolean hadRecordingInSession = false;
    private boolean loggedRouteSuccessInSession = false;
    private boolean playedReadyBeepInSession = false;
    private long mode7PreArmUntilMs = 0L;
    private long lastTargetMissingLogMs = 0L;
    private int consecutiveScoFailAttempts = 0;
    private int keepAliveSessionId = -1;
    private long lastKeepAliveStopMs = 0L;
    private long lastWakeLockAcquireMs = 0L;
    private long serviceStartTimeMs = 0L;
    private int consecutiveDisconnectedTicks = 0;

    private final Runnable releaseStep1Runnable = new Runnable() {
        @Override
        public void run() {
            if (!releaseInProgress || isSessionOpen) return;
            try {
                audioManager.stopBluetoothSco();
                audioManager.setBluetoothScoOn(false);
            } catch (Exception ignored) {
            }
            mainHandler.postDelayed(releaseStep2Runnable, 100L);
        }
    };

    private final Runnable releaseStep2Runnable = new Runnable() {
        @Override
        public void run() {
            if (!releaseInProgress || isSessionOpen) return;
            try {
                int currentMode = audioManager.getMode();
                if ((modeForcedByUs || currentMode == AudioManager.MODE_IN_COMMUNICATION)
                        && currentMode != AudioManager.MODE_IN_CALL) {
                    audioManager.setMode(AudioManager.MODE_NORMAL);
                }
            } catch (Exception ignored) {
            }
            modeForcedByUs = false;
            finishReleaseState();
        }
    };

    private final Runnable delayedScoFallbackRunnable = new Runnable() {
        @Override
        @SuppressWarnings("deprecation")
        public void run() {
            if (!isRunning || !isSessionOpen || releaseInProgress || audioManager == null) return;
            if (isScoOnSafe()) return;
            int mode = audioManager.getMode();
            if (mode == AudioManager.MODE_IN_CALL) return;
            try {
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
                DiagLogger.log(AudioRouterService.this, "[SCO-FALLBACK] startBluetoothSco() ritardato (250ms) invocato (mode=" + mode + ")");
            } catch (Exception e) {
                DiagLogger.log(AudioRouterService.this, "[SCO-FALLBACK] startBluetoothSco ritardato warning: " + e.getMessage());
            }
        }
    };

    private int aggressiveReassertTick = 0;
    private int aggressiveSessionReasserts = 0;

    private AudioManager.AudioRecordingCallback recordingCallback;
    private AudioManager.AudioPlaybackCallback playbackCallback;
    private Object commDeviceListener; // AudioManager.OnCommunicationDeviceChangedListener (API 31+)
    private Object modeChangedListener; // AudioManager.OnModeChangedListener (API 31+)
    private BroadcastReceiver btStateReceiver;

    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning) return;
            long now = System.currentTimeMillis();
            if (!isBluetoothEnabled()) {
                DiagLogger.log(AudioRouterService.this, "[WATCHDOG] Bluetooth spento -> arresto servizio.");
                stopSelf();
                return;
            }
            if (now - serviceStartTimeMs >= CONNECTION_GRACE_PERIOD_MS) {
                if (!isTargetBluetoothConnected(AudioRouterService.this, targetMac)) {
                    consecutiveDisconnectedTicks++;
                    if (consecutiveDisconnectedTicks >= 5) {
                        DiagLogger.log(AudioRouterService.this, "[WATCHDOG] Interfono target scollegato (" + targetMac + ") -> arresto servizio.");
                        stopSelf();
                        return;
                    }
                } else {
                    consecutiveDisconnectedTicks = 0;
                }
            }
            evaluateAudioState("watchdog");
            long nextDelay = computeNextTickMs();
            mainHandler.postDelayed(this, nextDelay);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        DiagLogger.ensureServerStarted(this);
        mainHandler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            // CPU partial wake lock ensures reliable background routing without turning screen ON in pocket
            cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AAMotoMicPro::VoiceSessionLock");
            cpuWakeLock.setReferenceCounted(false);
        }
        createNotificationChannel();
        initBluetoothProfileProxies();
        registerNativeAudioCallbacks();
        registerBtStateReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        targetMac = AppPrefs.getTargetMac(this);
        idleIntervalMs = AppPrefs.getCheckIntervalMs(this);
        releaseDelayMs = AppPrefs.getReleaseDelayMs(this);

        Notification notification = buildNotification("Monitoraggio attivo (" +
                (targetMac.isEmpty() ? "Nessun MAC" : targetMac) + ")");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (targetMac.isEmpty()) {
            DiagLogger.log(this, "[SERVICE] Avvio annullato: nessun MAC configurato.");
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!isBluetoothEnabled()) {
            DiagLogger.log(this, "[SERVICE] Avvio annullato: Bluetooth spento.");
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean fromBtConnect = intent != null && intent.getBooleanExtra(EXTRA_FROM_BT_CONNECT, false);
        if (!fromBtConnect && !isTargetBluetoothConnected(this, targetMac)) {
            DiagLogger.log(this, "[SERVICE] Avvio annullato: interfono target (" + targetMac + ") non connesso.");
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean wasRunning = isRunning;
        isRunning = true;
        if (!wasRunning || fromBtConnect) {
            serviceStartTimeMs = System.currentTimeMillis();
            consecutiveDisconnectedTicks = 0;
        }

        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_PREARM_AA_MIC.equals(action)) {
                DiagLogger.log(this, "[AA-BRIDGE] Pre-arm microfono Bluetooth SCO per Android Auto!");
                isSessionOpen = true;
                lastActiveTimestamp = System.currentTimeMillis();
                speechInterruptedByUser = false;
                acquireWakeLock();
                forceScoToTarget();
                mainHandler.removeCallbacks(watchdogRunnable);
                mainHandler.post(watchdogRunnable);
                return START_STICKY;
            } else if (ACTION_INTERRUPT_SPEECH.equals(action)) {
                DiagLogger.log(this, "[AA-BRIDGE] Interruzione risposta Assistente richiesta da pulsante!");
                speechInterruptedByUser = true;
                speechInterruptedTimestamp = System.currentTimeMillis();
                interruptAssistantSpeech();
                releaseScoSession("Risposta interrotta da pulsante interfono (AA Bridge)");
                return START_STICKY;
            }
        }

        isRunning = true;
        DiagLogger.log(this, "=== AAMotoMic Gem Service Started ===");
        DiagLogger.log(this, "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " | Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
        DiagLogger.log(this, "Config: target=" + targetMac
                + " | watchdog=" + idleIntervalMs + "ms"
                + " | releaseDelay=" + releaseDelayMs + "ms"
                + " | aggressive=" + AppPrefs.isAggressiveMode(this)
                + " | geminiLive=" + AppPrefs.isGeminiLiveMode(this));
        logAvailableDevices();

        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.post(watchdogRunnable);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        mainHandler.removeCallbacksAndMessages(null);
        unregisterBtStateReceiver();
        unregisterNativeAudioCallbacks();
        closeBluetoothProfileProxies();
        releaseWakeLock();
        performFullAudioCleanup();
        isSessionOpen = false;
        isScoForced = false;
        activeDeviceSummary = "Servizio fermato";
        DiagLogger.log(this, "[SERVICE] Servizio arrestato e risorse audio rilasciate.");
        super.onDestroy();
    }

    private long computeNextTickMs() {
        if (isSessionOpen || isScoForced) {
            return AppPrefs.isAggressiveMode(this) ? 150L : 300L;
        }
        return AppPrefs.getCheckIntervalMs(this);
    }

    /**
     * Registers native callbacks so microphone routing reacts in ~0ms
     * instead of waiting for the polling timer tick.
     */
    private void registerNativeAudioCallbacks() {
        if (audioManager == null) return;

        recordingCallback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                mainHandler.post(() -> evaluateAudioState("event:recordingChanged"));
            }
        };
        audioManager.registerAudioRecordingCallback(recordingCallback, mainHandler);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    mainHandler.post(() -> evaluateAudioState("event:playbackChanged"));
                }
            };
            audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioManager.OnCommunicationDeviceChangedListener devListener = device -> {
                String addr = (device != null) ? safeGetAddress(device) : "none";
                mainHandler.post(() -> {
                    // Protect routing ONLY while user is speaking OR Assistant is actively replying!
                    // If the Assistant is speaking (mic idle) and SCO drops after already being connected,
                    // the user pressed the intercom button to interrupt the response.
                    long now = System.currentTimeMillis();
                    if (isSessionOpen && !releaseInProgress && !speechInterruptedByUser) {
                        if (Build.VERSION.SDK_INT < 37 && !sawAssistantMode7InSession
                                && !lastRecState && hasAssistantSpokenInSession
                                && scoConnectedInSession && !isScoOnSafe()) {
                            evaluateAudioState("event:intercomButtonInterrupt");
                            return;
                        }
                        if ((lastRecState || lastSpeakState) && !addr.equalsIgnoreCase(targetMac)
                                && (now - lastForceScoTimestamp >= 1500L)) {
                            DiagLogger.log(AudioRouterService.this,
                                    "[EVENT-OVERRIDE] Mic/Audio spostato durante voce/risposta attiva. Ri-forzo interfono.");
                            aggressiveSessionReasserts++;
                            forceScoToTarget();
                        }
                    }
                });
            };
            commDeviceListener = devListener;
            audioManager.addOnCommunicationDeviceChangedListener(getMainExecutor(), devListener);

            AudioManager.OnModeChangedListener mListener = mode ->
                    mainHandler.post(() -> evaluateAudioState("event:modeChanged=" + mode));
            modeChangedListener = mListener;
            audioManager.addOnModeChangedListener(getMainExecutor(), mListener);
        }
    }

    private void unregisterNativeAudioCallbacks() {
        if (audioManager == null) return;
        try {
            if (recordingCallback != null) {
                audioManager.unregisterAudioRecordingCallback(recordingCallback);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallback != null) {
                audioManager.unregisterAudioPlaybackCallback(playbackCallback);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (commDeviceListener instanceof AudioManager.OnCommunicationDeviceChangedListener) {
                    audioManager.removeOnCommunicationDeviceChangedListener(
                            (AudioManager.OnCommunicationDeviceChangedListener) commDeviceListener);
                }
                if (modeChangedListener instanceof AudioManager.OnModeChangedListener) {
                    audioManager.removeOnModeChangedListener(
                            (AudioManager.OnModeChangedListener) modeChangedListener);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Core evaluation logic determining whether a voice command or call is active.
     */
    private void evaluateAudioState(String triggerSource) {
        if (!isRunning || audioManager == null) return;

        targetMac = AppPrefs.getTargetMac(this);
        releaseDelayMs = AppPrefs.getReleaseDelayMs(this);
        long now = System.currentTimeMillis();

        int mode = audioManager.getMode();
        boolean recActive = isAudioRecordingActive();
        if (recActive && speechInterruptedByUser) {
            speechInterruptedByUser = false;
        }
        boolean speakActive = isAssistantPlaybackActive(recActive, now);
        boolean musicActive = audioManager.isMusicActive();
        boolean scoOn = isScoOnSafe();

        int prevMode = lastMode;
        if (mode != lastMode) {
            DiagLogger.log(this, "[MODE] " + lastMode + " -> " + mode + " (" + triggerSource + ")");
            lastMode = mode;
        }

        if (mode == MODE_ASSISTANT_CONVERSATION && prevMode != MODE_ASSISTANT_CONVERSATION
                && !releaseInProgress && now >= cooldownUntilTimestamp) {
            sawAssistantMode7InSession = true;
            if (!recActive && !hadRecordingInSession) {
                mode7PreArmUntilMs = now + 2500L;
                DiagLogger.log(this, "[PRE-ARM] Rilevato MODE_ASSISTANT_CONVERSATION (7) -> pre-aggancio immediato SCO!");
            }
        }
        if (mode == MODE_ASSISTANT_CONVERSATION && isSessionOpen) {
            sawAssistantMode7InSession = true;
        }
        if (recActive) {
            mode7PreArmUntilMs = 0L; // Recording has started; recActive now owns the session lifecycle
        }

        if (scoOn != lastScoState) {
            DiagLogger.log(this, "[SCO] State: " + lastScoState + " -> " + scoOn);
            lastScoState = scoOn;
        }

        if (isSessionOpen && scoOn) {
            scoConnectedInSession = true;
            consecutiveScoFailAttempts = 0;
        }

        // If the Assistant is speaking (mic idle) and SCO drops after already being connected,
        // the user pressed the physical intercom button to stop the response!
        // Skip on Android 17 / MODE_ASSISTANT_CONVERSATION (7), where Gemini itself intentionally
        // drops SCO right after ASR ends to speak its reply over stereo A2DP.
        if (Build.VERSION.SDK_INT < 37 && !sawAssistantMode7InSession
                && isSessionOpen && !releaseInProgress && !recActive
                && hasAssistantSpokenInSession && (speakActive || lastSpeakState)
                && scoConnectedInSession && !scoOn) {
            DiagLogger.log(this, "[INTERRUPT] Pulsante interfono premuto durante risposta -> stop immediato Assistente e ripristino A2DP!");
            speechInterruptedByUser = true;
            speechInterruptedTimestamp = now;
            scoConnectedInSession = false;
            lastSpeakState = false;
            lastSpeechDetectedTimestamp = 0L;
            interruptAssistantSpeech();
            releaseScoSession("Risposta interrotta da pulsante interfono");
            return;
        }

        if (recActive != lastRecState || speakActive != lastSpeakState) {
            DiagLogger.log(this, "[STATE] trigger=" + triggerSource
                    + " mode=" + mode
                    + " rec=" + recActive
                    + " speak=" + speakActive
                    + " sco=" + scoOn
                    + " music=" + musicActive
                    + " forced=" + isScoForced
                    + " session=" + isSessionOpen);
        }

        boolean recRisingEdge = recActive && !lastRecState;
        lastRecState = recActive;
        lastSpeakState = speakActive;
        isSpeakingNow = speakActive;

        // Determine if an active voice session should be routed right now.
        // IMPORTANT: Do NOT use (mode == MODE_IN_COMMUNICATION) as a trigger here because
        // our own service sets MODE_IN_COMMUNICATION to prevent Android's 6-second idle SCO drop
        // during long Assistant answers!
        boolean preArmedByMode7 = (now < mode7PreArmUntilMs);
        // Keep SCO continuously open from pre-arm / recording right through Gemini's USAGE_ASSISTANT
        // TTS answer so Android 17 never routes the opening syllable (or whole reply) to EARPIECE [2]!
        boolean activeNow = recActive
                || preArmedByMode7
                || speakActive
                || (mode == AudioManager.MODE_IN_CALL);

        if (activeNow) {
            // Cancel any pending release steps immediately so a resumed sentence is NEVER cut off!
            if (releaseInProgress) {
                releaseInProgress = false;
                mainHandler.removeCallbacks(releaseStep1Runnable);
                mainHandler.removeCallbacks(releaseStep2Runnable);
                DiagLogger.log(this, "[RELEASE] Rilascio annullato: ripresa attività vocale/risposta.");
            }
            if (!isSessionOpen) {
                isSessionOpen = true;
                wasMusicActiveOnOpen = musicActive;
                hasAssistantSpokenInSession = false;
                scoConnectedInSession = scoOn;
                sawAssistantMode7InSession = (mode == MODE_ASSISTANT_CONVERSATION || preArmedByMode7);
                hadRecordingInSession = recActive;
                loggedRouteSuccessInSession = false;
                playedReadyBeepInSession = false;
                consecutiveScoFailAttempts = 0;
                speechInterruptedByUser = false;
                acquireWakeLock();
                DiagLogger.log(this, "[SESSION] Aperta | WasMusicActive=" + wasMusicActiveOnOpen
                        + " | trigger=" + triggerSource);
                updateNotification("Sessione Vocale Attiva -> Interfono");
            } else {
                renewWakeLockIfNeeded(now);
            }
            if (recActive) {
                hadRecordingInSession = true;
            }
            if (recRisingEdge) {
                hasAssistantSpokenInSession = false;
            }
            if (speakActive && !recActive) {
                hasAssistantSpokenInSession = true;
            }
            lastActiveTimestamp = now;
            checkAndForceSco(recRisingEdge || (preArmedByMode7 && !isScoForced));
        } else if ((isScoForced || isSessionOpen) && !releaseInProgress) {
            boolean unusedPreArm = sawAssistantMode7InSession
                    && !hadRecordingInSession && !hasAssistantSpokenInSession;
            boolean mode7SpokenDone = hasAssistantSpokenInSession
                    && (Build.VERSION.SDK_INT >= 37 || sawAssistantMode7InSession);
            boolean mode7ExitedCleanly = sawAssistantMode7InSession && !modeForcedByUs
                    && hadRecordingInSession && !hasAssistantSpokenInSession
                    && mode == AudioManager.MODE_NORMAL;
            long effectiveWaitMs;
            String releaseReason;
            if (unusedPreArm) {
                effectiveWaitMs = 200L;
                releaseReason = "Pre-arm mode=7 scaduto senza registrazione: rilascio rapido";
            } else if (mode7SpokenDone) {
                effectiveWaitMs = Math.min(releaseDelayMs, 1200L);
                releaseReason = "Fine risposta Gemini (Android 17): rilascio rapido HFP (" + effectiveWaitMs + "ms)";
            } else if (mode7ExitedCleanly) {
                effectiveWaitMs = 500L;
                releaseReason = "Google uscito da mode=7 -> rilascio rapido HFP (500ms)";
            } else if (hasAssistantSpokenInSession) {
                effectiveWaitMs = releaseDelayMs;
                releaseReason = "Fine parlato: release delay (" + effectiveWaitMs + "ms) scaduto";
            } else {
                effectiveWaitMs = Math.max(releaseDelayMs, 8500L);
                releaseReason = "Fine parlato: release delay (" + effectiveWaitMs + "ms) scaduto";
            }
            if (now - lastActiveTimestamp >= effectiveWaitMs) {
                releaseScoSession(releaseReason);
            }
        }

        // Safety timeout to prevent any stuck session: 300s (Gemini Live) or 45s (standard)
        if (isScoForced && !releaseInProgress) {
            long maxSessionMs = AppPrefs.isGeminiLiveMode(this) ? 300_000L : 45_000L;
            if (now - lastActiveTimestamp >= maxSessionMs && !recActive && !speakActive) {
                DiagLogger.log(this, "[SESSION] Safety timeout (" + (maxSessionMs / 1000) + "s) scaduto -> rilascio.");
                releaseScoSession("Safety timeout");
            }
        }
    }

    private void checkAndForceSco(boolean urgentTrigger) {
        String currentAddr = getCurrentCommunicationDeviceAddress();
        boolean scoOn = isScoOnSafe();
        long now = System.currentTimeMillis();

        if (currentAddr.equalsIgnoreCase(targetMac)) {
            // Keep our UID active in PlaybackActivityMonitor so AudioDeviceBroker never triggers
            // its 6000ms MSG_I_CHECK_COMMUNICATION_ROUTE_CLIENT_STATE inactivity drop!
            startScoKeepAliveTrack();
            if (!isScoForced) {
                isScoForced = true;
                activeDeviceSummary = " Connesso a " + targetMac;
            }
            if (scoOn && !loggedRouteSuccessInSession) {
                loggedRouteSuccessInSession = true;
                DiagLogger.log(this, ">>> SUCCESS: Microfono e SCO attivi su interfono (" + targetMac + ")");
                int curMode = audioManager.getMode();
                if (!playedReadyBeepInSession
                        && curMode != AudioManager.MODE_IN_CALL
                        && (lastRecState || now < mode7PreArmUntilMs)) {
                    playedReadyBeepInSession = true;
                    playScoReadyBeep();
                }
            }
            if (!scoOn) {
                // Re-activate if user is speaking OR Assistant is actively speaking its response,
                // with 1500ms debounce so async SCO negotiation has time to complete.
                if ((urgentTrigger || lastRecState || lastSpeakState)
                        && (now - lastForceScoTimestamp >= 1500L)) {
                    DiagLogger.log(this, "[SCO] SCO disconnesso durante voce/risposta attiva, riattivo...");
                    forceScoToTarget();
                }
            } else if (AppPrefs.isAggressiveMode(this)) {
                aggressiveReassertTick++;
                if ((urgentTrigger || aggressiveReassertTick >= 6)
                        && (now - lastForceScoTimestamp >= 1500L)) {
                    aggressiveReassertTick = 0;
                    aggressiveSessionReasserts++;
                    forceScoToTarget();
                }
            }
        } else {
            long elapsedSinceForce = now - lastForceScoTimestamp;
            if (elapsedSinceForce >= 1500L || (urgentTrigger && elapsedSinceForce >= 350L)) {
                if (now - lastLogThrottleTimestamp > 2000L) {
                    DiagLogger.log(this, "[ROUTING] Mic attuale='" + currentAddr + "', forzo target='" + targetMac + "'");
                    lastLogThrottleTimestamp = now;
                }
                forceScoToTarget();
            }
        }
    }

    /**
     * Routes the microphone and Assistant voice output to the target intercom.
     * Dispatches setMode/setCommunicationDevice immediately at 0ms, then starts the silent
     * keep-alive AudioTrack so AudioDeviceBroker never kills SCO after 6.0s.
     */
    @SuppressWarnings("deprecation")
    private void forceScoToTarget() {
        lastForceScoTimestamp = System.currentTimeMillis();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                int preMode = audioManager.getMode();
                if (preMode != AudioManager.MODE_IN_CALL
                        && preMode != AudioManager.MODE_IN_COMMUNICATION) {
                    try {
                        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                        modeForcedByUs = true;
                        int postMode = audioManager.getMode();
                        if (preMode == MODE_ASSISTANT_CONVERSATION || postMode != preMode) {
                            DiagLogger.log(this, "[MODE-FORCE] setMode(MODE_IN_COMMUNICATION): "
                                    + preMode + " -> " + postMode);
                        }
                    } catch (Exception e) {
                        DiagLogger.log(this, "[MODE-FORCE] setMode warning: " + e.getMessage());
                    }
                }
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                int btHeadsetCount = 0;
                for (AudioDeviceInfo dev : devices) {
                    int t = dev.getType();
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                        btHeadsetCount++;
                    }
                }
                boolean found = false;
                for (AudioDeviceInfo dev : devices) {
                    int type = dev.getType();
                    if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                        String addr = safeGetAddress(dev);
                        if (addr.equalsIgnoreCase(targetMac) || (addr.isEmpty() && btHeadsetCount == 1)) {
                            boolean ok = audioManager.setCommunicationDevice(dev);
                            found = true;
                            if (ok) {
                                isScoForced = true;
                                activeDeviceSummary = "Attivo su " + dev.getProductName() + " (" + addr + ")";
                                DiagLogger.log(this, "[SCO] setCommunicationDevice SUCCESS: type="
                                        + type + " addr=" + addr + " name=" + dev.getProductName());
                            } else {
                                DiagLogger.log(this, "[SCO] setCommunicationDevice FAILED: type="
                                        + type + " addr=" + addr);
                            }
                            if (!isScoOnSafe()) {
                                if (consecutiveScoFailAttempts >= 1) {
                                    mainHandler.removeCallbacks(delayedScoFallbackRunnable);
                                    try {
                                        audioManager.startBluetoothSco();
                                        audioManager.setBluetoothScoOn(true);
                                        DiagLogger.log(this, "[SCO-FALLBACK] startBluetoothSco() ausiliario invocato (retry #"
                                                + consecutiveScoFailAttempts + ", mode=" + audioManager.getMode() + ")");
                                    } catch (Exception e) {
                                        DiagLogger.log(this, "[SCO-FALLBACK] startBluetoothSco warning: " + e.getMessage());
                                    }
                                } else {
                                    mainHandler.removeCallbacks(delayedScoFallbackRunnable);
                                    mainHandler.postDelayed(delayedScoFallbackRunnable, 250L);
                                }
                                consecutiveScoFailAttempts++;
                            } else {
                                mainHandler.removeCallbacks(delayedScoFallbackRunnable);
                                consecutiveScoFailAttempts = 0;
                            }
                            break;
                        }
                    }
                }
                if (!found) {
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastTargetMissingLogMs >= 5000L) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < devices.size(); i++) {
                            AudioDeviceInfo d = devices.get(i);
                            if (i > 0) sb.append(" | ");
                            sb.append("type=").append(d.getType())
                                    .append(",addr=").append(safeGetAddress(d))
                                    .append(",name=").append(d.getProductName());
                        }
                        DiagLogger.log(this, "[SCO] Target " + targetMac
                                + " non presente tra communication devices disponibili: [" + sb + "]");
                        lastTargetMissingLogMs = nowMs;
                    }
                    trySwitchActiveHfpDevice(targetMac);
                    if (!isScoOnSafe() && audioManager.getMode() != AudioManager.MODE_IN_CALL) {
                        try {
                            audioManager.startBluetoothSco();
                            audioManager.setBluetoothScoOn(true);
                            DiagLogger.log(this, "[SCO-FALLBACK] Target non in lista -> startBluetoothSco() legacy invocato (mode="
                                    + audioManager.getMode() + ")");
                        } catch (Exception e) {
                            DiagLogger.log(this, "[SCO-FALLBACK] startBluetoothSco legacy warning: " + e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                DiagLogger.log(this, "[SCO] Errore setCommunicationDevice: " + e.getMessage());
            }
        } else {
            // Android 7 - 11 fallback
            try {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
            } catch (Exception e) {
                DiagLogger.log(this, "[SCO] startBluetoothSco legacy error: " + e.getMessage());
            }
            isScoForced = true;
            activeDeviceSummary = "SCO Legacy attivo (" + targetMac + ")";
        }

        // Start keep-alive AFTER dispatching setMode/setCommunicationDevice so routing reacts in ~0ms.
        startScoKeepAliveTrack();
    }

    /**
     * Maintains a zero-filled silent AudioTrack under our own UID while a voice session is open.
     * In Android's AudioDeviceBroker, setCommunicationDevice() starts a 6000ms timer
     * (MSG_I_CHECK_COMMUNICATION_ROUTE_CLIENT_STATE) that checks:
     *   mAudioService.isPlaybackActiveForUid(crc.getUid()) || mAudioService.isRecordingActiveForUid(crc.getUid())
     * Because Google Assistant runs under a different UID, our UID would otherwise show no active
     * playback/recording and AudioDeviceBroker would tear down SCO every 6.0 seconds!
     * Playing digital silence with USAGE_VOICE_COMMUNICATION_SIGNALLING keeps our UID active in
     * PlaybackActivityMonitor without affecting music or audio focus.
     */
    private void startScoKeepAliveTrack() {
        if (scoKeepAliveTrack != null) {
            try {
                if (scoKeepAliveTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    return;
                }
                scoKeepAliveTrack.play();
                return;
            } catch (Exception ignored) {
                stopScoKeepAliveTrack();
            }
        }
        try {
            int sampleRate = 8000;
            int frameCount = 800; // 100ms of 16-bit mono digital silence
            byte[] silence = new byte[frameCount * 2];
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            scoKeepAliveTrack = new AudioTrack(
                    attrs,
                    format,
                    silence.length,
                    AudioTrack.MODE_STATIC,
                    AudioManager.AUDIO_SESSION_ID_GENERATE);
            scoKeepAliveTrack.write(silence, 0, silence.length);
            scoKeepAliveTrack.setLoopPoints(0, frameCount, -1);
            keepAliveSessionId = scoKeepAliveTrack.getAudioSessionId();
            scoKeepAliveTrack.play();
            DiagLogger.log(this, "[KEEPALIVE] Silent AudioTrack attivo (anti-timeout 6s AudioDeviceBroker).");
        } catch (Exception e) {
            DiagLogger.log(this, "[KEEPALIVE] Errore avvio AudioTrack: " + e.getMessage());
        }
    }

    private void stopScoKeepAliveTrack() {
        if (scoKeepAliveTrack != null) {
            try {
                scoKeepAliveTrack.setLoopPoints(0, 0, 0);
                scoKeepAliveTrack.pause();
                scoKeepAliveTrack.flush();
                scoKeepAliveTrack.stop();
            } catch (Exception ignored) {
            }
            try {
                scoKeepAliveTrack.release();
            } catch (Exception ignored) {
            }
            scoKeepAliveTrack = null;
            lastKeepAliveStopMs = System.currentTimeMillis();
            DiagLogger.log(this, "[KEEPALIVE] Silent AudioTrack rilasciato.");
        }
    }

    /**
     * Cleanly releases the communication device routing, seamlessly restoring
     * high-definition A2DP stereo music playback without pausing or cutting audio.
     */
    @SuppressWarnings("deprecation")
    private void releaseScoSession(String reason) {
        if (releaseInProgress) return;
        releaseInProgress = true;
        isSessionOpen = false;
        isScoForced = false;

        DiagLogger.log(this, "[RELEASE] Avvio rilascio mic (" + reason + ")");
        stopScoKeepAliveTrack();
        releaseWakeLock();
        boolean isFastMode7 = (sawAssistantMode7InSession || Build.VERSION.SDK_INT >= 37);
        cooldownUntilTimestamp = System.currentTimeMillis() + (isFastMode7 ? 800L : 2500L);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice();
                DiagLogger.log(this, "[RELEASE] clearCommunicationDevice eseguito -> ripristino A2DP stereo.");
            } catch (Exception e) {
                DiagLogger.log(this, "[RELEASE] clearCommunicationDevice warning: " + e.getMessage());
            }
        }

        mainHandler.removeCallbacks(delayedScoFallbackRunnable);
        mainHandler.removeCallbacks(releaseStep1Runnable);
        mainHandler.removeCallbacks(releaseStep2Runnable);
        mainHandler.postDelayed(releaseStep1Runnable, 100L);
    }

    private void finishReleaseState() {
        if (AppPrefs.isAggressiveMode(this) && aggressiveSessionReasserts > 0) {
            DiagLogger.log(this, "[AGGRESSIVE] Fine sessione | re-asserts=" + aggressiveSessionReasserts);
        }
        aggressiveSessionReasserts = 0;
        aggressiveReassertTick = 0;
        isScoForced = false;
        isSessionOpen = false;
        isSpeakingNow = false;
        wasMusicActiveOnOpen = false;
        hasAssistantSpokenInSession = false;
        scoConnectedInSession = false;
        sawAssistantMode7InSession = false;
        hadRecordingInSession = false;
        loggedRouteSuccessInSession = false;
        playedReadyBeepInSession = false;
        mode7PreArmUntilMs = 0L;
        consecutiveScoFailAttempts = 0;
        lastSpeechDetectedTimestamp = 0L;
        releaseInProgress = false;
        activeDeviceSummary = "In ascolto (" + targetMac + ")";
        updateNotification("Monitoraggio attivo (" + targetMac + ")");
        DiagLogger.log(this, "[SESSION] Sessione chiusa. Audio A2DP stereo libero.");
    }

    /**
     * Requests transient exclusive AudioFocus for 350ms and then abandons it.
     * This causes Google Assistant / Gemini (and Android Auto CAR.AUDIO.AFM) to receive
     * onAudioFocusLoss(AUDIOFOCUS_LOSS_TRANSIENT) and immediately abort speech playback,
     * while allowing any underlying music player (Spotify, YouTube Music, etc.) to resume A2DP stereo.
     */
    @SuppressWarnings("deprecation")
    private void interruptAssistantSpeech() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                AudioFocusRequest req = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(focusChange -> {})
                        .build();
                int res = audioManager.requestAudioFocus(req);
                DiagLogger.log(this, "[INTERRUPT] Transient Exclusive AudioFocus richiesto (res=" + res + ") per fermare TTS/Gemini.");
                mainHandler.postDelayed(() -> {
                    try {
                        audioManager.abandonAudioFocusRequest(req);
                        DiagLogger.log(this, "[INTERRUPT] Transient Exclusive AudioFocus rilasciato -> musica libera.");
                    } catch (Exception ignored) {
                    }
                }, 350L);
            } else {
                AudioManager.OnAudioFocusChangeListener listener = focusChange -> {};
                audioManager.requestAudioFocus(listener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
                mainHandler.postDelayed(() -> {
                    try {
                        audioManager.abandonAudioFocus(listener);
                    } catch (Exception ignored) {
                    }
                }, 350L);
            }
        } catch (Exception e) {
            DiagLogger.log(this, "[INTERRUPT] Errore interruptAssistantSpeech: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void performFullAudioCleanup() {
        stopScoKeepAliveTrack();
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            }
            audioManager.stopBluetoothSco();
            audioManager.setBluetoothScoOn(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {
        }
        modeForcedByUs = false;
    }

    /**
     * Checks if a genuine user voice recording is active.
     * Filters out silenced clients and background keyword/hotword detectors (source 1999).
     */
    private boolean isAudioRecordingActive() {
        if (audioManager == null) return false;
        try {
            List<AudioRecordingConfiguration> configs = audioManager.getActiveRecordingConfigurations();
            if (configs != null && !configs.isEmpty()) {
                for (AudioRecordingConfiguration cfg : configs) {
                    if (cfg == null) continue;

                    // Filter out background clients silenced by the OS (Android 10+)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            if (cfg.isClientSilenced()) {
                                continue;
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    int source = cfg.getClientAudioSource();
                    // AudioSource.HOTWORD = 1999 (standby detector)
                    // AudioSource.REMOTE_SUBMIX = 8 (system screen audio)
                    if (source == 1999 || source == MediaRecorder.AudioSource.REMOTE_SUBMIX) {
                        continue;
                    }

                    // Only real voice recording sources
                    if (source == MediaRecorder.AudioSource.MIC
                            || source == MediaRecorder.AudioSource.VOICE_RECOGNITION
                            || source == MediaRecorder.AudioSource.VOICE_COMMUNICATION
                            || source == MediaRecorder.AudioSource.UNPROCESSED
                            || source == MediaRecorder.AudioSource.DEFAULT) {

                        int uid = cfg.getClientAudioSessionId();
                        try {
                            Object res = cfg.getClass().getMethod("getClientUid").invoke(cfg);
                            if (res instanceof Integer) {
                                uid = (Integer) res;
                            }
                        } catch (Exception ignored) {
                        }

                        if (uid != lastRecordingUid) {
                            lastRecordingUid = uid;
                            DiagLogger.log(this, "[RECORDING] Voce attiva (source=" + source + ", uid=" + uid + ")");
                        }
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            DiagLogger.log(this, "[ERROR] isAudioRecordingActive: " + e.getMessage());
        }

        if (lastRecordingUid != -1) {
            DiagLogger.log(this, "[RECORDING] Terminato.");
            lastRecordingUid = -1;
        }
        return false;
    }

    /**
     * Checks if Google Assistant or Gemini is actively speaking back to the user.
     * Accurately detects:
     * 1. USAGE_ASSISTANT (16)
     * 2. USAGE_ASSISTANCE_ACCESSIBILITY (11 - Google Speech Services / TTS long readouts)
     * 3. USAGE_VOICE_COMMUNICATION (2 - VoIP / call / duplex assistant)
     * 4. Multi-sentence Speech Smoothing: bridges brief natural pauses between chunks (up to 2000ms)
     *    so long spoken answers are NEVER truncated mid-sentence!
     * USAGE_MEDIA (1) is always strictly excluded.
     */
    private boolean isAssistantPlaybackActive(boolean isRecordingNow, long now) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioManager == null) {
            return false;
        }
        boolean speechDetectedNow = false;
        int voiceCommCount = 0;

        try {
            List<AudioPlaybackConfiguration> configs = audioManager.getActivePlaybackConfigurations();
            if (configs != null) {
                for (AudioPlaybackConfiguration cfg : configs) {
                    if (cfg == null) continue;
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    if (attrs == null) continue;
                    int usage = attrs.getUsage();
                    int contentType = attrs.getContentType();
                    if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING) continue;
                    if (contentType == AudioAttributes.CONTENT_TYPE_SONIFICATION) continue;

                    // Assistant / Gemini Voice response (16)
                    if (usage == AudioAttributes.USAGE_ASSISTANT) {
                        speechDetectedNow = true;
                        break;
                    }

                    // Google Speech Services / Text-to-Speech (11) - used for long answers on Android Auto!
                    // Enabled whenever a voice session is active or mic was recording
                    if (usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY && (isSessionOpen || isRecordingNow)) {
                        speechDetectedNow = true;
                        break;
                    }

                    // Active Voice Communication (2) - guard against self-triggering from our silent keep-alive track
                    if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                        boolean isOwnTrack = false;
                        try {
                            Object uidObj = cfg.getClass().getMethod("getClientUid").invoke(cfg);
                            if (uidObj instanceof Integer && ((Integer) uidObj) == Process.myUid()) {
                                isOwnTrack = true;
                            }
                        } catch (Exception ignored) {
                        }
                        if (!isOwnTrack && keepAliveSessionId > 0) {
                            try {
                                Object sidObj = cfg.getClass().getMethod("getSessionId").invoke(cfg);
                                if (sidObj instanceof Integer && ((Integer) sidObj) == keepAliveSessionId) {
                                    isOwnTrack = true;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        if (!isOwnTrack) {
                            voiceCommCount++;
                        }
                        continue;
                    }

                    // Navigation Guidance (12): only trigger SCO if mic is actively recording
                    if (usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) {
                        if (isRecordingNow) {
                            speechDetectedNow = true;
                            break;
                        }
                    }
                }
            }
            if (!speechDetectedNow && voiceCommCount > 0) {
                boolean ownKeepAliveActiveOrStale = false;
                try {
                    ownKeepAliveActiveOrStale = (scoKeepAliveTrack != null
                            && scoKeepAliveTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING);
                } catch (Exception ignored) {
                }
                if (!ownKeepAliveActiveOrStale && lastKeepAliveStopMs > 0L
                        && (now - lastKeepAliveStopMs) < 1000L) {
                    ownKeepAliveActiveOrStale = true;
                }
                int externalVoiceComm = voiceCommCount - (ownKeepAliveActiveOrStale ? 1 : 0);
                if (externalVoiceComm > 0) {
                    int mode = audioManager.getMode();
                    if (mode == AudioManager.MODE_IN_COMMUNICATION
                            || mode == AudioManager.MODE_IN_CALL
                            || mode == MODE_ASSISTANT_CONVERSATION
                            || isSessionOpen
                            || isRecordingNow) {
                        speechDetectedNow = true;
                    }
                }
            }
        } catch (Exception e) {
            DiagLogger.log(this, "[ERROR] isAssistantPlaybackActive: " + e.getMessage());
        }

        if (!speechDetectedNow) {
            if (speechInterruptedByUser) {
                speechInterruptedByUser = false;
            }
        } else if (speechInterruptedByUser) {
            if (now - speechInterruptedTimestamp < 5000L) {
                return false;
            }
            speechInterruptedByUser = false;
        }

        if (speechDetectedNow) {
            lastSpeechDetectedTimestamp = now;
            return true;
        }

        // Multi-sentence speech smoothing: keep speechActive TRUE during natural pauses
        // between sentences (900ms on Android 17 / mode=7 to avoid staying stuck in HFP, 2500ms legacy)
        if (isSessionOpen && lastSpeechDetectedTimestamp > 0L) {
            long smoothMs = (Build.VERSION.SDK_INT >= 37 || sawAssistantMode7InSession) ? 900L : 2500L;
            if (now - lastSpeechDetectedTimestamp < smoothMs) {
                return true;
            }
        }

        return false;
    }

    /**
     * Plays a soft 70ms two-note chime (880 Hz -> 1174.66 Hz) directly inside the active SCO channel
     * so the rider hears an unmistakable "mic ready" confirmation even when Android mutes Google's
     * opening A2DP chime during the A2DP -> SCO radio switch.
     */
    private void playScoReadyBeep() {
        Thread t = new Thread(() -> {
            AudioTrack track = null;
            try {
                Thread.sleep(60L);
                if (!isRunning || !isSessionOpen || !isScoOnSafe()) {
                    return;
                }
                int sampleRate = 8000;
                int totalSamples = 560; // 70ms total (35ms + 35ms)
                byte[] pcm = new byte[totalSamples * 2];
                for (int i = 0; i < totalSamples; i++) {
                    double freq = (i < 280) ? 880.0 : 1174.66;
                    int localIdx = (i < 280) ? i : (i - 280);
                    double env = Math.sin(Math.PI * localIdx / 280.0);
                    double sample = Math.sin(2.0 * Math.PI * freq * i / sampleRate) * env * 7000.0;
                    short s = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample)));
                    pcm[i * 2] = (byte) (s & 0xFF);
                    pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
                }
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build();
                track = new AudioTrack(
                        attrs,
                        format,
                        pcm.length,
                        AudioTrack.MODE_STATIC,
                        AudioManager.AUDIO_SESSION_ID_GENERATE);
                track.write(pcm, 0, pcm.length);
                track.play();
                DiagLogger.log(AudioRouterService.this, "[BEEP] Segnale acustico SCO pronto riprodotto nel casco.");
                Thread.sleep(180L);
            } catch (Exception e) {
                DiagLogger.log(AudioRouterService.this, "[BEEP] Errore riproduzione beep SCO: " + e.getMessage());
            } finally {
                if (track != null) {
                    try {
                        track.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        track.release();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "AAMotoMic-ScoReadyBeep");
        t.setDaemon(true);
        t.start();
    }

    private void acquireWakeLock() {
        try {
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire(360_000L);
                lastWakeLockAcquireMs = System.currentTimeMillis();
                DiagLogger.log(this, "[WAKELOCK] CPU PartialWakeLock acquisito (schermo rimane spento).");
            }
        } catch (Exception ignored) {
        }
    }

    private void renewWakeLockIfNeeded(long now) {
        try {
            if (cpuWakeLock != null && (!cpuWakeLock.isHeld() || now - lastWakeLockAcquireMs >= 45_000L)) {
                cpuWakeLock.acquire(360_000L);
                lastWakeLockAcquireMs = now;
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
                DiagLogger.log(this, "[WAKELOCK] CPU PartialWakeLock rilasciato.");
            }
        } catch (Exception ignored) {
        }
    }

    public static boolean isBluetoothEnabled() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            return adapter != null && adapter.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    private void initBluetoothProfileProxies() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.HEADSET && proxy instanceof BluetoothHeadset) {
                        headsetProxy = (BluetoothHeadset) proxy;
                    } else if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                        a2dpProxy = (BluetoothA2dp) proxy;
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.HEADSET) {
                        headsetProxy = null;
                    } else if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = null;
                    }
                }
            };
            adapter.getProfileProxy(this, listener, BluetoothProfile.HEADSET);
            adapter.getProfileProxy(this, listener, BluetoothProfile.A2DP);
        } catch (Exception ignored) {
        }
    }

    private void closeBluetoothProfileProxies() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                BluetoothHeadset hs = headsetProxy;
                if (hs != null) {
                    adapter.closeProfileProxy(BluetoothProfile.HEADSET, hs);
                }
                BluetoothA2dp a2dp = a2dpProxy;
                if (a2dp != null) {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
                }
            }
        } catch (Exception ignored) {
        } finally {
            headsetProxy = null;
            a2dpProxy = null;
        }
    }

    private void trySwitchActiveHfpDevice(String target) {
        BluetoothHeadset hs = headsetProxy;
        if (hs == null || target == null || target.isEmpty()) return;
        try {
            List<BluetoothDevice> connected = hs.getConnectedDevices();
            if (connected == null) return;
            for (BluetoothDevice btDev : connected) {
                String addr = "";
                try {
                    addr = btDev.getAddress();
                } catch (SecurityException ignored) {
                }
                if (addr != null && addr.equalsIgnoreCase(target)) {
                    try {
                        hs.getClass().getMethod("setActiveDevice", BluetoothDevice.class)
                                .invoke(hs, btDev);
                        DiagLogger.log(this, "[BT] Richiesto setActiveDevice HFP su target (" + target + ")");
                    } catch (Throwable ignored) {
                    }
                    break;
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static boolean isTargetBluetoothConnected(Context ctx, String mac) {
        if (ctx == null || mac == null || mac.trim().isEmpty() || !isBluetoothEnabled()) {
            return false;
        }
        String target = mac.trim();

        // Layer 1: AudioManager (active audio routing devices)
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    List<AudioDeviceInfo> commDevs = am.getAvailableCommunicationDevices();
                    if (commDevs != null) {
                        for (AudioDeviceInfo dev : commDevs) {
                            int t = dev.getType();
                            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                    || t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                                if (safeGetAddress(dev).equalsIgnoreCase(target)) {
                                    return true;
                                }
                            }
                        }
                    }
                }
                AudioDeviceInfo[] allDevs = am.getDevices(AudioManager.GET_DEVICES_ALL);
                if (allDevs != null) {
                    for (AudioDeviceInfo dev : allDevs) {
                        int t = dev.getType();
                        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                if (safeGetAddress(dev).equalsIgnoreCase(target)) {
                                    return true;
                                }
                            } else {
                                return true;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                DiagLogger.log(ctx, "[BT] Query device connection warning: " + e.getMessage());
            }
        }

        // Layer 2: BluetoothHeadset / BluetoothA2dp profile proxies
        try {
            BluetoothHeadset hs = headsetProxy;
            if (hs != null) {
                List<BluetoothDevice> hsDevs = hs.getConnectedDevices();
                if (hsDevs != null) {
                    for (BluetoothDevice dev : hsDevs) {
                        if (dev != null && target.equalsIgnoreCase(dev.getAddress())) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            BluetoothA2dp a2dp = a2dpProxy;
            if (a2dp != null) {
                List<BluetoothDevice> a2dpDevs = a2dp.getConnectedDevices();
                if (a2dpDevs != null) {
                    for (BluetoothDevice dev : a2dpDevs) {
                        if (dev != null && target.equalsIgnoreCase(dev.getAddress())) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // Layer 3: Bonded BluetoothDevice.isConnected() fallback (works before AudioManager/proxies settle)
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice dev : bonded) {
                        if (dev != null && target.equalsIgnoreCase(dev.getAddress())) {
                            try {
                                Object res = dev.getClass().getMethod("isConnected").invoke(dev);
                                if (Boolean.TRUE.equals(res)) {
                                    return true;
                                }
                            } catch (Exception ignored) {
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return false;
    }

    private void registerBtStateReceiver() {
        if (btStateReceiver != null) return;
        btStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                String act = intent.getAction();
                if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(act)) {
                    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                    if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                        isRunning = false;
                        DiagLogger.log(AudioRouterService.this, "[BT] Bluetooth spento -> arresto immediato servizio.");
                        stopSelf();
                    }
                } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(act)) {
                    BluetoothDevice dev;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                    } else {
                        //noinspection deprecation
                        dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    }
                    if (dev != null) {
                        String addr = "";
                        try {
                            addr = dev.getAddress();
                        } catch (SecurityException ignored) {
                        }
                        if (addr != null && addr.equalsIgnoreCase(targetMac)) {
                            isRunning = false;
                            DiagLogger.log(AudioRouterService.this, "[BT] Interfono scollegato (" + addr + ") -> arresto immediato servizio.");
                            stopSelf();
                        }
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(btStateReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(btStateReceiver, filter);
        }
    }

    private void unregisterBtStateReceiver() {
        if (btStateReceiver != null) {
            try {
                unregisterReceiver(btStateReceiver);
            } catch (Exception ignored) {
            }
            btStateReceiver = null;
        }
    }

    private String getCurrentCommunicationDeviceAddress() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && audioManager != null) {
            try {
                AudioDeviceInfo dev = audioManager.getCommunicationDevice();
                if (dev != null) {
                    return safeGetAddress(dev);
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    public static void logAvailableDevicesStatic(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            List<AudioDeviceInfo> list = am.getAvailableCommunicationDevices();
            StringBuilder sb = new StringBuilder();
            for (AudioDeviceInfo d : list) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append("type=").append(d.getType())
                        .append(",addr=").append(safeGetAddress(d))
                        .append(",name=").append(d.getProductName());
            }
            DiagLogger.log(ctx, "[DEVICES] Available: [" + sb + "]");
        } catch (Exception e) {
            DiagLogger.log(ctx, "[DEVICES] Query error: " + e.getMessage());
        }
    }

    private void logAvailableDevices() {
        logAvailableDevicesStatic(this);
    }

    private static String safeGetAddress(AudioDeviceInfo dev) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                String addr = dev.getAddress();
                return addr != null ? addr : "";
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    @SuppressWarnings("deprecation")
    private boolean isScoOnSafe() {
        try {
            return audioManager != null && audioManager.isBluetoothScoOn();
        } catch (Exception e) {
            return false;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "AAMotoMic Pro Routing Service",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Mantiene attivo il routing del microfono verso l'interfono moto");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String contentText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setContentTitle("AAMotoMic Pro")
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && isRunning) {
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }
}
