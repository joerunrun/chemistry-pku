package com.example.zrgfirstapp

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import org.json.JSONArray
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    private enum class ScreenState {
        WELCOME,
        CONNECTION_CHECK,
        CONNECTION_FAILED,
        CONSENT,
        HOME,
        LIVE_MINIMAL,
        ACTION_MENU,
        CAPTURE_COUNTDOWN,
        DEMO_SELECT,
        DEMO_PLAYING,
        VOICE_LISTENING,
        QA_RECORDING,
        RUNNING,
        RESULT,
    }

    private enum class Mode {
        ASSISTANT,
        EXPERIMENT,
        SAFETY,
        QA,
        OVERLAY_TEST,
    }

    private enum class CameraPermissionAction {
        NONE,
        START_RECORDING,
        CAPTURE,
        QUICK_PHOTO,
    }

    private enum class AudioPermissionAction {
        NONE,
        START_AUDIO_RECORDING,
        START_VIDEO_RECORDING,
        QA,
        VOICE_CONTROL,
    }

    private enum class PassiveListenMode {
        NONE,
        DEMO_STOP,
        RECORD_STOP,
        DEMO_SELECT,
    }

    private data class EyePanel(
        val root: View,
        val titleText: TextView,
        val subtitleText: TextView,
        val optionsRow: LinearLayout,
        val primaryButton: Button,
        val secondaryButton: Button,
        val detectionOverlayContainer: FrameLayout,
        val detectionPreview: ImageView,
        val detectionOverlay: DetectionOverlayView,
        val demoVideoContainer: FrameLayout,
        val demoVideoView: VideoView,
        val progress: ProgressBar,
        val thinkingText: TextView,
        val statusText: TextView,
        val resultText: TextView,
    )

    private lateinit var leftPanel: EyePanel
    private lateinit var rightPanel: EyePanel
    private lateinit var mainRoot: View
    private val panels: List<EyePanel>
        get() = listOf(leftPanel, rightPanel)

    private val connectionMode: String by lazy {
        if (BuildConfig.LOCAL_USB) "usb" else getString(R.string.glasses_connection_mode).trim().lowercase()
    }
    private val baseUrl: String by lazy {
        val urlRes = if (connectionMode == "network") {
            R.string.glasses_service_base_url_network
        } else {
            R.string.glasses_service_base_url_usb
        }
        getString(urlRes).trim().trimEnd('/')
    }
    private val connectionLabel: String by lazy {
        if (connectionMode == "network") "网络连接" else "USB 数据线连接"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var recognitionIndicator: RecognitionIndicator
    private lateinit var gestureDetector: GestureDetector
    private val actionMenuTimeoutMs = 8_000L
    private val captureCountdownMs = 2_500L

    private var screenState = ScreenState.WELCOME
    private var passiveListenMode = PassiveListenMode.NONE
    private var focusIndex = 0
    private var selectedMode = Mode.ASSISTANT
    private var shownPreviewDataUrl: String? = null
    private var thinkingFrame = 0
    private var operationToken = 0
    private val photoControls by lazy { PhotoControls(this) { requestPhoto() } }
    private var quickPhotoBusy = false
    private var photoResult: Pair<String, Int>? = null
    private var activeTaskTitle = ""
    private var lastStatusText = "前后滑动选择，单击确认"
    private var lastResultText = ""
    private var pendingCameraPermissionAction = CameraPermissionAction.NONE
    private var pendingAudioPermissionAction = AudioPermissionAction.NONE
    private var recordingRequested = false
    private var recordingVideo = false
    private var standalonePhotoRequested = false
    private var pendingCheckRequest = ""
    private var recordingStatusText = "未记录"
    private var connectionStatusText = "未测试"
    private var qaAudioSupported = false
    private var voiceIntentSupported = false
    private var voiceControlEnabled = false
    private var voiceControlPausedUntilMs = 0L
    private var recordingService: RecordingService? = null
    private var serviceBound = false
    private var serviceBindRequested = false
    private var studentQuestionPending = false
    private var feedbackResultId: String? = null
    private var studentCommandsEnabled = false
    private var studentRequestInFlight = false
    private val studentPendingUtterances = java.util.ArrayDeque<StudentUtterance>()
    private var studentCommandSource: StudentUtterance? = null
    private var studentRecentDialogue = ""
    private var studentDialogueUntil = 0L
    private var studentForeground = false
    private var assistantPlayer: MediaPlayer? = null
    private var assistantAudioFile: File? = null
    private var experimentReminderPopup: PopupWindow? = null
    private val videoProgress by lazy { VideoProgress(panels.map { it.demoVideoView }) }
    private data class DemoVideo(
        val id: String,
        val label: String,
        val streamUrl: String,
    )
    private var demoVideos: List<DemoVideo> = emptyList()
    private val demoPageSize = 3
    private var playbackGeneration = 0
    private val playbackTimeout = Runnable {
        if (screenState == ScreenState.DEMO_PLAYING && activeDemoVideo != null) {
            releaseDemoPlayers()
            showResult("视频加载超时，请重试", "演示指引失败")
        }
    }
    private var activeDemoVideo: DemoVideo? = null
    private val resultReturnRunnable = Runnable {
        if (screenState == ScreenState.RESULT) {
            enterLiveMinimal()
        }
    }
    private val pendingServiceActions = mutableListOf<(RecordingService) -> Unit>()
    private val actionMenuTimeoutRunnable = Runnable {
        if (screenState == ScreenState.ACTION_MENU) {
            enterLiveMinimal()
        }
    }
    private val recordingStatusRunnable = object : Runnable {
        override fun run() {
            val service = recordingService
            if (recordingRequested && service != null) {
                val status = service.recordingStatus()
                if (status.isNotBlank() && status != recordingStatusText) {
                    recordingStatusText = status
                    if (screenState != ScreenState.RUNNING && screenState != ScreenState.RESULT) {
                        renderScreen()
                    }
                }
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as RecordingService.LocalBinder).service()
            recordingService = service
            serviceBound = true
            serviceBindRequested = false
            recordingRequested = service.studentState != StudentRecordState.IDLE
            recordingVideo = service.studentState in setOf(StudentRecordState.STARTING_VIDEO, StudentRecordState.VIDEO_RECORDING)
            service.onStudentUtterance = { acceptStudentUtterance(it) }
            service.onFeedbackUpload = { id, uploaded ->
                if (studentForeground && id == feedbackResultId && screenState == ScreenState.RESULT && activeTaskTitle == "意见反馈") {
                    lastResultText = if (uploaded) "反馈已提交" else "反馈已保存在眼镜，等待联网提交"
                    renderScreen()
                }
            }
            service.onStudentPhotoUpload = { id, uploaded ->
                if (studentForeground && photoResult == (id to operationToken) && screenState == ScreenState.RESULT) {
                    lastResultText = if (uploaded) "照片已上传" else "上传未完成，将自动重试"
                    renderScreen()
                }
            }
            service.onStudentError = { error ->
                recordingStatusText = error
                if (studentForeground) showResult(error, "记录异常")
            }
            service.onStudentState = { state, status ->
                val wasPreparing = recordingStatusText.contains("准备")
                recordingRequested = state != StudentRecordState.IDLE
                recordingVideo = state in setOf(StudentRecordState.STARTING_VIDEO, StudentRecordState.VIDEO_RECORDING)
                recordingStatusText = status
                if (studentForeground) {
                    renderScreen()
                    if (wasPreparing && state in setOf(StudentRecordState.AUDIO_RECORDING, StudentRecordState.VIDEO_RECORDING, StudentRecordState.FEEDBACK_RECORDING)) {
                        val prompt = when (state) {
                            StudentRecordState.FEEDBACK_RECORDING -> "feedback_start"
                            StudentRecordState.VIDEO_RECORDING -> "student_video_start"
                            else -> "student_audio_start"
                        }
                        playPrompt(prompt) { startVoiceIntentLoop() }
                    }
                }
            }
            recordingStatusText = service.recordingStatus()
            startRecordingStatusSync()
            val actions = pendingServiceActions.toList()
            pendingServiceActions.clear()
            actions.forEach { it.invoke(service) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recordingService = null
            serviceBound = false
            serviceBindRequested = false
            if (recordingRequested) {
                recordingStatusText = "记录异常"
                renderScreen()
            }
        }
    }

    private val welcomeRunnable = Runnable {
        if (screenState == ScreenState.WELCOME) {
            startInitialConnectionCheck()
        }
    }

    private val thinkingRunnable = object : Runnable {
        override fun run() {
            if (!::leftPanel.isInitialized || screenState !in setOf(
                    ScreenState.CONNECTION_CHECK,
                    ScreenState.CAPTURE_COUNTDOWN,
                    ScreenState.DEMO_SELECT,
                    ScreenState.VOICE_LISTENING,
                    ScreenState.QA_RECORDING,
                    ScreenState.RUNNING,
                )
            ) {
                return
            }

            val text = if (activeTaskTitle == "拍照") "正在拍照..." else when (thinkingFrame % 4) {
                0 -> "思考中."
                1 -> "思考中.."
                else -> "思考中..."
            }
            panels.forEach { it.thinkingText.text = text }
            thinkingFrame += 1
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingCameraPermissionAction
        pendingCameraPermissionAction = CameraPermissionAction.NONE
        if (!granted) {
            if (action == CameraPermissionAction.START_RECORDING) {
                recordingRequested = false
                recordingVideo = false
                recordingStatusText = "未授权记录"
                renderScreen()
            } else {
                showResult("未授予相机权限", "权限不足")
            }
            return@registerForActivityResult
        }

        when (action) {
            CameraPermissionAction.START_RECORDING -> ensureRecordingPermissions()
            CameraPermissionAction.QUICK_PHOTO -> requestPhoto()
            CameraPermissionAction.CAPTURE -> captureViaCameraService()
            CameraPermissionAction.NONE -> Unit
        }
    }

    private val requestAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingAudioPermissionAction
        pendingAudioPermissionAction = AudioPermissionAction.NONE
        if (granted) {
            when (action) {
                AudioPermissionAction.START_AUDIO_RECORDING -> startAudioRecordingService()
                AudioPermissionAction.START_VIDEO_RECORDING -> startVideoRecordingService()
                AudioPermissionAction.QA -> startAudioQuestionRecording()
                AudioPermissionAction.VOICE_CONTROL -> startVoiceIntentLoop()
                AudioPermissionAction.NONE -> Unit
            }
        } else {
            if (action == AudioPermissionAction.START_AUDIO_RECORDING ||
                action == AudioPermissionAction.START_VIDEO_RECORDING
            ) {
                recordingRequested = false
                recordingVideo = false
                recordingStatusText = "未授权记录"
                renderScreen()
            } else {
                showResult("Microphone permission denied.", "Permission denied")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppUpdateActivity.onLaunch(this)) return
        if (BuildConfig.APP_MODE == "teacher") {
            startActivity(Intent(this, TeacherActivity::class.java))
            finish()
            return
        }
        android.util.Log.i("DeviceIdentity", "hardware_id=${DeviceIdentity.hardwareId(this)}")
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setContentView(R.layout.activity_main)

        mainRoot = findViewById(R.id.main)
        bindViews()
        recognitionIndicator = RecognitionIndicator(this)
        gestureDetector = GestureDetector(this, TempleGestureListener())
        renderScreen()
        mainHandler.postDelayed(welcomeRunnable, 300L)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
    }


    private fun bindViews() {
        leftPanel = bindPanel(findViewById(R.id.left_eye_panel))
        rightPanel = bindPanel(findViewById(R.id.right_eye_panel))
    }

    private fun bindPanel(root: View): EyePanel {
        return EyePanel(
            root = root,
            titleText = root.findViewById(R.id.title_text),
            subtitleText = root.findViewById(R.id.subtitle_text),
            optionsRow = root.findViewById(R.id.options_row),
            primaryButton = root.findViewById(R.id.primary_button),
            secondaryButton = root.findViewById(R.id.secondary_button),
            detectionOverlayContainer = root.findViewById(R.id.detection_overlay_container),
            detectionPreview = root.findViewById(R.id.detection_preview),
            detectionOverlay = root.findViewById(R.id.detection_overlay),
            demoVideoContainer = root.findViewById(R.id.demo_video_container),
            demoVideoView = root.findViewById(R.id.demo_video_view),
            progress = root.findViewById(R.id.progress),
            thinkingText = root.findViewById(R.id.thinking_text),
            statusText = root.findViewById(R.id.status_text),
            resultText = root.findViewById(R.id.result_text),
        )
    }

    private fun renderScreen() {
        when (screenState) {
            ScreenState.WELCOME -> renderWelcomeScreen()

            ScreenState.CONNECTION_CHECK -> renderProcessScreen(
                title = "连接电脑服务",
                subtitle = "正在连接",
                status = lastStatusText,
                result = lastResultText,
                running = true,
            )

            ScreenState.CONNECTION_FAILED -> renderChoiceScreen(
                title = "连接失败",
                subtitle = "电脑服务未连接",
                primary = "重试连接",
                secondary = "继续设置",
                status = "请先确认电脑服务已启动",
                result = lastResultText.ifBlank { "双击可退出，继续设置后仍可稍后重试。" },
            )

            ScreenState.CONSENT -> renderChoiceScreen(
                title = "化学实验识别",
                subtitle = "记录许可",
                primary = "允许记录",
                secondary = "暂不记录",
                status = "前后滑动选择，单击确认",
                result = "连接状态：$connectionStatusText\n记录会同时保存画面和声音。",
            )

            ScreenState.HOME -> renderChoiceScreen(
                title = "小北助手",
                subtitle = "选择检测类型",
                primary = "实验纠错",
                secondary = "安全检查",
                status = "前后滑动选择，单击确认",
                result = liveSummary(),
            )

            ScreenState.LIVE_MINIMAL -> renderLiveMinimalScreen()

            ScreenState.ACTION_MENU -> renderChoiceScreen(
                title = "实验助手",
                subtitle = "选择现场功能",
                primary = "装置检测",
                secondary = "语音问答",
                status = "前后滑动选择，单击确认",
                result = "8 秒无操作自动收起\n${liveSummary()}",
            )

            ScreenState.CAPTURE_COUNTDOWN -> renderProcessScreen(
                title = activeTaskTitle.ifBlank { "装置检测" },
                subtitle = "准备拍照",
                status = lastStatusText,
                result = lastResultText,
                running = true,
            )

            ScreenState.DEMO_SELECT -> renderProcessScreen(
                title = "演示指引",
                subtitle = "请选择视频",
                status = lastStatusText,
                result = lastResultText,
                running = false,
            )

            ScreenState.DEMO_PLAYING -> renderDemoPlayingScreen()

            ScreenState.VOICE_LISTENING -> renderProcessScreen(
                title = "Voice control",
                subtitle = "Listening",
                status = lastStatusText,
                result = lastResultText,
                running = true,
            )

            ScreenState.QA_RECORDING -> renderProcessScreen(
                title = "语音问答",
                subtitle = "正在录音",
                status = lastStatusText,
                result = lastResultText,
                running = true,
            )

            ScreenState.RUNNING -> renderProcessScreen(
                title = activeTaskTitle.ifBlank { selectedTitle() },
                subtitle = "正在处理",
                status = lastStatusText,
                result = lastResultText,
                running = true,
            )

            ScreenState.RESULT -> renderProcessScreen(
                title = activeTaskTitle.ifBlank { selectedTitle() },
                subtitle = "处理结果",
                status = lastStatusText,
                result = lastResultText,
                running = false,
            )
        }
    }

    private fun renderWelcomeScreen() {
        setTransparentChrome(true)
        panels.forEach { panel ->
            setPanelGravity(panel, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            panel.titleText.visibility = View.VISIBLE
            panel.subtitleText.visibility = View.VISIBLE
            panel.titleText.text = "小北助手"
            panel.titleText.textSize = 30f
            panel.subtitleText.text = "正在启动"
            panel.optionsRow.visibility = View.GONE
            panel.progress.visibility = View.VISIBLE
            panel.thinkingText.visibility = View.GONE
            panel.detectionOverlayContainer.visibility = View.GONE
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.clearBoxes()
            panel.demoVideoContainer.visibility = View.GONE
            panel.statusText.text = ""
            panel.resultText.text = ""
        }
    }

    private fun renderLiveMinimalScreen() {
        stopThinking()
        setTransparentChrome(true)
        panels.forEach { panel ->
            setPanelGravity(panel, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            panel.titleText.textSize = 18f
            panel.titleText.text = ""
            panel.titleText.visibility = View.GONE
            panel.subtitleText.text = ""
            panel.subtitleText.visibility = View.GONE
            panel.optionsRow.visibility = View.GONE
            panel.progress.visibility = View.GONE
            panel.thinkingText.visibility = View.GONE
            panel.detectionOverlayContainer.visibility = View.GONE
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.clearBoxes()
            val feedback = recordingService?.studentState == StudentRecordState.FEEDBACK_RECORDING
            panel.statusText.visibility = if (feedback) View.VISIBLE else View.GONE
            panel.statusText.text = if (feedback) "反馈收集中" else ""
            panel.resultText.text = ""
            panel.resultText.visibility = View.GONE
        }
    }

    private fun renderChoiceScreen(
        title: String,
        subtitle: String,
        primary: String,
        secondary: String,
        status: String,
        result: String,
    ) {
        stopThinking()
        setTransparentChrome(true)
        panels.forEach { panel ->
            setPanelGravity(panel, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            panel.titleText.visibility = View.VISIBLE
            panel.subtitleText.visibility = View.VISIBLE
            panel.titleText.textSize = 26f
            panel.titleText.text = title
            panel.subtitleText.text = subtitle
            panel.optionsRow.visibility = View.VISIBLE
            panel.primaryButton.text = primary
            panel.secondaryButton.text = secondary
            panel.primaryButton.isEnabled = true
            panel.secondaryButton.isEnabled = true
            panel.primaryButton.isSelected = focusIndex == 0
            panel.secondaryButton.isSelected = focusIndex == 1
            panel.primaryButton.alpha = if (focusIndex == 0) 1.0f else 0.62f
            panel.secondaryButton.alpha = if (focusIndex == 1) 1.0f else 0.62f
            panel.progress.visibility = View.GONE
            panel.thinkingText.visibility = View.GONE
            panel.detectionOverlayContainer.visibility = View.GONE
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.clearBoxes()
            panel.demoVideoContainer.visibility = View.GONE
            panel.statusText.text = status
            panel.resultText.visibility = View.VISIBLE
            panel.resultText.text = result
        }
    }

    private fun renderProcessScreen(
        title: String,
        subtitle: String,
        status: String,
        result: String,
        running: Boolean,
    ) {
        setTransparentChrome(true)
        panels.forEach { panel ->
            setPanelGravity(panel, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            panel.titleText.visibility = View.VISIBLE
            panel.subtitleText.visibility = View.VISIBLE
            panel.titleText.textSize = 26f
            panel.titleText.text = title
            panel.subtitleText.text = subtitle
            if (screenState == ScreenState.RESULT) panel.subtitleText.visibility = View.GONE
            panel.optionsRow.visibility = View.GONE
            panel.primaryButton.alpha = 1.0f
            panel.secondaryButton.alpha = 1.0f
            panel.demoVideoContainer.visibility = View.GONE
            val hasDetectionView = panel.detectionPreview.visibility == View.VISIBLE ||
                panel.detectionOverlay.visibility == View.VISIBLE
            panel.progress.visibility = if (running && !hasDetectionView) {
                View.VISIBLE
            } else {
                View.GONE
            }
            panel.thinkingText.visibility = if (running) View.VISIBLE else View.GONE
            panel.statusText.visibility = View.VISIBLE
            panel.statusText.text = if (screenState == ScreenState.RESULT) "$status · 滑动翻阅，双击返回" else status
            panel.resultText.visibility = View.VISIBLE
            panel.resultText.textSize = if (screenState == ScreenState.RESULT) 26f else 20f
            panel.resultText.text = result
        }
        if (running) {
            startThinking()
        } else {
            stopThinking()
        }
    }

    private fun setTransparentChrome(transparent: Boolean) {
        if (!::mainRoot.isInitialized) {
            return
        }
        mainRoot.setBackgroundColor(if (transparent) Color.TRANSPARENT else Color.rgb(32, 33, 36))
        panels.forEach { panel ->
            panel.root.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun setPanelGravity(panel: EyePanel, gravity: Int) {
        val content = (panel.root as? ScrollView)?.getChildAt(0) as? LinearLayout ?: return
        content.gravity = gravity
        val density = resources.displayMetrics.density
        content.setPadding((28 * density).toInt(), (28 * density).toInt(), (28 * density).toInt(), (24 * density).toInt())
    }

    private fun selectedTitle(): String {
        return when (selectedMode) {
            Mode.ASSISTANT -> "小北助手"
            Mode.SAFETY -> "安全检查"
            Mode.QA -> "语音问答"
            Mode.OVERLAY_TEST -> "投影测试"
            Mode.EXPERIMENT -> "实验纠错"
        }
    }

    private fun currentSelectionText(): String {
        val selection = when (selectedMode) {
            Mode.ASSISTANT -> "助手待命"
            Mode.SAFETY -> "当前模式：安全检查"
            Mode.QA -> "当前模式：语音问答"
            Mode.OVERLAY_TEST -> "当前模式：投影测试"
            Mode.EXPERIMENT -> "当前模式：实验纠错"
        }
        return "$selection\n${recordingSummary()}\n连接方式：$connectionLabel"
    }

    private fun liveSummary(): String {
        return "${currentSelectionText()}\n连接状态：$connectionStatusText"
    }

    private fun recordingSummary(): String {
        return "记录状态：$recordingStatusText"
    }

    private fun moveFocus(delta: Int) {
        if (screenState == ScreenState.RESULT) {
            mainHandler.removeCallbacks(resultReturnRunnable)
            panels.forEach { panel ->
                (panel.root as? ScrollView)?.smoothScrollBy(0, (panel.root.height * 0.6f * delta).toInt())
            }
            return
        }
        if (screenState == ScreenState.DEMO_SELECT) {
            focusIndex = (focusIndex + delta).coerceIn(0, demoVideos.lastIndex)
            updateDemoSelection()
            return
        }
        if (!screenState.hasChoices()) {
            return
        }
        focusIndex = if (delta >= 0) 1 - focusIndex else 1 - focusIndex
        renderScreen()
    }

    private fun activateFocusedChoice() {
        when (screenState) {
            ScreenState.WELCOME -> Unit

            ScreenState.CONNECTION_CHECK -> Unit

            ScreenState.CONNECTION_FAILED -> {
                if (focusIndex == 0) {
                    startInitialConnectionCheck()
                } else {
                    focusIndex = 0
                    voiceControlEnabled = voiceIntentSupported
                    if (voiceIntentSupported) {
                        enterStudentReady()
                    } else {
                        screenState = ScreenState.CONSENT
                        renderScreen()
                    }
                }
            }


            ScreenState.CONSENT -> {
                if (focusIndex == 0) {
                    recordingRequested = true
                    recordingStatusText = "正在申请记录权限"
                    enterSetup()
                    ensureRecordingPermissions()
                } else {
                    recordingRequested = false
                    recordingStatusText = "未记录"
                    enterSetup()
                }
            }

            ScreenState.HOME -> {
                val selectedIndex = focusIndex
                focusIndex = 0
                if (selectedIndex == 0) {
                    selectedMode = Mode.EXPERIMENT
                    enterLiveMinimal()
                } else {
                    selectedMode = Mode.SAFETY
                    enterLiveMinimal()
                    return
                }
                renderScreen()
            }




            ScreenState.DEMO_SELECT -> demoVideos.getOrNull(focusIndex)?.let { playDemoVideo(it) }

            ScreenState.LIVE_MINIMAL,
            ScreenState.ACTION_MENU,
            ScreenState.VOICE_LISTENING,
            ScreenState.QA_RECORDING,
            ScreenState.RESULT -> Unit

            ScreenState.CAPTURE_COUNTDOWN -> Unit

            ScreenState.DEMO_PLAYING -> Unit

            ScreenState.RUNNING -> Unit
        }
    }

    private fun enterSetup() {
        focusIndex = 0
        clearTaskOutput()
        screenState = ScreenState.HOME
        renderScreen()
    }

    private fun enterStudentReady() {
        selectedMode = Mode.ASSISTANT
        studentQuestionPending = false
        enterLiveMinimal()
        photoControls.ready()
        playPrompt("assistant_ready")
    }

    private fun setStudentTimer(timer: TimerRequest) {
        val alarms = getSystemService(android.app.AlarmManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
            photoControls.show("请允许精确闹钟，再说一次提醒")
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:$packageName"))) }
            return
        }
        val replacing = StudentTimer.isSet(this)
        val id = runCatching { StudentTimer.schedule(this, timer) }.getOrElse {
            photoControls.show("定时器设置失败，请重试"); return
        }
        playPrompt("timer_set")
        val label = if (replacing) "提醒已改为" else "已设提醒"
        showExperimentReminder("$label：${timer.durationText}后 ${timer.task}".trimEnd())
        if (timer.task.isNotBlank()) Thread {
            runCatching {
                val reply = postJson("$baseUrl/api/glasses/tts", JSONObject().put("text", timer.message))
                val audio = Base64.decode(reply.getString("audio_data_url").substringAfter(','), Base64.DEFAULT)
                val part = File(cacheDir, "timer-$id.part")
                try {
                    part.writeBytes(audio)
                    if (StudentTimer.current(this, id)) {
                        val file = StudentTimer.voiceFile(this, id)
                        part.renameTo(file)
                        if (!StudentTimer.current(this, id)) file.delete()
                    }
                } finally { part.delete() }
            }
        }.start()
    }

    private fun showExperimentReminder(message: String) {
        experimentReminderPopup?.dismiss()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val margin = (24 * resources.displayMetrics.density).toInt()
        repeat(2) {
            row.addView(TextView(this).apply {
                text = message
                textSize = 28f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(220, 20, 31, 45))
                setPadding(margin, margin, margin, margin)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(margin, 0, margin, 0)
                }
            })
        }
        val popup = PopupWindow(row, LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT, false).apply {
            isTouchable = false
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            showAtLocation(mainRoot, Gravity.CENTER, 0, 0)
        }
        experimentReminderPopup = popup
        mainHandler.postDelayed({ popup.dismiss() }, 6_000L)
    }

    private fun enterLiveMinimal() {
        mainHandler.removeCallbacks(actionMenuTimeoutRunnable)
        focusIndex = 0
        clearTaskOutput()
        voiceControlPausedUntilMs = 0L
        screenState = ScreenState.LIVE_MINIMAL
        renderScreen()
        mainHandler.post { startVoiceIntentLoop() }
        mainHandler.postDelayed({ startVoiceIntentLoop() }, 600L)
        mainHandler.postDelayed({ startVoiceIntentLoop() }, 1_500L)
    }

    private fun handleBackGesture() {
        operationToken += 1
        when (screenState) {
            ScreenState.WELCOME,
            ScreenState.CONNECTION_CHECK,
            ScreenState.CONNECTION_FAILED,
            ScreenState.CONSENT,
            ScreenState.HOME,
            ScreenState.LIVE_MINIMAL -> {
                stopRecordingService()
                finishAndRemoveTask()
            }
            ScreenState.ACTION_MENU -> {
                enterLiveMinimal()
            }
            ScreenState.CAPTURE_COUNTDOWN -> {
                enterLiveMinimal()
            }
            ScreenState.DEMO_SELECT -> {
                enterLiveMinimal()
            }
            ScreenState.DEMO_PLAYING -> {
                stopDemoPlayback()
                enterLiveMinimal()
            }
            ScreenState.VOICE_LISTENING -> {
                stopVoiceIntentRecording()
                enterLiveMinimal()
            }
            ScreenState.QA_RECORDING -> {
                stopAudioQuestionRecording()
                enterLiveMinimal()
            }
            ScreenState.RUNNING,
            ScreenState.RESULT -> {
                focusIndex = 0
                clearTaskOutput()
                enterLiveMinimal()
            }
        }
    }

    private fun ScreenState.hasChoices(): Boolean {
        return this == ScreenState.DEMO_SELECT ||
            this == ScreenState.CONNECTION_FAILED ||
            this == ScreenState.CONSENT ||
            this == ScreenState.HOME ||
            this == ScreenState.ACTION_MENU
    }

    private fun clearTaskOutput() {
        shownPreviewDataUrl = null
        activeTaskTitle = ""
        lastStatusText = "前后滑动选择，单击确认"
        lastResultText = ""
        panels.forEach { panel ->
            panel.detectionPreview.setImageDrawable(null)
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.clearBoxes()
            panel.detectionOverlayContainer.visibility = View.GONE
            panel.demoVideoView.stopPlayback()
            panel.demoVideoContainer.visibility = View.GONE
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (photoControls.touch(event)) return true
        if (screenState == ScreenState.DEMO_PLAYING) {
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) videoProgress.cancelDrag()
            if (event.actionMasked == MotionEvent.ACTION_UP && videoProgress.release()) {
                gestureDetector.onTouchEvent(event)
                return true
            }
        }
        if (::gestureDetector.isInitialized && gestureDetector.onTouchEvent(event)) {
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (AssistantAudio.handleVolumeKey(this, event)) return true
        if (event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_FORWARD -> {
                    if (screenState == ScreenState.DEMO_PLAYING) videoProgress.step(-1) else moveFocus(1)
                    return true
                }

                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_PAGE_UP -> {
                    if (screenState == ScreenState.DEMO_PLAYING) videoProgress.step(1) else moveFocus(-1)
                    return true
                }

                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_SPACE -> {
                    activateFocusedChoice()
                    return true
                }

                KeyEvent.KEYCODE_BACK -> {
                    handleBackGesture()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        handleBackGesture()
    }

    private inner class TempleGestureListener : GestureDetector.SimpleOnGestureListener() {
        private val swipeThreshold = 40
        private val velocityThreshold = 40

        override fun onDown(e: MotionEvent): Boolean = true

        override fun onLongPress(e: MotionEvent) {
            if (!recordingRequested && screenState in setOf(ScreenState.LIVE_MINIMAL, ScreenState.ACTION_MENU, ScreenState.RESULT)) {
                startActivity(Intent(this@MainActivity, AppUpdateActivity::class.java))
                finish()
            }
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            activateFocusedChoice()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            handleBackGesture()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (screenState != ScreenState.DEMO_PLAYING || e1 == null) return false
            val dx = e2.x - e1.x
            if (abs(dx) < 12 || abs(dx) < abs(e2.y - e1.y)) return false
            videoProgress.drag(dx, mainRoot.width / 2)
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float,
        ): Boolean {
            if (e1 == null || (!screenState.hasChoices() && screenState != ScreenState.RESULT)) {
                return false
            }

            val diffX = e2.x - e1.x
            val diffY = e2.y - e1.y
            val horizontal = abs(diffX) >= abs(diffY)
            if (horizontal && abs(diffX) > swipeThreshold && abs(velocityX) > velocityThreshold) {
                moveFocus(if (diffX < 0) 1 else -1)
                return true
            }

            if (!horizontal && abs(diffY) > swipeThreshold && abs(velocityY) > velocityThreshold) {
                moveFocus(if (diffY < 0) 1 else -1)
                return true
            }

            return false
        }
    }

    private fun startVoiceQuestionFlow() {
        stopVoiceIntentRecording()
        selectedMode = Mode.QA
        studentQuestionPending = true
        operationToken += 1
        screenState = ScreenState.QA_RECORDING
        lastStatusText = "请说出你的问题"
        lastResultText = ""
        renderScreen()
        playPrompt("qa_start") { startVoiceIntentLoop() }
    }

    private fun renderDemoPlayingScreen() {
        stopThinking()
        setTransparentChrome(true)
        panels.forEach { panel ->
            setPanelGravity(panel, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            panel.titleText.visibility = View.GONE
            panel.subtitleText.visibility = View.GONE
            panel.optionsRow.visibility = View.GONE
            panel.progress.visibility = View.GONE
            panel.thinkingText.visibility = View.GONE
            panel.detectionOverlayContainer.visibility = View.GONE
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.clearBoxes()
            panel.demoVideoContainer.visibility = View.VISIBLE
            val density = resources.displayMetrics.density
            (panel.demoVideoContainer.parent as View).setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
            panel.root.post {
                panel.demoVideoContainer.layoutParams = panel.demoVideoContainer.layoutParams.apply {
                    height = (panel.root.height - 64 * density).toInt().coerceAtLeast((120 * density).toInt())
                }
                panel.root.scrollTo(0, 0)
            }
            panel.statusText.visibility = View.VISIBLE
            panel.statusText.text = "右镜腿前后滑动调进度，双击退出"
            panel.resultText.visibility = View.GONE
        }
    }

    private fun startAudioQuestionRecording() {
        studentQuestionPending = true
        startVoiceIntentLoop()
    }

    private fun stopAudioQuestionRecording() {
        studentQuestionPending = false
    }

    private fun startVoiceIntentLoop() {
        if (!studentForeground || !voiceControlEnabled || !voiceIntentSupported ||
            (!screenState.allowsVoiceIntent() && !recordingRequested)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAudioPermissionAction = AudioPermissionAction.VOICE_CONTROL
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val wait = voiceControlPausedUntilMs - System.currentTimeMillis()
        if (assistantPlayer != null || wait > 0) {
            mainHandler.postDelayed({ startVoiceIntentLoop() }, maxOf(wait, 300L))
            return
        }
        studentCommandsEnabled = true
        if (recordingService == null) {
            ContextCompat.startForegroundService(this, Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_START_STUDENT_SESSION))
        }
        withRecordingService { service ->
            if (service.startStudentSession()) service.acceptStudentCommands = studentCommandsEnabled && studentForeground
        }
    }

    private fun stopVoiceIntentRecording() {
        if (::recognitionIndicator.isInitialized) recognitionIndicator.clear()
        studentCommandsEnabled = recordingRequested && studentForeground
        studentPendingUtterances.clear()
        recordingService?.acceptStudentCommands = studentCommandsEnabled && assistantPlayer == null
    }

    private fun acceptStudentUtterance(utterance: StudentUtterance) {
        if (!studentForeground || !studentCommandsEnabled || assistantPlayer != null ||
            (!screenState.allowsVoiceIntent() && !recordingRequested)) return
        if (studentRequestInFlight) {
            // Bound queued decisions while the microphone/archive keep running.
            if (studentPendingUtterances.size == 4) studentPendingUtterances.removeFirst()
            studentPendingUtterances.addLast(utterance)
            return
        }
        studentRequestInFlight = true
        val recognitionToken = recognitionIndicator.begin()
        val token = operationToken
        val context = voiceContextValue()
        val state = recordingService?.studentState?.name ?: "IDLE"
        val dialogue = if (System.currentTimeMillis() < studentDialogueUntil) studentRecentDialogue else ""
        val file = File(cacheDir, "student_intent_${System.nanoTime()}.pcm")
        Thread {
            try {
                file.writeBytes(utterance.pcm)
                val json = postMultipart("$baseUrl/api/glasses/voice/intent", mapOf(
                    "context" to context, "recording_state" to state, "recent_dialogue" to dialogue,
                    "demo_options" to demoOptionsForVoice(), "timeout_seconds" to "8",
                    "model" to "qwen3.5-omni-flash-realtime",
                ), "audio", file, "application/octet-stream")
                runOnUiIfCurrent(token) {
                    if (studentForeground && context == "student_idle" && context == voiceContextValue() &&
                        state == "IDLE" && recordingService?.studentState == StudentRecordState.IDLE) {
                        TimerRequest.parse(json.optString("transcript"))?.let {
                            setStudentTimer(it)
                            return@runOnUiIfCurrent
                        }
                    }
                    if (studentForeground && context == voiceContextValue() && state == (recordingService?.studentState?.name ?: "IDLE") &&
                        json.optString("intent", "no_action") !in setOf("no_action", "unclear", "unknown")) {
                        studentRecentDialogue = json.optString("transcript").take(700)
                        studentDialogueUntil = System.currentTimeMillis() + 10_000L
                        studentCommandSource = utterance
                        handleStudentIntent(json, context, passiveListenMode)
                        studentCommandSource = null
                    }
                }
            } catch (error: Exception) {
                android.util.Log.w("StudentVoice", "Intent request failed; continue listening", error)
            } finally {
                file.delete()
                mainHandler.post {
                    recognitionIndicator.end(recognitionToken)
                    studentRequestInFlight = false
                    if (token != operationToken) studentPendingUtterances.clear()
                    val pending = studentPendingUtterances.pollFirst()
                    if (pending != null) acceptStudentUtterance(pending)
                }
            }
        }.start()
    }


    private fun voiceContextValue(): String = when {
        studentQuestionPending -> "student_question"
        screenState == ScreenState.DEMO_SELECT -> "student_demo_select"
        screenState == ScreenState.DEMO_PLAYING -> "student_demo_playing"
        else -> "student_idle"
    }

    private fun demoOptionsForVoice(): String {
        if (demoVideos.isEmpty()) {
            return ""
        }
        return demoVideos.mapIndexed { index, video -> "${index + 1}. ${demoDisplayLabel(video)}" }.joinToString("\n")
    }

    private fun demoDisplayLabel(video: DemoVideo): String {
        return video.label.replace(Regex("^\\s*\\d+\\.\\s*"), "")
    }

    private fun isPassiveListenMode(mode: PassiveListenMode): Boolean {
        return mode != PassiveListenMode.NONE
    }

    private fun resumePassiveStopOnlyListening(mode: PassiveListenMode) {
        if (!isPassiveListenMode(mode)) {
            mainHandler.postDelayed({ startVoiceIntentLoop() }, 500L)
            return
        }
        passiveListenMode = mode
        startVoiceIntentLoop()
        when (mode) {
            PassiveListenMode.DEMO_STOP -> {
                if (activeDemoVideo != null) {
                    activeTaskTitle = "演示指引"
                    lastStatusText = "正在播放"
                    lastResultText = ""
                    screenState = ScreenState.DEMO_PLAYING
                    renderScreen()
                }
            }
            PassiveListenMode.DEMO_SELECT -> {
                screenState = ScreenState.DEMO_SELECT
                renderScreen()
            }
            PassiveListenMode.RECORD_STOP -> {
                focusIndex = 0
                clearTaskOutput()
                screenState = ScreenState.LIVE_MINIMAL
                renderScreen()
            }
            PassiveListenMode.NONE -> Unit
        }
        mainHandler.postDelayed({ startVoiceIntentLoop() }, 500L)
    }

    private fun finishPassiveVoiceControl(delayMs: Long = 800L) {
        mainHandler.postDelayed({ enterLiveMinimal() }, delayMs)
    }

    private fun handleStudentIntent(json: JSONObject, context: String, passiveMode: PassiveListenMode) {
        val intent = json.optString("intent", "no_action")
        if (intent in setOf("no_action", "unclear", "unknown")) return
        val state = recordingService?.studentState ?: StudentRecordState.IDLE
        if (state != StudentRecordState.IDLE) {
            val allowed = when (state) {
                StudentRecordState.FEEDBACK_RECORDING -> "stop_feedback"
                StudentRecordState.AUDIO_RECORDING, StudentRecordState.VIDEO_RECORDING -> "stop_recording"
                else -> "no_action"
            }
            if (intent != allowed && !(intent == "capture_photo" && state in setOf(StudentRecordState.AUDIO_RECORDING, StudentRecordState.VIDEO_RECORDING))) return
        }
        val slots = json.optJSONObject("slots")

        if (passiveMode == PassiveListenMode.DEMO_STOP) {
            if (intent == "stop_demo_video") {
                stopDemoPlayback(announce = true, returnToLive = true)
            } else {
                resumePassiveStopOnlyListening(passiveMode)
            }
            return
        }

        if (passiveMode == PassiveListenMode.DEMO_SELECT) {
            if (intent != "select_demo_video") {
                resumePassiveStopOnlyListening(passiveMode)
                return
            }
        }

        when (intent) {
            "start_feedback" -> startStudentRecord(video = false, feedback = true)
            "stop_feedback" -> stopRecordingService(announce = true, returnToLive = true)
            "start_audio_recording", "start_recording" -> {
                startVoiceIntentLoop()
                ensureAudioRecordingPermissions()
            }
            "start_video_recording" -> {
                startVoiceIntentLoop()
                ensureRecordingPermissions()
            }
            "stop_recording" -> {
                stopRecordingService(announce = true, returnToLive = true)
            }
            "capture_photo" -> requestPhoto()
            "safety_check" -> {
                selectedMode = Mode.SAFETY
                startCaptureCountdown()
            }
            "experiment_check" -> {
                selectedMode = Mode.EXPERIMENT
                startCaptureCountdown(checkRequest = slots?.optString("check_request", "").orEmpty()
                    .ifBlank { json.optString("transcript") })
            }
            "qa" -> {
                val question = json.optString("question").ifBlank { json.optString("transcript") }
                if (question.isNotBlank()) submitTextQuestion(question)
            }
            "demo_guide" -> {
                startDemoGuide(slots?.optString("video_query", "").orEmpty())
            }
            "select_demo_video" -> {
                val index = if (slots?.has("video_index") == true && !slots.isNull("video_index")) {
                    slots.optInt("video_index")
                } else {
                    null
                }
                val query = slots?.optString("video_query", "")?.ifBlank {
                    json.optString("transcript", "")
                } ?: json.optString("transcript", "")
                selectAndPlayDemoVideo(index, query)
            }
            "stop_demo_video" -> {
                stopDemoPlayback(announce = true, returnToLive = true)
            }
            else -> Unit
        }
    }

    private fun ScreenState.allowsVoiceIntent(): Boolean {
        return this == ScreenState.QA_RECORDING ||
            this == ScreenState.LIVE_MINIMAL ||
            this == ScreenState.DEMO_SELECT ||
            this == ScreenState.DEMO_PLAYING ||
            this == ScreenState.VOICE_LISTENING
    }

    private fun startDemoGuide(query: String = "", requestedIndex: Int? = null) {
        stopVoiceIntentRecording()
        demoVideos = emptyList()
        focusIndex = 0
        val token = startRunning("正在读取演示视频...", "")
        activeTaskTitle = "演示指引"
        Thread {
            try {
                val json = getJson("$baseUrl/api/glasses/demo/videos?q=${Uri.encode(query)}")
                val videosJson = json.optJSONArray("videos")
                val videos = mutableListOf<DemoVideo>()
                if (videosJson != null) {
                    for (i in 0 until videosJson.length()) {
                        val item = videosJson.optJSONObject(i) ?: continue
                        val id = item.optString("id", "")
                        val label = item.optString("label", "")
                        val streamUrl = if (item.isNull("stream_url")) "" else item.optString("stream_url", "")
                        if (id.isNotBlank() && label.isNotBlank()) {
                            videos += DemoVideo(id, label, if (streamUrl.isBlank()) "" else resolveUrl(streamUrl))
                        }
                    }
                }
                runOnUiIfCurrent(token) {
                    if (videos.isEmpty()) {
                        showResult("没有找到相关视频，或资料库暂时无法连接。", "演示指引")
                    } else {
                        demoVideos = videos
                        when {
                            requestedIndex != null -> selectAndPlayDemoVideo(requestedIndex, query)
                            videos.size == 1 -> playDemoVideo(videos.first())
                            else -> enterDemoSelect()
                        }
                    }
                }
            } catch (exc: Exception) {
                runOnUiIfCurrent(token) {
                    showResult(exc.message ?: "无法读取演示视频。", "演示指引失败")
                }
            }
        }.start()
    }

    private fun enterDemoSelect() {
        operationToken += 1
        passiveListenMode = PassiveListenMode.DEMO_SELECT
        startVoiceIntentLoop()  // 选择视频期间保持苏醒
        activeTaskTitle = "演示指引"
        screenState = ScreenState.DEMO_SELECT
        updateDemoSelection()
        playPrompt("demo_select") {
            if (screenState == ScreenState.DEMO_SELECT) {
                startVoiceIntentLoop()
            }
        }
    }

    private fun updateDemoSelection() {
        val start = focusIndex / demoPageSize * demoPageSize
        val end = minOf(start + demoPageSize, demoVideos.size)
        val pages = (demoVideos.size + demoPageSize - 1) / demoPageSize
        lastStatusText = "第 ${start / demoPageSize + 1}/$pages 页 · 共 ${demoVideos.size} 条\n滑动选择，单击播放，或说序号"
        lastResultText = (start until end).joinToString("\n\n") { index ->
            val video = demoVideos[index]
            val title = demoDisplayLabel(video).let { if (it.length > 44) it.take(44) + "…" else it }
            "${if (index == focusIndex) "▶" else "  "} ${index + 1}. $title${if (video.streamUrl.isBlank()) "（暂无视频文件）" else ""}"
        }
        renderScreen()
        panels.forEach { it.root.scrollTo(0, 0) }
    }

    private fun selectAndPlayDemoVideo(index: Int?, query: String) {
        if (demoVideos.isEmpty()) {
            startDemoGuide(query, index)
            return
        }
        if (index == null && isGenericDemoGuideRequest(query)) {
            enterDemoSelect()
            return
        }
        val video = when {
            index != null && index in demoVideos.indices -> demoVideos[index]
            else -> matchDemoVideoByText(query)
        }
        if (video == null) {
            screenState = ScreenState.DEMO_SELECT
            updateDemoSelection()
            passiveListenMode = PassiveListenMode.DEMO_SELECT
            startVoiceIntentLoop()
            mainHandler.postDelayed({ startVoiceIntentLoop() }, 500L)
            return
        }
        playDemoVideo(video)
    }

    private fun isGenericDemoGuideRequest(query: String): Boolean {
        val normalized = query.replace(" ", "")
        if (normalized.isBlank()) {
            return true
        }
        val wantsDemo = listOf("演示指引", "播放演示", "放演示", "演示视频", "看视频", "看演示").any {
            normalized.contains(it)
        }
        val hasSpecificVideo = parseDemoVideoIndex(normalized) != null ||
            listOf("操作流程", "操作视频", "原理", "小结").any { normalized.contains(it) }
        return wantsDemo && !hasSpecificVideo
    }

    private fun matchDemoVideoByText(query: String): DemoVideo? {
        val normalized = query.replace(" ", "")
        parseDemoVideoIndex(normalized)?.let { index ->
            if (index in demoVideos.indices) {
                return demoVideos[index]
            }
        }
        return demoVideos.firstOrNull { video ->
            val label = video.label.replace(" ", "")
            normalized.contains(label) ||
                label.contains(normalized) ||
                (normalized.contains("操作") && label.contains("操作")) ||
                (normalized.contains("流程") && label.contains("流程")) ||
                (normalized.contains("原理") && label.contains("原理")) ||
                (normalized.contains("小结") && label.contains("小结"))
        }
    }

    private fun parseDemoVideoIndex(text: String): Int? {
        Regex("(?:第)?([0-9]{1,2})(?:个|段|号|部|集|条)?").find(text)?.let { match ->
            val value = match.groupValues[1].toIntOrNull()
            if (value != null && value in 1..demoVideos.size) {
                return value - 1
            }
        }

        val numerals = listOf(
            "二十" to 20,
            "十九" to 19,
            "十八" to 18,
            "十七" to 17,
            "十六" to 16,
            "十五" to 15,
            "十四" to 14,
            "十三" to 13,
            "十二" to 12,
            "十一" to 11,
            "十" to 10,
            "九" to 9,
            "八" to 8,
            "七" to 7,
            "六" to 6,
            "五" to 5,
            "四" to 4,
            "三" to 3,
            "两" to 2,
            "二" to 2,
            "一" to 1,
        )
        for ((word, value) in numerals) {
            if (
                text == word ||
                text.contains("第${word}") ||
                text.contains("${word}号") ||
                text.contains("${word}个") ||
                text.contains("${word}段") ||
                text.contains("${word}部")
            ) {
                return value - 1
            }
        }
        return null
    }

    private fun playDemoVideo(video: DemoVideo) {
        if (video.streamUrl.isBlank()) {
            showResult("找到“${demoDisplayLabel(video)}”的资料，暂时没有可播放的视频文件。", "演示指引")
            return
        }
        if (activeDemoVideo != null) releaseDemoPlayers()
        setVideoLoading(true)
        stopAssistantAudio()
        stopVoiceIntentRecording()
        passiveListenMode = PassiveListenMode.DEMO_STOP
        startVoiceIntentLoop()  // 视频播放期间保持苏醒
        val generation = ++playbackGeneration
        activeDemoVideo = video
        activeTaskTitle = "演示指引"
        lastStatusText = "视频加载中"
        lastResultText = ""
        screenState = ScreenState.DEMO_PLAYING
        renderScreen()

        mainHandler.removeCallbacks(playbackTimeout)
        mainHandler.postDelayed(playbackTimeout, 20_000L)
        val renderedEyes = mutableSetOf<Int>()
        playPrompt("demo_start")
        panels.forEachIndexed { index, panel ->
            panel.demoVideoView.setOnInfoListener { _, info, _ ->
                if (generation == playbackGeneration && info == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START &&
                    renderedEyes.add(index) && renderedEyes.size == panels.size) {
                    mainHandler.removeCallbacks(playbackTimeout)
                    setVideoLoading(false)
                    videoProgress.ready()
                    lastStatusText = "正在播放"
                }
                false
            }
            panel.demoVideoView.setOnPreparedListener { player ->
                if (generation != playbackGeneration || screenState != ScreenState.DEMO_PLAYING) return@setOnPreparedListener
                player.setOnSeekCompleteListener {
                    if (generation == playbackGeneration) videoProgress.onSeekComplete(index)
                }
                player.isLooping = false
                player.setVolume(if (index == 0) 1.0f else 0.0f, if (index == 0) 1.0f else 0.0f)
                panel.demoVideoView.start()
                if (index == 0) mainHandler.postDelayed({
                    if (generation == playbackGeneration) startVoiceIntentLoop()
                }, 800L)
            }
            panel.demoVideoView.setOnCompletionListener {
                if (generation == playbackGeneration && screenState == ScreenState.DEMO_PLAYING) {
                    stopDemoPlayback()
                    enterLiveMinimal()
                }
            }
            panel.demoVideoView.setOnErrorListener { _, _, _ ->
                if (generation == playbackGeneration && screenState == ScreenState.DEMO_PLAYING) {
                    releaseDemoPlayers()
                    showResult("视频暂时无法播放。", "演示指引失败")
                }
                true
            }
            panel.demoVideoView.setAudioAttributes(AssistantAudio.videoAttributes)
            panel.demoVideoView.setVideoURI(Uri.parse(video.streamUrl))
        }
    }

    private fun setVideoLoading(visible: Boolean) {
        panels.forEach { panel ->
            panel.demoVideoContainer.findViewById<View>(R.id.demo_loading_cover).visibility =
                if (visible) View.VISIBLE else View.GONE
        }
    }

    private fun stopDemoPlayback(
        announce: Boolean = false,
        returnToLive: Boolean = false,
    ) {
        releaseDemoPlayers()
        stopAssistantAudio()
        if (returnToLive) enterLiveMinimal()
        if (announce) playPrompt("demo_stop")
    }

    private fun releaseDemoPlayers() {
        playbackGeneration++
        operationToken++
        studentPendingUtterances.clear()
        activeDemoVideo = null
        passiveListenMode = PassiveListenMode.NONE
        mainHandler.removeCallbacks(playbackTimeout)
        videoProgress.clear()
        setVideoLoading(true)
        panels.forEach { panel ->
            panel.demoVideoView.apply {
                setOnPreparedListener(null)
                setOnInfoListener(null)
                setOnCompletionListener(null)
                setOnErrorListener(null)
                stopPlayback()
                setVideoURI(null)
            }
            panel.demoVideoContainer.visibility = View.GONE
        }
    }

    private fun playPrompt(name: String, onDone: (() -> Unit)? = null) {
        val resId = resources.getIdentifier(name, "raw", packageName)
        if (resId == 0) {
            onDone?.invoke()
            return
        }
        stopAssistantAudio()
        voiceControlPausedUntilMs = System.currentTimeMillis() + 2_500L
        val player = AssistantAudio.createPrompt(this, resId) ?: return
        player.setVolume(1.0f, 1.0f)
        recordingService?.acceptStudentCommands = false
        assistantPlayer = player
        player.setOnCompletionListener {
            stopAssistantAudio()
            if (onDone != null) {
                onDone.invoke()
            } else if (screenState == ScreenState.LIVE_MINIMAL) {
                startVoiceIntentLoop()
            }
        }
        player.setOnErrorListener { _, _, _ ->
            stopAssistantAudio()
            if (onDone != null) {
                onDone.invoke()
            } else if (screenState == ScreenState.LIVE_MINIMAL) {
                startVoiceIntentLoop()
            }
            true
        }
        player.start()
    }

    private fun playResultAudio(audioDataUrl: String?, fallbackText: String) {
        stopAssistantAudio()
        mainHandler.removeCallbacks(resultReturnRunnable)
        val estimatedMs = (fallbackText.length * 180L + 1600L).coerceIn(2500L, 18_000L)
        voiceControlPausedUntilMs = System.currentTimeMillis() + estimatedMs + 1_000L
        if (audioDataUrl.isNullOrBlank() || audioDataUrl == "null") {
            mainHandler.postDelayed(resultReturnRunnable, estimatedMs)
            return
        }
        try {
            val bytes = Base64.decode(audioDataUrl.substringAfter(",", ""), Base64.DEFAULT)
            val audioFile = File(cacheDir, "assistant_result_${System.currentTimeMillis()}.wav")
            audioFile.writeBytes(bytes)
            assistantAudioFile = audioFile
            val player = MediaPlayer().apply {
                setAudioAttributes(AssistantAudio.speechAttributes)
                setDataSource(audioFile.absolutePath)
                setOnPreparedListener { prepared ->
                    prepared.setVolume(1.0f, 1.0f)
                    prepared.start()
                }
                setOnCompletionListener {
                    mainHandler.removeCallbacks(resultReturnRunnable)
                    stopAssistantAudio()
                    voiceControlPausedUntilMs = 0L
                    if (screenState == ScreenState.RESULT) {
                        enterLiveMinimal()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    stopAssistantAudio()
                    voiceControlPausedUntilMs = 0L
                    mainHandler.postDelayed(resultReturnRunnable, 800L)
                    true
                }
            }
            recordingService?.acceptStudentCommands = false
            assistantPlayer = player
            mainHandler.postDelayed(resultReturnRunnable, estimatedMs + 1200L)
            player.prepareAsync()
        } catch (_: Exception) {
            mainHandler.postDelayed({
                voiceControlPausedUntilMs = 0L
                resultReturnRunnable.run()
            }, estimatedMs)
        }
    }

    private fun stopAssistantAudio() {
        assistantPlayer?.let { player ->
            try {
                player.stop()
            } catch (_: IllegalStateException) {
            }
            player.release()
        }
        assistantPlayer = null
        if (studentRecentDialogue.isNotBlank()) studentDialogueUntil = System.currentTimeMillis() + 10_000L
        if (studentForeground && studentCommandsEnabled) startVoiceIntentLoop()
        assistantAudioFile?.delete()
        assistantAudioFile = null
    }

    private fun ensureCameraPermission(action: CameraPermissionAction) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            when (action) {
                CameraPermissionAction.START_RECORDING -> ensureRecordingPermissions()
                CameraPermissionAction.QUICK_PHOTO -> requestPhoto()
                CameraPermissionAction.CAPTURE -> captureViaCameraService()
                CameraPermissionAction.NONE -> Unit
            }
        } else {
            pendingCameraPermissionAction = action
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun ensureAudioRecordingPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingAudioPermissionAction = AudioPermissionAction.START_AUDIO_RECORDING
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startAudioRecordingService()
    }

    private fun ensureRecordingPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingCameraPermissionAction = CameraPermissionAction.START_RECORDING
            requestCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingAudioPermissionAction = AudioPermissionAction.START_VIDEO_RECORDING
            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startVideoRecordingService()
    }

    private fun startAudioRecordingService() { startStudentRecord(false) }
    private fun startVideoRecordingService() { startStudentRecord(true) }

    private fun startStudentRecord(video: Boolean, feedback: Boolean = false) {
        if (recordingRequested || recordingService?.studentState?.let { it != StudentRecordState.IDLE } == true) return
        operationToken += 1
        passiveListenMode = PassiveListenMode.NONE
        recordingRequested = true
        recordingVideo = video
        recordingStatusText = if (feedback) "反馈准备中" else if (video) "录像准备中" else "录音准备中"
        screenState = ScreenState.LIVE_MINIMAL
        renderScreen()
        val source = if (feedback) null else studentCommandSource
        ContextCompat.startForegroundService(this, Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START_STUDENT_SESSION))
        withRecordingService { service ->
            val started = service.startStudentRecording(video, baseUrl, "unknown_experiment", source, feedback = feedback)
            if (!started) {
                recordingRequested = false
                recordingVideo = false
                recordingStatusText = "未开始记录"
            }
            startRecordingStatusSync()
            startVoiceIntentLoop()
            renderScreen()
        }
    }

    private fun stopRecordingService(announce: Boolean = false, returnToLive: Boolean = false) {
        val service = recordingService ?: return
        if (service.studentState in setOf(StudentRecordState.IDLE, StudentRecordState.STOPPING)) return
        val feedback = service.studentState == StudentRecordState.FEEDBACK_RECORDING
        val prompt = when {
            feedback -> "feedback_stop"
            service.studentState in setOf(StudentRecordState.STARTING_VIDEO, StudentRecordState.VIDEO_RECORDING) -> "student_video_stop"
            else -> "student_audio_stop"
        }
        if (feedback) feedbackResultId = service.feedbackRecordId
        operationToken += 1
        studentPendingUtterances.clear()
        passiveListenMode = PassiveListenMode.NONE
        service.stopStudentRecording {
            if (studentForeground) {
                if (returnToLive && feedback) {
                    activeTaskTitle = "意见反馈"
                    showResult("反馈已保存，等待上传", "反馈收集结束")
                } else if (returnToLive) enterLiveMinimal()
                if (announce) playPrompt(prompt) { startVoiceIntentLoop() }
            }
        }
    }

    private fun startRecordingStatusSync() {
        mainHandler.removeCallbacks(recordingStatusRunnable)
        mainHandler.post(recordingStatusRunnable)
    }

    private fun withRecordingService(action: (RecordingService) -> Unit) {
        val service = recordingService
        if (service != null && serviceBound) {
            action(service)
            return
        }
        pendingServiceActions += action
        if (serviceBindRequested) return
        serviceBindRequested = true
        bindService(
            Intent(this, RecordingService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
    }

    private fun startInitialConnectionCheck() {
        val token = operationToken + 1
        operationToken = token
        focusIndex = 0
        lastStatusText = "正在测试电脑服务连接..."
        lastResultText = "请稍候，默认使用 $connectionLabel"
        screenState = ScreenState.CONNECTION_CHECK
        renderScreen()
        Thread {
            try {
                val json = getJson("$baseUrl/api/glasses/health")
                val defaultModel = json.optString("default_model", "")
                val features = json.optJSONArray("features")
                qaAudioSupported = false
                voiceIntentSupported = false
                if (features != null) {
                    for (i in 0 until features.length()) {
                        val feature = features.optString(i)
                        if (feature == "qa_audio") {
                            qaAudioSupported = true
                        }
                        if (feature == "student_direct_control") {
                            voiceIntentSupported = true
                        }
                    }
                }
                if (!voiceIntentSupported) throw IOException("请先更新后端，再使用学生自然语音控制版本。")
                runOnUiIfCurrent(token) {
                    connectionStatusText = "连接正常"
                    lastStatusText = "连接正常"
                    lastResultText = "服务在线\n默认模型：$defaultModel"
                    focusIndex = 0
                    voiceControlEnabled = voiceIntentSupported
                    if (voiceIntentSupported) {
                        enterStudentReady()
                    } else {
                        screenState = ScreenState.CONSENT
                        renderScreen()
                    }
                }
            } catch (exc: Exception) {
                runOnUiIfCurrent(token) {
                    connectionStatusText = "连接失败"
                    lastStatusText = "电脑服务未连接"
                    lastResultText = exc.message ?: "连接失败"
                    focusIndex = 0
                    screenState = ScreenState.CONNECTION_FAILED
                    renderScreen()
                }
            }
        }.start()
    }

    private fun requestPhoto() {
        if (quickPhotoBusy) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingCameraPermissionAction = CameraPermissionAction.QUICK_PHOTO
            requestCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        quickPhotoBusy = true
        photoControls.show("正在拍照", 20_000L)
        var completed = false
        mainHandler.postDelayed({
            if (!completed) { completed = true; quickPhotoBusy = false; photoControls.show("拍照超时，请重试") }
        }, 20_000L)
        withRecordingService { service ->
            service.captureStillImage { file, error ->
                if (completed) { file?.delete(); return@captureStillImage }
                completed = true
                service.stopCaptureSessionIfIdle()
                if (file == null) {
                    quickPhotoBusy = false
                    photoControls.show("拍照失败，请重试")
                } else Thread {
                    try {
                        service.saveStudentPhoto(file, baseUrl, "unknown_experiment") {
                            mainHandler.post {
                                quickPhotoBusy = false
                                photoControls.show("拍照完成，正在上传")
                                playPrompt("photo_complete") { startVoiceIntentLoop() }
                            }
                        }
                    } catch (error: Exception) {
                        mainHandler.post { quickPhotoBusy = false; photoControls.show("照片保存失败，请重试") }
                    }
                }.start()
            }
        }
    }

    private fun startCaptureCountdown(photoOnly: Boolean = false, checkRequest: String = "") {
        mainHandler.removeCallbacks(actionMenuTimeoutRunnable)
        stopAssistantAudio()
        stopVoiceIntentRecording()
        pendingCheckRequest = checkRequest
        standalonePhotoRequested = photoOnly
        val token = operationToken + 1
        operationToken = token
        clearTaskOutput()
        activeTaskTitle = when {
            standalonePhotoRequested -> "拍照"
            selectedMode == Mode.OVERLAY_TEST -> "投影测试"
            else -> "装置检测"
        }
        lastStatusText = if (standalonePhotoRequested) {
            "请保持画面稳定"
        } else if (selectedMode == Mode.OVERLAY_TEST) {
            "请保持目标在视野中央"
        } else {
            "请保持装置在视野中央"
        }
        lastResultText = "即将自动拍照"
        screenState = ScreenState.CAPTURE_COUNTDOWN
        renderScreen()
        val promptName = when {
            standalonePhotoRequested -> "start_capture"
            selectedMode == Mode.SAFETY -> "start_safety"
            selectedMode == Mode.EXPERIMENT -> "start_experiment_check"
            else -> "start_capture"
        }
        if (photoOnly) {
            playPrompt(promptName)
            startCaptureFlow()
            return
        }
        playPrompt(promptName) {
            mainHandler.postDelayed({
                if (token == operationToken && screenState == ScreenState.CAPTURE_COUNTDOWN) {
                    startCaptureFlow()
                }
            }, captureCountdownMs)
        }
    }

    private fun startOverlayTestCountdown() {
        selectedMode = Mode.OVERLAY_TEST
        startCaptureCountdown()
    }

    private fun startCaptureFlow() {
        clearTaskOutput()
        activeTaskTitle = when {
            standalonePhotoRequested -> "拍照"
            selectedMode == Mode.OVERLAY_TEST -> "投影测试"
            else -> "装置检测"
        }
        val status = if (standalonePhotoRequested) {
            "正在拍照，请保持稳定"
        } else if (selectedMode == Mode.OVERLAY_TEST) {
            "正在检测投影框..."
        } else {
            "正在观察装置..."
        }
        startRunning(status, "")
        ensureCameraPermission(CameraPermissionAction.CAPTURE)
    }

    private fun captureViaCameraService() {
        val captureOnly = !recordingRequested
        val captureToken = operationToken
        if (captureOnly) {
            val intent = Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_START_CAPTURE_SESSION)
            ContextCompat.startForegroundService(this, intent)
        }
        withRecordingService { service ->
            if (captureOnly) {
                service.startCaptureSession()
            }
            runOnUiThread {
                lastStatusText = if (captureOnly) {
                    "正在准备相机，请保持稳定"
                } else {
                    "正在拍照，请保持稳定"
                }
                renderScreen()
            }
            captureWithService(service, captureOnly, captureToken)
        }
    }

    private fun captureWithService(
        service: RecordingService,
        captureOnly: Boolean,
        captureToken: Int,
    ) {
        var completed = false
        fun cleanupCaptureOnly() {
            if (!captureOnly) {
                return
            }
            service.stopCaptureSessionIfIdle()
        }

        mainHandler.postDelayed({
            if (!completed && captureToken == operationToken) {
                completed = true
                cleanupCaptureOnly()
                showResult("相机初始化或抓拍超时，请重试一次。", "拍照失败")
            }
        }, 20_000L)

        service.captureStillImage { file, error ->
            runOnUiThread {
                if (completed || captureToken != operationToken) {
                    if (captureOnly) {
                        cleanupCaptureOnly()
                    }
                    return@runOnUiThread
                }
                completed = true
                cleanupCaptureOnly()
                if (error != null || file == null) {
                    standalonePhotoRequested = false
                    showResult("无法抓取当前画面：${error?.message ?: "未知错误"}", "拍照失败")
                } else if (standalonePhotoRequested) {
                    standalonePhotoRequested = false
                    saveStandalonePhoto(file)
                } else if (selectedMode == Mode.OVERLAY_TEST) {
                    submitOverlayTest(file)
                } else {
                    submitImage(file)
                }
            }
        }
    }

    private fun saveStandalonePhoto(file: File) {
        val token = operationToken
        withRecordingService { service ->
            Thread {
                try {
                    service.saveStudentPhoto(file, baseUrl, "unknown_experiment") { id ->
                        runOnUiIfCurrent(token) {
                            photoResult = id to token
                            showResult("照片上传中", "拍照完成")
                            playPrompt("photo_complete") { startVoiceIntentLoop() }
                        }
                    }
                } catch (error: Exception) {
                    runOnUiIfCurrent(token) { showResult(error.message ?: "照片保存失败", "拍照失败") }
                }
            }.start()
        }
    }

    private fun submitTextQuestion(question: String) {
        studentQuestionPending = false
        activeTaskTitle = "语音问答"
        stopVoiceIntentRecording()
        val token = startRunning("正在回答你的问题...", question)
        Thread {
            try {
                val json = postJson("$baseUrl/api/glasses/qa", JSONObject().put("question", question))
                val answer = json.optString("answer", "")
                runOnUiIfCurrent(token) {
                    studentRecentDialogue = "用户：$question\n助手：${answer.take(700)}"
                    showResult(answer, "问答完成")
                }
            } catch (error: Exception) {
                runOnUiIfCurrent(token) { showResult(error.message ?: "问答失败", "问答失败") }
            }
        }.start()
    }

    private fun submitImage(file: File) {
        val token = startRunning("正在分析实验照片...", "")
        val checkRequest = pendingCheckRequest
        Thread {
            try {
                val fields = linkedMapOf(
                    "mode" to selectedModeValue(),
                    "check_request" to checkRequest,
                )
                val json = postMultipart(
                    "$baseUrl/api/glasses/jobs",
                    fields,
                    "image",
                    file,
                )
                if (!file.delete()) {
                    android.util.Log.w("ChemCapture", "Submitted but could not delete ${file.name}")
                }
                pollJob(resolveUrl(json.getString("poll_url")), token)
            } catch (exc: Exception) {
                runOnUiIfCurrent(token) {
                    showResult(exc.message ?: "提交失败", "提交失败")
                }
            }
        }.start()
    }

    private fun submitOverlayTest(file: File) {
        val token = startRunning("正在计算叠加框...", "")
        Thread {
            try {
                val json = postMultipart(
                    "$baseUrl/api/glasses/overlay-test",
                    mapOf("experiment_type" to "other"),
                    "image",
                    file,
                )
                if (!file.delete()) {
                    android.util.Log.w("ChemOverlay", "Submitted but could not delete ${file.name}")
                }
                val boxes = json.optJSONArray("overlay_boxes")
                runOnUiIfCurrent(token) {
                    val overlayShown = showOverlayBoxes(boxes)
                    if (overlayShown) {
                        showResult("已显示透明叠加框。请保持头部稳定。", "投影测试完成")
                    } else {
                        showResult("未检测到可叠加框。请确认已用“其它测试标签”标注参考图。", "未检测到框")
                    }
                }
            } catch (exc: Exception) {
                runOnUiIfCurrent(token) {
                    showResult(exc.message ?: "投影测试失败", "投影测试失败")
                }
            }
        }.start()
    }

    private fun pollJob(url: String, token: Int) {
        val deadline = System.currentTimeMillis() + 180_000L
        while (System.currentTimeMillis() < deadline && token == operationToken) {
            try {
                val json = getJson(url)
                val status = json.optString("status", "")
                val stage = json.optString("stage", "")
                val message = json.optString("message", "")
                val previewDataUrl = json.optString("preview_data_url", "")
                val overlayBoxes = json.optJSONArray("overlay_boxes")

                runOnUiIfCurrent(token) {
                    val overlayShown = showOverlayBoxes(overlayBoxes)
                    if (!overlayShown && !shouldUseWorldOverlay() && previewDataUrl.isNotBlank() && previewDataUrl != "null") {
                        showPreview(previewDataUrl)
                    }
                    val hasPreview = panels.any {
                        it.detectionPreview.visibility == View.VISIBLE ||
                            it.detectionOverlay.visibility == View.VISIBLE
                    }
                    lastStatusText = fieldFriendlyStatus(stage, message, hasPreview, status)
                    renderScreen()
                }

                when (status) {
                    "succeeded" -> {
                        val result = json.optJSONObject("result")
                        val analysisText = result?.optString("analysis_text", "") ?: ""
                        val audioDataUrl = result?.optString("analysis_audio_data_url", "") ?: ""
                        runOnUiIfCurrent(token) {
                            showResult(analysisText.ifBlank { "Task done, empty result." }, "Analysis done", audioDataUrl)
                        }
                        return
                    }

                    "failed", "expired" -> {
                        val error = json.optString("error", "任务失败")
                        runOnUiIfCurrent(token) {
                            showResult(error, if (status == "expired") "任务已过期" else "任务失败")
                        }
                        return
                    }
                }
                Thread.sleep(1_000L)
            } catch (exc: Exception) {
                runOnUiIfCurrent(token) {
                    showResult(exc.message ?: "轮询失败", "轮询失败")
                }
                return
            }
        }

        runOnUiIfCurrent(token) {
            showResult("等待超过 180 秒，请重新拍照。", "任务超时")
        }
    }

    private fun fieldFriendlyStatus(
        stage: String,
        message: String,
        hasPreview: Boolean,
        status: String,
    ): String {
        if (hasPreview && status != "succeeded") {
            return "检测结果已返回，正在整理建议"
        }
        return when (stage) {
            "upload", "queued" -> "正在准备分析"
            "cv_detection" -> "正在观察装置"
            "retrieval" -> "正在核对实验要求"
            "vlm" -> "正在整理建议"
            "done" -> "分析完成"
            else -> if (message.isNotBlank()) "正在分析" else "正在观察装置"
        }
    }

    private fun startRunning(status: String, result: String): Int {
        operationToken += 1
        lastStatusText = status
        lastResultText = result
        screenState = ScreenState.RUNNING
        renderScreen()
        return operationToken
    }

    private fun showResult(result: String, status: String, audioDataUrl: String? = null) {
        lastResultText = result
        lastStatusText = status
        screenState = ScreenState.RESULT
        renderScreen()
        panels.forEach { it.root.scrollTo(0, 0) }
        playResultAudio(audioDataUrl, (status + ". " + result).take(180))
    }

    private fun selectedModeValue(): String {
        return when (selectedMode) {
            Mode.SAFETY -> "safety"
            Mode.OVERLAY_TEST -> "overlay_test"
            else -> "general_check"
        }
    }

    private fun shouldUseWorldOverlay(): Boolean {
        return selectedMode == Mode.OVERLAY_TEST
    }

    private fun resolveUrl(path: String): String {
        return if (path.startsWith("http://") || path.startsWith("https://")) {
            path
        } else {
            "$baseUrl$path"
        }
    }

    private fun startThinking() {
        thinkingFrame = 0
        panels.forEach { it.thinkingText.visibility = View.VISIBLE }
        mainHandler.removeCallbacks(thinkingRunnable)
        thinkingRunnable.run()
    }

    private fun stopThinking() {
        mainHandler.removeCallbacks(thinkingRunnable)
        panels.forEach { it.thinkingText.visibility = View.GONE }
    }

    private fun showPreview(dataUrl: String) {
        if (shownPreviewDataUrl == dataUrl) {
            return
        }
        try {
            val base64Text = dataUrl.substringAfter(",", "")
            if (base64Text.isBlank()) {
                return
            }
            val bytes = Base64.decode(base64Text, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            panels.forEach { panel ->
                panel.detectionOverlayContainer.visibility = View.VISIBLE
                panel.detectionOverlay.clearBoxes()
                panel.detectionPreview.setImageBitmap(bitmap)
                panel.detectionPreview.visibility = View.VISIBLE
                panel.progress.visibility = View.GONE
            }
            shownPreviewDataUrl = dataUrl
        } catch (_: IllegalArgumentException) {
            // Ignore malformed preview payloads; final text result can still arrive.
        }
    }

    private fun showOverlayBoxes(boxes: JSONArray?): Boolean {
        if (boxes == null || boxes.length() == 0) {
            return false
        }
        panels.forEach { panel ->
            panel.detectionOverlayContainer.visibility = View.VISIBLE
            panel.detectionPreview.setImageDrawable(null)
            panel.detectionPreview.visibility = View.GONE
            panel.detectionOverlay.setBoxes(boxes)
            panel.progress.visibility = View.GONE
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        if (::recognitionIndicator.isInitialized) recognitionIndicator.resume()
        if (BuildConfig.APP_MODE == "student") AssistantAudio.followSystem(this)
        studentForeground = true
        if (::leftPanel.isInitialized) startVoiceIntentLoop()
        if (::leftPanel.isInitialized) StudentTimer.onDue = { showExperimentReminder(it) }
    }

    override fun onPause() {
        if (::recognitionIndicator.isInitialized) recognitionIndicator.pause()
        photoControls.close()
        if (BuildConfig.APP_MODE == "student") AssistantAudio.stopFollowing()
        studentForeground = false
        if (screenState == ScreenState.DEMO_PLAYING) {
            stopDemoPlayback()
            screenState = ScreenState.LIVE_MINIMAL
            renderScreen()
        }
        StudentTimer.onDue = null
        experimentReminderPopup?.dismiss()
        operationToken += 1
        stopVoiceIntentRecording()
        super.onPause()
    }

    override fun onStop() {
        if (screenState == ScreenState.QA_RECORDING) {
            stopAudioQuestionRecording()
        }
        if (recordingRequested && !isChangingConfigurations) {
            stopRecordingService()
        }
        if (!isChangingConfigurations) recordingService?.stopStudentSession()
        super.onStop()
    }

    override fun onDestroy() {
        if (::recognitionIndicator.isInitialized) recognitionIndicator.close()
        StudentTimer.onDue = null
        experimentReminderPopup?.dismiss()
        mainHandler.removeCallbacks(welcomeRunnable)
        mainHandler.removeCallbacks(thinkingRunnable)
        mainHandler.removeCallbacks(recordingStatusRunnable)
        mainHandler.removeCallbacks(actionMenuTimeoutRunnable)
        mainHandler.removeCallbacks(resultReturnRunnable)
        stopAudioQuestionRecording()
        stopVoiceIntentRecording()
        stopAssistantAudio()
        if (isFinishing) {
            stopRecordingService()
            recordingService?.stopStudentSession()
        }
        recordingService?.onStudentUtterance = null
        recordingService?.onStudentState = null
        recordingService?.onStudentError = null
        recordingService?.onStudentPhotoUpload = null
        recordingService?.onFeedbackUpload = null
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
            recordingService = null
        }
        super.onDestroy()
    }

    private fun runOnUiIfCurrent(token: Int, block: () -> Unit) {
        mainHandler.post {
            if (token == operationToken) {
                block()
            }
        }
    }

    private fun getJson(urlText: String): JSONObject {
        val connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 20_000
        }
        return readJsonResponse(connection)
    }

    private fun postMultipart(
        urlText: String,
        fields: Map<String, String>,
        fileField: String,
        file: File,
        contentType: String = "image/jpeg",
    ): JSONObject {
        val boundary = "----RayNeoBoundary${System.currentTimeMillis()}"
        val connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        DataOutputStream(connection.outputStream).use { out ->
            fields.forEach { (name, value) ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                out.write(value.toByteArray(Charsets.UTF_8))
                out.writeBytes("\r\n")
            }

            out.writeBytes("--$boundary\r\n")
            out.writeBytes(
                "Content-Disposition: form-data; name=\"$fileField\"; filename=\"${file.name}\"\r\n",
            )
            out.writeBytes("Content-Type: $contentType\r\n\r\n")
            FileInputStream(file).use { input ->
                input.copyTo(out)
            }
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }

        return readJsonResponse(connection)
    }

    private fun postJson(urlText: String, payload: JSONObject): JSONObject {
        val connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 60_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        connection.outputStream.use { output ->
            output.write(payload.toString().toByteArray(Charsets.UTF_8))
        }
        return readJsonResponse(connection)
    }

    private fun readJsonResponse(connection: HttpURLConnection): JSONObject {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.use { readAll(it) }.orEmpty()
        connection.disconnect()
        if (code !in 200..299) {
            val lowerBody = body.trimStart().lowercase()
            val message = when {
                code == 404 && lowerBody.startsWith("<!doctype html") ->
                    "HTTP 404：电脑端服务没有这个接口。请重启新版 pipeline.web.app 服务。"
                lowerBody.startsWith("<!doctype html") || lowerBody.startsWith("<html") ->
                    "HTTP $code：电脑端返回了网页错误，请检查服务地址和后端版本。"
                body.isBlank() ->
                    "HTTP $code：电脑端没有返回错误详情。"
                else ->
                    "HTTP $code: $body"
            }
            throw IOException(message)
        }
        return JSONObject(body)
    }

    private fun readAll(input: InputStream): String {
        return BufferedReader(input.reader(Charsets.UTF_8)).use { it.readText() }
    }
}











