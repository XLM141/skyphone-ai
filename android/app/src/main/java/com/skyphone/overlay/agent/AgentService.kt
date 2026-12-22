package com.skyphone.overlay.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.IBinder
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.R
import com.skyphone.overlay.input.SkyAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AgentUiState(
    val serviceActive: Boolean = false,
    val listening: Boolean = false,
    val running: Boolean = false,
    val status: String = "待命（点击悬浮球或下拉磁贴随时唤醒）",
    val logs: List<String> = emptyList(),
    val pendingConfirm: String? = null,
)

/**
 * Always-ready foreground service for the DeepSeek / OpenAI-compatible AI agent.
 * Keeps the HTTP/2 connection warm and the floating bubble attached so it responds immediately.
 */
class AgentService : Service(), AgentUi {

    companion object {
        const val ACTION_START = "com.skyphone.overlay.agent.START"
        const val ACTION_VOICE = "com.skyphone.overlay.agent.VOICE"
        const val ACTION_RUN_TEXT = "com.skyphone.overlay.agent.RUN_TEXT"
        const val ACTION_STOP_TASK = "com.skyphone.overlay.agent.STOP_TASK"
        const val ACTION_STOP_SERVICE = "com.skyphone.overlay.agent.STOP_SERVICE"
        const val EXTRA_TEXT = "text"

        private const val CHANNEL_ID = "skyphone_agent"
        private const val NOTIF_ID = 2002

        @Volatile
        var instance: AgentService? = null
            private set

        private val _state = MutableStateFlow(AgentUiState())
        val state = _state.asStateFlow()

        fun start(context: Context, action: String = ACTION_START, text: String? = null) {
            val intent = Intent(context, AgentService::class.java).setAction(action)
            if (text != null) intent.putExtra(EXTRA_TEXT, text)
            context.startForegroundService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: AgentEngine
    private lateinit var voice: VoiceInput
    private var overlay: AgentOverlay? = null
    private var taskJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        engine = AgentEngine(this, this)
        voice = VoiceInput(this)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIF_ID,
            buildNotification(_state.value.status),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        _state.update { it.copy(serviceActive = true) }
        ensureOverlay()
        LlmClient.warmUp(AiConfig.load(this))

        when (intent?.action) {
            ACTION_VOICE -> startVoiceCommand()
            ACTION_RUN_TEXT -> {
                val t = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (t.isNotBlank()) runInstruction(t)
            }
            ACTION_STOP_TASK -> stopCurrentTask()
            ACTION_STOP_SERVICE -> {
                stopAll()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    fun ensureOverlay() {
        val svc = SkyAccessibilityService.instance
        if (svc != null && overlay == null) {
            overlay = AgentOverlay(this, svc,
                onVoice = { startVoiceCommand() },
                onSendText = { runInstruction(it) },
                onStop = { stopCurrentTask() },
                onConfirm = { resolveConfirm(it) },
            ).also { it.show() }
        }
    }

    fun startVoiceCommand() {
        stopCurrentTask()
        val cfg = AiConfig.load(this)
        LlmClient.warmUp(cfg)
        taskJob = scope.launch {
            _state.update { it.copy(listening = true, running = true, status = "请说话…") }
            overlay?.setExpanded(true)
            val spoken = try {
                voice.listen(cfg) { partial ->
                    if (partial.isNotBlank()) _state.update { it.copy(status = "听到：$partial") }
                }
            } catch (e: VoiceUnavailable) {
                _state.update { it.copy(listening = false, running = false, status = e.message ?: "语音不可用") }
                return@launch
            }
            _state.update { it.copy(listening = false) }
            if (spoken.isNullOrBlank()) {
                _state.update { it.copy(running = false, status = "没听清，点麦克风再试一次") }
                return@launch
            }
            try {
                engine.run(spoken)
            } finally {
                _state.update { it.copy(running = false, listening = false, pendingConfirm = null) }
            }
        }
    }

    fun runInstruction(text: String) {
        if (text.isBlank()) return
        stopCurrentTask()
        val cfg = AiConfig.load(this)
        LlmClient.warmUp(cfg)
        taskJob = scope.launch {
            _state.update { it.copy(running = true, listening = false, status = "准备执行…") }
            try {
                engine.run(text)
            } finally {
                _state.update { it.copy(running = false, listening = false, pendingConfirm = null) }
            }
        }
    }

    fun stopCurrentTask() {
        confirmDeferred?.complete(false)
        confirmDeferred = null
        taskJob?.cancel()
        taskJob = null
        _state.update { it.copy(running = false, listening = false, pendingConfirm = null, status = "已停止") }
    }

    fun resolveConfirm(allowed: Boolean) {
        confirmDeferred?.complete(allowed)
        confirmDeferred = null
        _state.update { it.copy(pendingConfirm = null) }
    }

    private fun stopAll() {
        stopCurrentTask()
        overlay?.hide()
        overlay = null
        _state.update { it.copy(serviceActive = false, status = "已关闭悬浮待命") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun status(text: String) {
        _state.update { it.copy(status = text) }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    override fun log(text: String) {
        OverlayLog.i(text)
        _state.update { s -> s.copy(logs = (s.logs + text).takeLast(40)) }
    }

    override suspend fun confirm(question: String): Boolean {
        val d = CompletableDeferred<Boolean>()
        confirmDeferred = d
        overlay?.setExpanded(true)
        _state.update { it.copy(pendingConfirm = question) }
        return try {
            d.await()
        } finally {
            if (confirmDeferred === d) confirmDeferred = null
            _state.update { it.copy(pendingConfirm = null) }
        }
    }

    override fun onDestroy() {
        overlay?.hide()
        overlay = null
        scope.cancel()
        if (instance === this) instance = null
        _state.update { it.copy(serviceActive = false, running = false, listening = false) }
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AI 随叫随到助手", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            flags,
        )
        fun svc(action: String, code: Int) = PendingIntent.getForegroundService(
            this, code, Intent(this, AgentService::class.java).setAction(action), flags,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Skyphone AI")
            .setContentText(text)
            .setSmallIcon(R.drawable.mark)
            .setOngoing(true)
            .setColor(Color.BLACK)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "说话", svc(ACTION_VOICE, 1)).build())
            .addAction(Notification.Action.Builder(null, "停止", svc(ACTION_STOP_TASK, 2)).build())
            .addAction(Notification.Action.Builder(null, "关闭", svc(ACTION_STOP_SERVICE, 3)).build())
            .build()
    }
}
