package com.mumaomeme.bilidanmaku.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.TransactionTooLargeException
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.mumaomeme.bilidanmaku.BiliDanmakuApp
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.ActiveSessionInfo
import com.mumaomeme.bilidanmaku.core.AppConfig
import com.mumaomeme.bilidanmaku.core.AssConvertResult
import com.mumaomeme.bilidanmaku.core.BatchFileEntry
import com.mumaomeme.bilidanmaku.core.BiliApiClient
import com.mumaomeme.bilidanmaku.core.ConfigStore
import com.mumaomeme.bilidanmaku.core.CutMode
import com.mumaomeme.bilidanmaku.core.CutResult
import com.mumaomeme.bilidanmaku.core.CutStatus
import com.mumaomeme.bilidanmaku.core.DanmakuDocument
import com.mumaomeme.bilidanmaku.core.DiagnosticLogRedactor
import com.mumaomeme.bilidanmaku.core.DiagnosticTapCounter
import com.mumaomeme.bilidanmaku.core.EngineSnapshot
import com.mumaomeme.bilidanmaku.core.FileBatchHelper
import com.mumaomeme.bilidanmaku.core.FileBatchKind
import com.mumaomeme.bilidanmaku.core.FileBatchState
import com.mumaomeme.bilidanmaku.core.HighlightMoment
import com.mumaomeme.bilidanmaku.core.OemKeepAliveGuide
import com.mumaomeme.bilidanmaku.core.OemKeepAliveProfile
import com.mumaomeme.bilidanmaku.core.QrGenerateResult
import com.mumaomeme.bilidanmaku.core.RecordedFileInfo
import com.mumaomeme.bilidanmaku.core.RecordedVideoInfo
import com.mumaomeme.bilidanmaku.core.RecorderEngine
import com.mumaomeme.bilidanmaku.core.RoomConfig
import com.mumaomeme.bilidanmaku.core.RoomLiveSnapshot
import com.mumaomeme.bilidanmaku.core.videoQualityName
import com.mumaomeme.bilidanmaku.service.LanConnectService
import com.mumaomeme.bilidanmaku.service.KeepAliveAlarmReceiver
import com.mumaomeme.bilidanmaku.service.RecorderForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private val appInstance: BiliDanmakuApp
        get() = application as BiliDanmakuApp

    private lateinit var uiPrefs: UiPreferences

    private var reportedKillRecovery = false
    private var lastLiveMap: Map<Int, RoomLiveSnapshot> = emptyMap()
    private var roomsRefreshSeq = 0L
    private var cookieVerifySeq = 0L
    private var filesRefreshSeq = 0L
    private var lastFilesRenderMs = 0L
    private var lastActiveSessionCount = -1
    private var lastRenderedActiveSummary = ""
    private var lastVideoFilesRevision = -1L
    private var lastXmlFilesRevision = -1L
    private var lastRenderedEngineRunning: Boolean? = null
    private var lastRenderedOsKilled: Boolean? = null
    private var pendingEngineAction: String? = null
    private val pendingManualRemuxPaths = LinkedHashSet<String>()
    private val activeStagingTimerBindings = mutableListOf<Triple<Int, Boolean, TextView>>()

    private enum class FileTabMode { DANMAKU, VIDEO }
    private enum class LogFilter { ALL, WARN, ERROR }
    private enum class CookieAuthState { ANONYMOUS, LOCAL_UNVERIFIED, VERIFIED, INVALID, NETWORK_ERROR }

    private var selectedNavId = R.id.nav_overview
    private var fileTabMode = FileTabMode.DANMAKU
    private var logFilter = LogFilter.ALL
    private var keepAliveExpanded = false
    private var manualCookieExpanded = false

    private val fileBatches get() = appInstance.fileBatches
    private var fileSelectionMode: Boolean
        get() = fileBatches.selectionMode
        set(value) { fileBatches.selectionMode = value }
    private val batchOperationRunning: Boolean
        get() = fileBatches.state.value.running ||
            appInstance.legacyStorageRequests.pending?.kind == LegacyStorageRequests.Kind.BATCH_EXPORT
    private val selectedFileItems get() = fileBatches.selectedFiles()
    private var lastVisibleSelectableEntries: List<BatchFileEntry> = emptyList()
    private var lastTotalRecordedFilesCount = 0
    private val renderedFileCardUpdaters = mutableListOf<() -> Unit>()

    private val fileSelectionBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (batchOperationRunning) {
                showSnackbar("正在批量处理，请稍候")
                return
            }
            exitFileSelectionMode()
        }
    }

    private var cookieAuthState = CookieAuthState.ANONYMOUS
    private var verifiedCookiesFingerprint = ""
    private var verifiedUname = ""
        set(value) {
            field = value
            (application as com.mumaomeme.bilidanmaku.BiliDanmakuApp).verifiedAccount =
                if (value.isBlank()) null else verifiedCookiesFingerprint to value
        }
    private var verifiedMid = 0L
    private var authStatusMsg = ""

    private var syncingUiControls = false
    private var activeSnackbar: Snackbar? = null
    private var latestLogs: List<String> = emptyList()
    private val versionTapCounter = DiagnosticTapCounter(requiredTaps = 5, resetWindowMs = 2_500L)
    private var versionTapToast: Toast? = null
    private var diagnosticLogsDialog: BottomSheetDialog? = null
    private var diagCrash: String? = null
    private var diagTvLogs: TextView? = null
    private var diagSvLogs: NestedScrollView? = null
    private var diagSwAutoScroll: MaterialSwitch? = null
    private var diagExportButtons: List<MaterialButton> = emptyList()
    private val confirmationDialogs = mutableSetOf<BottomSheetDialog>()
    private val oemProfile: OemKeepAliveProfile by lazy {
        OemKeepAliveGuide.detectProfile(Build.MANUFACTURER, Build.BRAND)
    }

    private var pendingPocketSave: List<File>? = null
    private val pocketPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val files = pendingPocketSave
        pendingPocketSave = null
        if (granted && files != null) savePocketFiles(files) else showSnackbar("未获得保存权限，可直接分享")
    }

    private fun savePocketFiles(files: List<File>) {
        if (needsLegacyStoragePermission()) {
            pendingPocketSave = files
            pocketPermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                runCatching { MediaExportHelper.savePocket(this@MainActivity, files) }
                    .getOrElse { "导出失败：${it.message}" }
            }
            android.widget.Toast.makeText(this@MainActivity, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private val legacyStorageLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = try {
            appInstance.legacyStorageRequests.consume()
        } catch (err: Exception) {
            showSnackbar("授权请求处理失败：${err.message}")
            null
        } ?: return@registerForActivityResult

        updateFileSelectionUi()
        if (!granted) {
            request.qr?.delete()
            request.assFile?.let {
                it.delete()
                it.parentFile?.delete()
            }
            showSnackbar("需要存储权限才能保存到系统目录")
            return@registerForActivityResult
        }
        when (request.kind) {
            LegacyStorageRequests.Kind.EXPORT -> request.entries.singleOrNull()?.let(appInstance::exportOneRecording)
            LegacyStorageRequests.Kind.BATCH_EXPORT -> startFileBatch(FileBatchKind.EXPORT, request.entries)
            LegacyStorageRequests.Kind.SAVE_QR -> appInstance.saveQrToGallery(stagedQr = request.qr)
            LegacyStorageRequests.Kind.EXPORT_ASS -> request.assFile?.let(appInstance::exportStagedAss)
        }
    }

    // QR login state
    private var qrGenerationSeq = 0L
    private var qrJob: Job? = null
    private var currentQrBitmap: Bitmap? = null

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshKeepAliveCard()
        if (granted) {
            showSnackbar("已允许常驻通知")
        } else {
            showSnackbar("未开启通知权限，后台状态可能不可见")
        }
    }

    // Root & Navigation Views
    private val accountSheet by lazy { SheetHelper.pocket(this, R.layout.sheet_account) }
    private val keepAliveSheet by lazy { SheetHelper.pocket(this, R.layout.sheet_keep_alive) }
    private val paramsSheet by lazy { SheetHelper.pocket(this, R.layout.sheet_record_params) }
    private var searchableFiles = emptyList<File>()
    private lateinit var btnConnect: MaterialButton
    private lateinit var btnParams: MaterialButton
    private lateinit var segReplay: MaterialButtonToggleGroup
    private lateinit var coordinatorRoot: View
    private lateinit var vTopStatusDot: View
    private lateinit var tabOverview: NestedScrollView
    private lateinit var tabFiles: LinearLayout
    private lateinit var tabSettings: NestedScrollView
    private lateinit var divBottomNav: View
    private lateinit var bottomNav: BottomNavigationView

    // Overview — Keep-Alive Views
    private lateinit var cardOsKilled: View
    private lateinit var tvOsKilledReason: TextView
    private lateinit var btnResumeAfterKill: MaterialButton
    private lateinit var cardKeepAliveReady: View
    private lateinit var btnKeepAliveToggle: View
    private lateinit var tvKeepAliveReadyTitle: TextView
    private lateinit var tvKeepAliveReadySub: TextView
    private lateinit var ivKeepAliveChevron: ImageView
    private lateinit var layoutKeepAliveReadyBody: View
    private lateinit var tvReadyStartupLabel: TextView
    private lateinit var tvReadyStartupDesc: TextView
    private lateinit var tvReadyStartupStatus: TextView
    private lateinit var btnKeepAliveResetOem: MaterialButton
    private lateinit var btnKeepAliveRecheck: MaterialButton
    private lateinit var btnKeepAliveOpenOemReady: MaterialButton

    private lateinit var cardKeepAliveWarn: View
    private lateinit var tvKeepAliveWarnTitle: TextView
    private lateinit var tvKeepAliveWarnSub: TextView
    private lateinit var rowStepStartup: View
    private lateinit var divStepStartup: View
    private lateinit var tvStepStartupBadge: TextView
    private lateinit var tvStepStartupTitle: TextView
    private lateinit var tvStepStartupSub: TextView
    private lateinit var btnOemStartup: MaterialButton
    private lateinit var tvStepBatteryBadge: TextView
    private lateinit var btnBatteryIgnore: MaterialButton
    private lateinit var tvStepNotifBadge: TextView
    private lateinit var tvStepNotifSub: TextView
    private lateinit var btnNotifPerm: MaterialButton
    private lateinit var cbHuaweiManualConfirmed: MaterialCheckBox

    // Overview — Hero Console Views
    private lateinit var vHeroDot: View
    private lateinit var tvHeroState: TextView
    private lateinit var tvHeroTimer: TextView
    private lateinit var tvCountDanmaku: TextView
    private lateinit var tvCountSc: TextView
    private lateinit var tvCountGift: TextView
    private lateinit var tvCountVideo: TextView
    private lateinit var tvCountVideoLabel: TextView
    private lateinit var swQuickDanmaku: MaterialSwitch
    private lateinit var swQuickVideo: MaterialSwitch
    private lateinit var layoutVideoFormatRow: View
    private lateinit var segQuickFormat: MaterialButtonToggleGroup
    private lateinit var btnQuickQuality: MaterialButton
    private lateinit var btnToggleEngine: MaterialButton
    private lateinit var btnRestartEngine: MaterialButton
    private lateinit var btnSplitNow: MaterialButton

    // Overview — Rooms Views
    private lateinit var tvRoomsCount: TextView
    private lateinit var btnRefreshRooms: MaterialButton
    private lateinit var btnAddRoom: MaterialButton
    private lateinit var roomsContainer: LinearLayout

    // Files Views
    private lateinit var tvStorageFree: TextView
    private lateinit var btnToggleFileSelect: MaterialButton
    private lateinit var segFileFilter: MaterialButtonToggleGroup
    private lateinit var btnFilterDanmaku: MaterialButton
    private lateinit var btnFilterVideo: MaterialButton
    private lateinit var cardFileBatchHeader: MaterialCardView
    private lateinit var tvBatchSelectSummary: TextView
    private lateinit var btnBatchSelectAll: MaterialButton
    private lateinit var filesContainer: LinearLayout
    private lateinit var layoutFileBatchBar: View
    private lateinit var pbBatchProgress: LinearProgressIndicator
    private lateinit var btnBatchExport: MaterialButton
    private lateinit var btnBatchShare: MaterialButton
    private lateinit var btnBatchDelete: MaterialButton

    // Account Views
    private lateinit var vAccountAvatarBg: View
    private lateinit var ivAccountAvatar: ImageView
    private lateinit var tvAccountTitle: TextView
    private lateinit var tvAccountBadge: TextView
    private lateinit var tvCookieStatus: TextView
    private lateinit var layoutAccountActions: View
    private lateinit var btnVerifyCookie: MaterialButton
    private lateinit var btnClearCookie: MaterialButton
    private lateinit var cardQrLogin: View
    private lateinit var layoutQrContainer: View
    private lateinit var ivQrCode: ImageView
    private lateinit var tvQrStatus: TextView
    private lateinit var btnStartQr: MaterialButton
    private lateinit var btnCancelQr: MaterialButton
    private lateinit var qrActionsRow: View
    private lateinit var btnSaveQrGallery: MaterialButton
    private lateinit var btnOpenBiliApp: MaterialButton
    private lateinit var btnToggleManualCookie: View
    private lateinit var ivManualCookieChevron: ImageView
    private lateinit var layoutManualCookieBody: View
    private lateinit var etManualCookie: TextInputEditText
    private lateinit var btnSaveManualCookie: MaterialButton

    // Settings Views
    private lateinit var swRecordSc: MaterialSwitch
    private lateinit var swRecordGifts: MaterialSwitch
    private lateinit var swRecordGuard: MaterialSwitch
    private lateinit var rowVideoQuality: View
    private lateinit var tvVideoQualityVal: TextView
    private lateinit var rowKeepFlv: View
    private lateinit var swKeepFlvAfterRemux: MaterialSwitch
    private lateinit var swVideoWifiOnly: MaterialSwitch
    private lateinit var etVideoSplitMb: TextInputEditText
    private lateinit var etVideoMinFreeMb: TextInputEditText
    private lateinit var etPollInterval: TextInputEditText
    private lateinit var etLiveCheckInterval: TextInputEditText
    private lateinit var swAutoStop: MaterialSwitch
    private lateinit var swWakeLockWait: MaterialSwitch
    private lateinit var rowKeepAliveCheck: View
    private lateinit var tvSettingsKeepAliveLabel: TextView
    private lateinit var tvSettingsKeepAliveVal: TextView
    private lateinit var segThemeMode: MaterialButtonToggleGroup
    private lateinit var tvSettingsVersion: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        uiPrefs = UiPreferences(this)
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            selectedNavId = savedInstanceState.getInt(STATE_NAV_ID, R.id.nav_overview)
            fileTabMode = if (savedInstanceState.getString(STATE_FILE_TAB) == FileTabMode.VIDEO.name) {
                FileTabMode.VIDEO
            } else {
                FileTabMode.DANMAKU
            }
            logFilter = runCatching {
                LogFilter.valueOf(savedInstanceState.getString(STATE_LOG_FILTER, LogFilter.ALL.name))
            }.getOrDefault(LogFilter.ALL)
            keepAliveExpanded = savedInstanceState.getBoolean(STATE_KA_EXPANDED, false)
            manualCookieExpanded = savedInstanceState.getBoolean(STATE_COOKIE_EXPANDED, false)
        }
        val store = appInstance.configStore
        val selectedKeys = savedInstanceState?.getStringArrayList(STATE_SELECTED_FILE_KEYS).orEmpty()
        fileBatches.restoreSelection(
            savedInstanceState?.getBoolean(STATE_FILE_SELECTION_MODE) == true,
            selectedKeys.mapNotNull { FileBatchHelper.entryForKey(it, store.videoDir, store.outputDir) },
        )
        appInstance.legacyStorageRequests.restore(
            savedInstanceState?.getString(STATE_STORAGE_REQUEST_ID),
            savedInstanceState?.getString(STATE_STORAGE_REQUEST_KIND),
        )
        onBackPressedDispatcher.addCallback(this, fileSelectionBackCallback)
        setContentView(R.layout.activity_main)
        bindViews()
        setupWindowInsets()
        setupListeners()
        tvSettingsVersion.text = "口袋切片机 " + OemKeepAliveGuide.formatSettingsVersionFooter(resolveAppVersionName())
        syncAllControlsFromConfig()
        applyRestoredNavigationState()
        renderRoomsList()
        refreshCookieSummary(verifyOnline = false)
        refreshKeepAliveCard()
        observeEngineState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_NAV_ID, selectedNavId)
        outState.putString(STATE_FILE_TAB, fileTabMode.name)
        outState.putString(STATE_LOG_FILTER, logFilter.name)
        outState.putBoolean(STATE_KA_EXPANDED, keepAliveExpanded)
        outState.putBoolean(STATE_COOKIE_EXPANDED, manualCookieExpanded)
        outState.putBoolean(STATE_FILE_SELECTION_MODE, fileSelectionMode)
        val keys = FileBatchHelper.savedSelectionKeys(
            selectedFileItems.values.asSequence().map { FileBatchHelper.selectionKey(it.name, it.isVideo) },
        )
        outState.putStringArrayList(STATE_SELECTED_FILE_KEYS, ArrayList(keys))
        appInstance.legacyStorageRequests.pending?.let {
            outState.putString(STATE_STORAGE_REQUEST_ID, it.id)
            outState.putString(STATE_STORAGE_REQUEST_KIND, it.kind.name)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshKeepAliveCard()
        refreshOsKillBanner()
        updateDirtyBanner(appInstance.engine.snapshot.value)
        refreshRoomsStatusAsync()
        if (selectedNavId == R.id.nav_files) refreshFilesList()
    }

    override fun onPause() {
        commitNumericSettingsIfChanged(showFeedback = false)
        super.onPause()
    }

    override fun onStop() {
        resetVersionTaps()
        super.onStop()
    }

    private fun resetVersionTaps() {
        versionTapCounter.reset()
        versionTapToast?.cancel()
        versionTapToast = null
    }

    override fun onDestroy() {
        listOf(accountSheet, keepAliveSheet, paramsSheet).forEach { it.dismiss() }
        confirmationDialogs.toList().forEach { it.dismiss() }
        confirmationDialogs.clear()
        qrGenerationSeq += 1L
        qrJob?.cancel()
        qrJob = null
        versionTapToast?.cancel()
        versionTapToast = null
        diagnosticLogsDialog?.dismiss()
        diagnosticLogsDialog = null
        diagTvLogs = null
        diagSvLogs = null
        diagSwAutoScroll = null
        diagExportButtons = emptyList()
        activeSnackbar?.dismiss()
        activeSnackbar = null
        super.onDestroy()
    }

    private fun setupWindowInsets() {
        val rootContainer = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = ime.bottom > sysBars.bottom
            val navVis = if (imeVisible) View.GONE else View.VISIBLE
            if (bottomNav.visibility != navVis) {
                bottomNav.visibility = navVis
                divBottomNav.visibility = navVis
            }
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, if (imeVisible) ime.bottom else 0)
            windowInsets
        }
        ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { view, windowInsets ->
            val bottom = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            windowInsets
        }
    }

    private fun bindViews() {
        btnConnect = findViewById(R.id.btnConnect)
        btnParams = findViewById(R.id.btnParams)
        segReplay = paramsSheet.child(R.id.segReplay)
        coordinatorRoot = findViewById(R.id.coordinatorRoot)
        vTopStatusDot = findViewById(R.id.vTopStatusDot)
        tabOverview = findViewById(R.id.tabOverview)
        tabFiles = findViewById(R.id.tabFiles)
        tabSettings = findViewById(R.id.tabSettings)
        divBottomNav = findViewById(R.id.divBottomNav)
        bottomNav = findViewById(R.id.bottomNav)

        cardOsKilled = findViewById(R.id.cardOsKilled)
        tvOsKilledReason = findViewById(R.id.tvOsKilledReason)
        btnResumeAfterKill = findViewById(R.id.btnResumeAfterKill)
        cardKeepAliveReady = keepAliveSheet.child(R.id.cardKeepAliveReady)
        btnKeepAliveToggle = keepAliveSheet.child(R.id.btnKeepAliveToggle)
        tvKeepAliveReadyTitle = keepAliveSheet.child(R.id.tvKeepAliveReadyTitle)
        tvKeepAliveReadySub = keepAliveSheet.child(R.id.tvKeepAliveReadySub)
        ivKeepAliveChevron = keepAliveSheet.child(R.id.ivKeepAliveChevron)
        layoutKeepAliveReadyBody = keepAliveSheet.child(R.id.layoutKeepAliveReadyBody)
        tvReadyStartupLabel = keepAliveSheet.child(R.id.tvReadyStartupLabel)
        tvReadyStartupDesc = keepAliveSheet.child(R.id.tvReadyStartupDesc)
        tvReadyStartupStatus = keepAliveSheet.child(R.id.tvReadyStartupStatus)
        btnKeepAliveResetOem = keepAliveSheet.child(R.id.btnKeepAliveResetOem)
        btnKeepAliveRecheck = keepAliveSheet.child(R.id.btnKeepAliveRecheck)
        btnKeepAliveOpenOemReady = keepAliveSheet.child(R.id.btnKeepAliveOpenOemReady)

        cardKeepAliveWarn = keepAliveSheet.child(R.id.cardKeepAliveWarn)
        tvKeepAliveWarnTitle = keepAliveSheet.child(R.id.tvKeepAliveWarnTitle)
        tvKeepAliveWarnSub = keepAliveSheet.child(R.id.tvKeepAliveWarnSub)
        rowStepStartup = keepAliveSheet.child(R.id.rowStepStartup)
        divStepStartup = keepAliveSheet.child(R.id.divStepStartup)
        tvStepStartupBadge = keepAliveSheet.child(R.id.tvStepStartupBadge)
        tvStepStartupTitle = keepAliveSheet.child(R.id.tvStepStartupTitle)
        tvStepStartupSub = keepAliveSheet.child(R.id.tvStepStartupSub)
        btnOemStartup = keepAliveSheet.child(R.id.btnOemStartup)
        tvStepBatteryBadge = keepAliveSheet.child(R.id.tvStepBatteryBadge)
        btnBatteryIgnore = keepAliveSheet.child(R.id.btnBatteryIgnore)
        tvStepNotifBadge = keepAliveSheet.child(R.id.tvStepNotifBadge)
        tvStepNotifSub = keepAliveSheet.child(R.id.tvStepNotifSub)
        btnNotifPerm = keepAliveSheet.child(R.id.btnNotifPerm)
        cbHuaweiManualConfirmed = keepAliveSheet.child(R.id.cbHuaweiManualConfirmed)

        vHeroDot = findViewById(R.id.vHeroDot)
        tvHeroState = findViewById(R.id.tvHeroState)
        tvHeroTimer = findViewById(R.id.tvHeroTimer)
        tvCountDanmaku = findViewById(R.id.tvCountDanmaku)
        tvCountSc = findViewById(R.id.tvCountSc)
        tvCountGift = findViewById(R.id.tvCountGift)
        tvCountVideo = findViewById(R.id.tvCountVideo)
        tvCountVideoLabel = findViewById(R.id.tvCountVideoLabel)
        swQuickDanmaku = paramsSheet.child(R.id.swQuickDanmaku)
        swQuickVideo = paramsSheet.child(R.id.swQuickVideo)
        layoutVideoFormatRow = paramsSheet.child(R.id.layoutVideoFormatRow)
        segQuickFormat = paramsSheet.child(R.id.segQuickFormat)
        btnQuickQuality = paramsSheet.child(R.id.btnQuickQuality)
        btnToggleEngine = findViewById(R.id.btnToggleEngine)
        btnRestartEngine = findViewById(R.id.btnRestartEngine)
        btnSplitNow = findViewById(R.id.btnSplitNow)

        tvRoomsCount = findViewById(R.id.tvRoomsCount)
        btnRefreshRooms = findViewById(R.id.btnRefreshRooms)
        btnAddRoom = findViewById(R.id.btnAddRoom)
        roomsContainer = findViewById(R.id.roomsContainer)

        tvStorageFree = findViewById(R.id.tvStorageFree)
        btnToggleFileSelect = findViewById(R.id.btnToggleFileSelect)
        segFileFilter = findViewById(R.id.segFileFilter)
        btnFilterDanmaku = findViewById(R.id.btnFilterDanmaku)
        btnFilterVideo = findViewById(R.id.btnFilterVideo)
        cardFileBatchHeader = findViewById(R.id.cardFileBatchHeader)
        tvBatchSelectSummary = findViewById(R.id.tvBatchSelectSummary)
        btnBatchSelectAll = findViewById(R.id.btnBatchSelectAll)
        filesContainer = findViewById(R.id.filesContainer)
        layoutFileBatchBar = findViewById(R.id.layoutFileBatchBar)
        pbBatchProgress = findViewById(R.id.pbBatchProgress)
        btnBatchExport = findViewById(R.id.btnBatchExport)
        btnBatchShare = findViewById(R.id.btnBatchShare)
        btnBatchDelete = findViewById(R.id.btnBatchDelete)

        vAccountAvatarBg = accountSheet.child(R.id.vAccountAvatarBg)
        ivAccountAvatar = accountSheet.child(R.id.ivAccountAvatar)
        tvAccountTitle = accountSheet.child(R.id.tvAccountTitle)
        tvAccountBadge = accountSheet.child(R.id.tvAccountBadge)
        tvCookieStatus = accountSheet.child(R.id.tvCookieStatus)
        layoutAccountActions = accountSheet.child(R.id.layoutAccountActions)
        btnVerifyCookie = accountSheet.child(R.id.btnVerifyCookie)
        btnClearCookie = accountSheet.child(R.id.btnClearCookie)
        cardQrLogin = accountSheet.child(R.id.cardQrLogin)
        layoutQrContainer = accountSheet.child(R.id.layoutQrContainer)
        ivQrCode = accountSheet.child(R.id.ivQrCode)
        tvQrStatus = accountSheet.child(R.id.tvQrStatus)
        btnStartQr = accountSheet.child(R.id.btnStartQr)
        btnCancelQr = accountSheet.child(R.id.btnCancelQr)
        qrActionsRow = accountSheet.child(R.id.qrActionsRow)
        btnSaveQrGallery = accountSheet.child(R.id.btnSaveQrGallery)
        btnOpenBiliApp = accountSheet.child(R.id.btnOpenBiliApp)
        btnToggleManualCookie = accountSheet.child(R.id.btnToggleManualCookie)
        ivManualCookieChevron = accountSheet.child(R.id.ivManualCookieChevron)
        layoutManualCookieBody = accountSheet.child(R.id.layoutManualCookieBody)
        etManualCookie = accountSheet.child(R.id.etManualCookie)
        btnSaveManualCookie = accountSheet.child(R.id.btnSaveManualCookie)

        swRecordSc = findViewById(R.id.swRecordSc)
        swRecordGifts = findViewById(R.id.swRecordGifts)
        swRecordGuard = findViewById(R.id.swRecordGuard)
        rowVideoQuality = findViewById(R.id.rowVideoQuality)
        tvVideoQualityVal = findViewById(R.id.tvVideoQualityVal)
        rowKeepFlv = findViewById(R.id.rowKeepFlv)
        swKeepFlvAfterRemux = findViewById(R.id.swKeepFlvAfterRemux)
        swVideoWifiOnly = findViewById(R.id.swVideoWifiOnly)
        etVideoSplitMb = findViewById(R.id.etVideoSplitMb)
        etVideoMinFreeMb = findViewById(R.id.etVideoMinFreeMb)
        etPollInterval = findViewById(R.id.etPollInterval)
        etLiveCheckInterval = findViewById(R.id.etLiveCheckInterval)
        swAutoStop = findViewById(R.id.swAutoStop)
        swWakeLockWait = findViewById(R.id.swWakeLockWait)
        rowKeepAliveCheck = findViewById(R.id.rowKeepAliveCheck)
        tvSettingsKeepAliveLabel = findViewById(R.id.tvSettingsKeepAliveLabel)
        tvSettingsKeepAliveVal = findViewById(R.id.tvSettingsKeepAliveVal)
        segThemeMode = findViewById(R.id.segThemeMode)
        tvSettingsVersion = findViewById(R.id.tvSettingsVersion)
    }

    private fun setupListeners() {
        btnConnect.setOnClickListener { HandoffDialogs(this).relay() }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener {
            if (LanConnectService.active) startService(Intent(this, LanConnectService::class.java).setAction(LanConnectService.STOP))
        }
        findViewById<View>(R.id.quickSearch).setOnClickListener {
            HandoffDialogs(this).search(searchableFiles, appInstance.emoteFetcher, ::savePocketFiles)
        }
        tvStorageFree.contentDescription = "可用空间，点击刷新素材"
        tvStorageFree.setOnClickListener { refreshFilesList() }
        btnParams.setOnClickListener {
            syncAllControlsFromConfig()
            paramsSheet.show()
        }
        findViewById<View>(R.id.rowAccount).setOnClickListener { openAccount() }
        paramsSheet.child<View>(R.id.btnUnlockQuality).setOnClickListener { openAccount() }
        accountSheet.setOnDismissListener {
            cancelQrLoginFlow()
            etManualCookie.text?.clear()
            manualCookieExpanded = false
            renderManualCookieExpansion()
        }
        findViewById<View>(R.id.keepAliveAlert).setOnClickListener { openKeepAlive() }
        bottomNav.setOnItemSelectedListener { item ->
            if (syncingUiControls) return@setOnItemSelectedListener true
            if (selectedNavId == R.id.nav_settings && item.itemId != R.id.nav_settings) {
                resetVersionTaps()
                commitNumericSettingsIfChanged(showFeedback = false)
            }
            if (selectedNavId == R.id.nav_files && item.itemId != R.id.nav_files) {
                dismissBatchSnackbar()
                if (fileSelectionMode && !batchOperationRunning) exitFileSelectionMode(refresh = false)
            }
            selectedNavId = item.itemId
            showSelectedNavTab(item.itemId)
            updateFileSelectionUi()
            if (item.itemId == R.id.nav_files) refreshFilesList()
            if (item.itemId == R.id.nav_settings && cookieAuthState == CookieAuthState.LOCAL_UNVERIFIED) refreshCookieSummary(true)
            true
        }

        btnToggleEngine.setOnClickListener {
            if (appInstance.engine.isRunning()) {
                pendingEngineAction = "stop"
                RecorderForegroundService.stop(this)
                showSnackbar("正在停止并保存…")
            } else {
                commitNumericSettingsIfChanged(showFeedback = false)
                ensureNotifPermissionIfNeeded()
                pendingEngineAction = "start"
                cardOsKilled.visibility = View.GONE
                reportedKillRecovery = false
                if (!requestRecorderStart()) return@setOnClickListener
                refreshKeepAliveCard()
                showSnackbar("正在启动后台监控…")
            }
        }

        btnResumeAfterKill.setOnClickListener {
            commitNumericSettingsIfChanged(showFeedback = false)
            ensureNotifPermissionIfNeeded()
            pendingEngineAction = "start"
            cardOsKilled.visibility = View.GONE
            reportedKillRecovery = false
            if (!requestRecorderStart()) return@setOnClickListener
            refreshKeepAliveCard()
            showSnackbar("正在恢复后台录制…")
        }

        val restartAction = View.OnClickListener { performEngineRestart() }
        findViewById<MaterialButton>(R.id.btnMarkNow).setOnClickListener {
            lifecycleScope.launch {
                android.widget.Toast.makeText(this@MainActivity, appInstance.engine.markNow(), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        segReplay.addOnButtonCheckedListener { _, checkedId, checked ->
            if (!checked || syncingUiControls) return@addOnButtonCheckedListener
            val minutes = when (checkedId) {
                R.id.btnReplay3 -> 3
                R.id.btnReplay5 -> 5
                else -> 0
            }
            updateConfigImmediate(showSaveFeedback = false) { copy(replayMinutes = minutes) }
        }
        findViewById<MaterialButton>(R.id.btnCapture).setOnClickListener {
            lifecycleScope.launch { showSnackbar(appInstance.engine.captureNow()) }
        }
        btnRestartEngine.setOnClickListener(restartAction)
        btnSplitNow.setOnClickListener { handleHeroSplitClick() }

        btnKeepAliveToggle.setOnClickListener {
            keepAliveExpanded = !keepAliveExpanded
            renderKeepAliveExpansion()
        }
        btnKeepAliveResetOem.setOnClickListener {
            uiPrefs.setOemStartupConfirmed(false)
            refreshKeepAliveCard(showFeedback = true)
            showSnackbar("已重置手动确认，请重新核对${oemProfile.brandDisplayName}系统设置并勾选")
        }
        btnKeepAliveRecheck.setOnClickListener {
            refreshKeepAliveCard(showFeedback = true)
        }
        btnKeepAliveOpenOemReady.setOnClickListener { openOemStartupManager() }
        btnOemStartup.setOnClickListener { openOemStartupManager() }
        btnBatteryIgnore.setOnClickListener { requestBatteryWhitelist() }
        btnNotifPerm.setOnClickListener { requestNotificationPermission() }
        cbHuaweiManualConfirmed.setOnCheckedChangeListener { _, checked ->
            if (syncingUiControls) return@setOnCheckedChangeListener
            uiPrefs.setOemStartupConfirmed(checked)
            refreshKeepAliveCard()
            if (checked) {
                showSnackbar(oemProfile.confirmSnackbarText)
            }
        }

        swQuickDanmaku.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate(showSaveFeedback = false) { copy(recordDanmaku = checked) }
        }
        swQuickVideo.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate(showSaveFeedback = false) { copy(recordVideo = checked) }
        }

        segQuickFormat.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || syncingUiControls) return@addOnButtonCheckedListener
            val fmt = if (checkedId == R.id.btnQuickFmtMp4) "mp4" else "flv"
            updateConfigImmediate(showSaveFeedback = false) { copy(videoOutputFormat = fmt) }
        }
        btnQuickQuality.setOnClickListener { showVideoQualitySheet() }

        btnRefreshRooms.setOnClickListener { refreshRoomsStatusAsync(showToast = true) }
        btnAddRoom.setOnClickListener { openAddRoomSheet() }

        btnToggleFileSelect.setOnClickListener {
            if (batchOperationRunning) return@setOnClickListener
            if (fileSelectionMode) {
                exitFileSelectionMode()
            } else {
                enterFileSelectionMode(initialEntry = null)
            }
        }
        btnBatchSelectAll.setOnClickListener {
            if (batchOperationRunning || lastVisibleSelectableEntries.isEmpty()) return@setOnClickListener
            fileBatches.updateSelection {
                FileBatchHelper.toggleTabSelection(lastVisibleSelectableEntries, it)
            }
            renderedFileCardUpdaters.forEach { it() }
            updateFileSelectionUi()
        }
        btnBatchExport.setOnClickListener {
            if (batchOperationRunning || selectedFileItems.isEmpty()) return@setOnClickListener
            batchExportFiles(selectedFileItems.values.toList())
        }
        btnBatchShare.setOnClickListener {
            if (batchOperationRunning || selectedFileItems.isEmpty()) return@setOnClickListener
            batchShareFiles(selectedFileItems.values.toList())
        }
        btnBatchDelete.setOnClickListener {
            if (batchOperationRunning || selectedFileItems.isEmpty()) return@setOnClickListener
            val targets = selectedFileItems.values.toList()
            val totalSize = formatFileSize(targets.sumOf { it.sizeBytes.coerceAtLeast(0L) })
            showConfirmSheet(
                title = "删除选中的 ${targets.size} 个文件？",
                message = "共 $totalSize，删除后无法恢复。",
                confirmText = "删除",
                destructive = true,
            ) {
                batchDeleteFiles(targets)
            }
        }

        segFileFilter.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || syncingUiControls) return@addOnButtonCheckedListener
            val nextMode = if (checkedId == R.id.btnFilterVideo) FileTabMode.VIDEO else FileTabMode.DANMAKU
            if (fileTabMode != nextMode) {
                fileTabMode = nextMode
                invalidateVisibleFileEntries()
                refreshFilesList()
            }
        }

        btnVerifyCookie.setOnClickListener { refreshCookieSummary(verifyOnline = true) }
        btnClearCookie.setOnClickListener {
            showConfirmSheet(
                title = "退出登录？",
                message = "清除本地 Cookie 后将切回匿名模式（视频清晰度通常受限为超清 250）。",
                confirmText = "退出登录",
                destructive = true,
            ) {
                cancelQrLoginFlow()
                cookieVerifySeq += 1L
                appInstance.configStore.clearCookies()
                verifiedCookiesFingerprint = ""
                verifiedUname = ""
                verifiedMid = 0L
                authStatusMsg = ""
                cookieAuthState = CookieAuthState.ANONYMOUS
                updateDirtyBanner(appInstance.engine.snapshot.value)
                refreshCookieSummary(verifyOnline = false)
                showSnackbar("已退出登录，切回匿名模式")
            }
        }
        btnStartQr.setOnClickListener { startQrLoginFlow() }
        btnCancelQr.setOnClickListener { cancelQrLoginFlow() }
        btnSaveQrGallery.setOnClickListener { saveCurrentQrToGallery() }
        btnOpenBiliApp.setOnClickListener { openBilibiliApp() }
        btnToggleManualCookie.setOnClickListener {
            manualCookieExpanded = !manualCookieExpanded
            renderManualCookieExpansion()
        }
        btnSaveManualCookie.setOnClickListener { saveManualCookie() }

        swRecordSc.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate { copy(recordSc = checked) }
        }
        swRecordGifts.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate { copy(recordGifts = checked) }
        }
        swRecordGuard.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate { copy(recordGuardAsGift = checked) }
        }
        rowVideoQuality.setOnClickListener { showVideoQualitySheet() }
        swKeepFlvAfterRemux.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate { copy(videoKeepFlvAfterRemux = checked) }
        }
        swVideoWifiOnly.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate(refreshServiceLocks = true) { copy(videoWifiOnly = checked) }
        }
        swAutoStop.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate { copy(autoStopAfterLive = checked) }
        }
        swWakeLockWait.setOnCheckedChangeListener { _, checked ->
            if (!syncingUiControls) updateConfigImmediate(refreshServiceLocks = true) { copy(wakeLockWhileWaiting = checked) }
        }

        bindNumericCommit(etVideoSplitMb)
        bindNumericCommit(etVideoMinFreeMb)
        bindNumericCommit(etPollInterval)
        bindNumericCommit(etLiveCheckInterval)

        rowKeepAliveCheck.setOnClickListener { openKeepAlive() }

        segThemeMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || syncingUiControls) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnThemeLight -> UiPreferences.ThemeMode.LIGHT
                R.id.btnThemeDark -> UiPreferences.ThemeMode.DARK
                else -> UiPreferences.ThemeMode.SYSTEM
            }
            if (mode != uiPrefs.getThemeMode()) {
                uiPrefs.setThemeMode(mode)
            }
        }

        tvSettingsVersion.setOnClickListener {
            val result = versionTapCounter.registerTap(SystemClock.elapsedRealtime())
            when {
                result.unlocked -> {
                    versionTapToast?.cancel()
                    versionTapToast = null
                    showDiagnosticLogsSheet()
                }
                result.remainingTaps in 1..2 -> {
                    versionTapToast?.cancel()
                    versionTapToast = Toast.makeText(
                        this,
                        "再点击 ${result.remainingTaps} 次打开诊断日志",
                        Toast.LENGTH_SHORT
                    ).also { it.show() }
                }
            }
        }
    }

    private fun requestRecorderStart(restart: Boolean = false): Boolean = try {
        if (restart) RecorderForegroundService.restart(this) else RecorderForegroundService.start(this)
        true
    } catch (e: RuntimeException) {
        pendingEngineAction = null
        appInstance.logger.error("UI", "无法启动前台录制", e)
        showSnackbar("系统未允许启动录制，请保持应用在前台重试")
        false
    }

    private fun performEngineRestart() {
        commitNumericSettingsIfChanged(showFeedback = false)
        pendingEngineAction = "restart"
        if (!requestRecorderStart(restart = true)) return
        showSnackbar("正在重启后台录制…")
    }

    private fun bindNumericCommit(field: TextInputEditText) {
        field.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitNumericSettingsIfChanged(showFeedback = true)
                v.clearFocus()
                false
            } else {
                false
            }
        }
        field.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !syncingUiControls) {
                commitNumericSettingsIfChanged(showFeedback = true)
            }
        }
    }

    private fun applyRestoredNavigationState() {
        syncingUiControls = true
        if (bottomNav.menu.findItem(selectedNavId) == null) selectedNavId = R.id.nav_overview
        bottomNav.selectedItemId = selectedNavId
        showSelectedNavTab(selectedNavId)
        segFileFilter.check(if (fileTabMode == FileTabMode.VIDEO) R.id.btnFilterVideo else R.id.btnFilterDanmaku)
        renderKeepAliveExpansion()
        renderManualCookieExpansion()
        updateFileSelectionUi()
        syncingUiControls = false
    }

    private fun showSelectedNavTab(itemId: Int) {
        tabOverview.visibility = if (itemId == R.id.nav_overview) View.VISIBLE else View.GONE
        tabFiles.visibility = if (itemId == R.id.nav_files) View.VISIBLE else View.GONE
        tabSettings.visibility = if (itemId == R.id.nav_settings) View.VISIBLE else View.GONE
    }

    private fun openAccount() {
        accountSheet.show()
    }

    private fun openKeepAlive() {
        keepAliveExpanded = true
        refreshKeepAliveCard()
        keepAliveSheet.show()
    }

    private fun renderConnection(status: String) {
        val connected = status.startsWith("已连接")
        val fg = getColor(if (connected) R.color.status_live else R.color.color_on_primary_container)
        btnConnect.backgroundTintList = ColorStateList.valueOf(getColor(
            if (connected) R.color.status_live_bg else R.color.color_primary_container))
        btnConnect.iconTint = ColorStateList.valueOf(fg)
        btnConnect.setTextColor(fg)
        btnConnect.text = if (connected) "已连" else "连电脑"
        findViewById<View>(R.id.sharingBar).isVisible = connected
        findViewById<TextView>(R.id.tvSharing).text = "已连 ${status.substringAfter("· ")} · 共享中"
    }

    private fun renderKeepAliveExpansion() {
        layoutKeepAliveReadyBody.visibility = if (keepAliveExpanded) View.VISIBLE else View.GONE
        ivKeepAliveChevron.animate().rotation(if (keepAliveExpanded) 180f else 0f).setDuration(180L).start()
    }

    private fun renderManualCookieExpansion() {
        layoutManualCookieBody.visibility = if (manualCookieExpanded) View.VISIBLE else View.GONE
        ivManualCookieChevron.animate().rotation(if (manualCookieExpanded) 180f else 0f).setDuration(180L).start()
    }

    private fun observeEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { LanConnectService.status.collect(::renderConnection) }
                launch {
                    fileBatches.state.collect(::renderFileBatch)
                }
                launch {
                    appInstance.recordingFileNotices.collect { showSnackbar(it) }
                }
                launch {
                    appInstance.engine.snapshot.collect { snap ->
                        renderEngineSnapshot(snap)
                    }
                }
                launch {
                    appInstance.logger.recentLogs.collect { lines ->
                        latestLogs = lines
                        renderDiagnosticLogsContent(lines)
                    }
                }
                launch {
                    while (isActive) {
                        val snap = appInstance.engine.snapshot.value
                        if (snap.running && snap.activeSessions.isNotEmpty()) {
                            updateLiveTimers(snap)
                        }
                        delay(1000L)
                    }
                }
            }
        }
    }

    private fun pickPrimarySession(snap: EngineSnapshot): ActiveSessionInfo? {
        return snap.activeSessions.firstOrNull {
            it.videoRecording || (it.danmakuEnabled && it.connected)
        } ?: snap.activeSessions.firstOrNull()
    }

    private fun isActuallyRecording(snap: EngineSnapshot): Boolean {
        return snap.running && (snap.isRecordingDanmakuAny || snap.isRecordingVideoAny)
    }

    private fun computeSessionElapsedSeconds(session: ActiveSessionInfo?, fallbackStartMs: Long?): Long {
        val now = System.currentTimeMillis()
        val baseMs = session?.liveStartTimeMs?.takeIf {
            it > 0L && !session.liveStartProvisional && it <= now
        } ?: fallbackStartMs?.takeIf { it > 0L && it <= now } ?: now
        return max(0L, (now - baseMs) / 1000L)
    }

    private fun updateLiveTimers(snap: EngineSnapshot) {
        if (isActuallyRecording(snap)) {
            val primary = pickPrimarySession(snap)
            if (primary != null) {
                val formatted = formatElapsedHms(computeSessionElapsedSeconds(primary, snap.startedAtMs))
                tvHeroTimer.text = formatted
            }
        }
        if (tabFiles.visibility == View.VISIBLE && activeStagingTimerBindings.isNotEmpty()) {
            val sessionByRoom = snap.activeSessions.associateBy { it.roomId }
            for ((roomId, isVideoCard, tvRight) in activeStagingTimerBindings) {
                val s = sessionByRoom[roomId] ?: continue
                val elapsedStr = formatElapsedHms(computeSessionElapsedSeconds(s, snap.startedAtMs))
                tvRight.text = if (isVideoCard) {
                    listOfNotNull(
                        elapsedStr,
                        formatBitrate(s.videoBitrateKbps).takeIf { s.videoRecording && s.videoBitrateKbps > 0 },
                    ).joinToString(" · ")
                } else {
                    "$elapsedStr · 实时缓存"
                }
            }
        }
    }

    private fun isConfigDirty(snap: EngineSnapshot): Boolean {
        if (!snap.running) return false
        val activeCfg = snap.activeConfig ?: return false
        val currentCfg = appInstance.configStore.loadConfig()
        if (currentCfg != activeCfg) return true
        val activeFp = snap.activeCookiesFingerprint ?: return false
        val currentFp = RecorderEngine.cookiesFingerprint(appInstance.configStore.loadCookies())
        return currentFp != activeFp
    }

    private var dirtyBannerInputs: Triple<Boolean, AppConfig?, String?>? = null

    private fun updateDirtyBanner(snap: EngineSnapshot, force: Boolean = true) {
        val inputs = Triple(snap.running, snap.activeConfig, snap.activeCookiesFingerprint)
        if (!force && dirtyBannerInputs == inputs) return
        dirtyBannerInputs = inputs
        val dirty = isConfigDirty(snap)
        btnParams.maxWidth = if (dirty) ((resources.configuration.screenWidthDp - 158).coerceAtLeast(110) *
            resources.displayMetrics.density).toInt() else Int.MAX_VALUE
        btnRestartEngine.isVisible = dirty
        findViewById<View>(R.id.dirtyDot).isVisible = dirty
    }

    private fun renderEngineSnapshot(snap: EngineSnapshot) {
        updateDirtyBanner(snap, force = false)

        val prevRunning = lastRenderedEngineRunning
        if (prevRunning != null && prevRunning != snap.running) {
            when (pendingEngineAction) {
                "start" -> if (snap.running) {
                    pendingEngineAction = null
                    showSnackbar("后台监控已启动 · 锁屏后持续运行")
                }
                "stop" -> if (!snap.running) {
                    pendingEngineAction = null
                    showSnackbar("已保存到「素材」")
                }
                "restart" -> if (snap.running) {
                    pendingEngineAction = null
                    showSnackbar("后台录制已重启并应用新配置")
                }
            }
        } else if (pendingEngineAction != null && !snap.running && snap.statusText.contains("没有直播间")) {
            pendingEngineAction = null
            showSnackbar(snap.statusText)
        }

        val recordingNow = isActuallyRecording(snap)
        val pendingSession = snap.running && snap.activeSessions.isNotEmpty() && !recordingNow
        val effectiveCfg = snap.activeConfig ?: appInstance.configStore.loadConfig()

        val dot = when {
            recordingNow -> R.color.status_rec
            pendingSession || (snap.running && snap.networkOffline) -> R.color.status_warn
            snap.running -> R.color.color_secondary
            else -> R.color.text_muted
        }
        vTopStatusDot.backgroundTintList = ColorStateList.valueOf(getColor(dot))
        vHeroDot.backgroundTintList = vTopStatusDot.backgroundTintList
        if (recordingNow) updateLiveTimers(snap) else tvHeroTimer.text = "00:00:00"
        tvHeroTimer.setTextColor(getColor(if (recordingNow) R.color.status_rec else R.color.text_secondary))
        if (snap.running && vTopStatusDot.animation == null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            vTopStatusDot.startAnimation(android.view.animation.AlphaAnimation(0.4f, 1f).apply {
                duration = 950L
                repeatMode = android.view.animation.Animation.REVERSE
                repeatCount = android.view.animation.Animation.INFINITE
            })
        } else if (!snap.running) vTopStatusDot.clearAnimation()

        // BottomNavigation badge for active remuxing queue
        if (snap.remuxingCount > 0) {
            bottomNav.getOrCreateBadge(R.id.nav_files).apply {
                isVisible = true
                number = snap.remuxingCount
                backgroundColor = getColor(R.color.status_rec)
                badgeTextColor = getColor(R.color.status_on_error)
            }
        } else {
            bottomNav.removeBadge(R.id.nav_files)
        }

        // Metrics row
        val activeSessionsPresent = snap.running && snap.activeSessions.isNotEmpty()
        fun count(value: Int) = when {
            !activeSessionsPresent -> "0"
            value >= 100_000_000 -> String.format(Locale.CHINA, "%.1f亿", value / 100_000_000.0)
            value >= 10_000 -> String.format(Locale.CHINA, "%.1f万", value / 10_000.0)
            else -> value.toString()
        }
        tvCountDanmaku.text = count(snap.totalDanmaku)
        tvCountSc.text = count(snap.totalSc)
        tvCountGift.text = count(snap.totalGift)
        tvCountDanmaku.setTextColor(getColor(if (activeSessionsPresent) R.color.color_primary else R.color.text_muted))
        tvCountSc.setTextColor(getColor(if (activeSessionsPresent) R.color.color_secondary else R.color.text_muted))
        tvCountGift.setTextColor(getColor(if (activeSessionsPresent) R.color.status_amber else R.color.text_muted))

        val primary = pickPrimarySession(snap)
        if (!effectiveCfg.recordVideo) {
            tvCountVideo.text = if (snap.totalVideoBytes > 0L) formatFileSize(snap.totalVideoBytes) else "已关闭"
            tvCountVideo.setTextColor(getColor(if (snap.totalVideoBytes > 0L) R.color.text_primary else R.color.text_muted))
            tvCountVideoLabel.text = "视频"
        } else {
            tvCountVideo.text = if (activeSessionsPresent && snap.totalVideoBytes > 0L) formatFileSize(snap.totalVideoBytes) else "0 MB"
            tvCountVideo.setTextColor(getColor(if (activeSessionsPresent) R.color.text_primary else R.color.text_muted))
            val activeBitrate = primary?.takeIf { it.videoRecording && it.videoBitrateKbps > 0 }?.videoBitrateKbps
            tvCountVideoLabel.text = if (activeBitrate != null) formatBitrate(activeBitrate) else "视频"
        }

        tvHeroState.text = when {
            !snap.running -> snap.statusText.takeUnless { it.isBlank() || it in listOf("已停止", "未启动", "待机", "后台服务已停止", "本场已自动收尾停止") } ?: "待命中"
            recordingNow -> "录制中 · " + (primary?.userName.orEmpty().ifBlank { "直播间" }) +
                (if (snap.activeSessions.size > 1) " 等 ${snap.activeSessions.size} 场" else "")
            snap.networkOffline -> "等待网络"
            pendingSession -> "连接中"
            else -> "监控中"
        }
        vTopStatusDot.contentDescription = tvHeroState.text
        findViewById<View>(R.id.metricsRow).isVisible = snap.running
        if (prevRunning != snap.running) btnToggleEngine.apply {
            text = if (snap.running) "停止" else "开始录制"
            setIconResource(if (snap.running) R.drawable.ic_record_stop else R.drawable.ic_record_start)
            backgroundTintList = ColorStateList.valueOf(getColor(if (snap.running) R.color.status_rec else R.color.color_primary))
            val fg = getColor(if (snap.running) R.color.status_on_error else R.color.color_on_primary)
            setTextColor(fg)
            iconTint = ColorStateList.valueOf(fg)
        }
        findViewById<MaterialButton>(R.id.btnMarkNow).apply {
            isVisible = snap.running
            isEnabled = snap.activeSessions.any { it.danmakuReady || it.videoRecording }
        }
        findViewById<MaterialButton>(R.id.btnCapture).apply {
            isVisible = snap.running && effectiveCfg.recordVideo && effectiveCfg.replayMinutes > 0
            isEnabled = snap.activeSessions.any { it.videoRecording && it.danmakuReady }
        }
        btnSplitNow.isVisible = snap.running
        btnSplitNow.isEnabled = snap.activeSessions.any { it.canCut(CutMode.BOTH_SYNC) || it.canCut(CutMode.DANMAKU_SNAPSHOT) }
        btnSplitNow.text = if (snap.activeSessions.any { it.isCutting }) "切段中" else "截断"

        refreshOsKillBanner()
        val osKilledNow = isOsKilledState()
        if (lastRenderedEngineRunning != snap.running || lastRenderedOsKilled != osKilledNow) {
            lastRenderedEngineRunning = snap.running
            lastRenderedOsKilled = osKilledNow
            refreshKeepAliveCard()
        }
        renderRoomsList()

        val videoFilesChanged = snap.videoFilesRevision != lastVideoFilesRevision
        val xmlFilesChanged = snap.xmlFilesRevision != lastXmlFilesRevision
        lastVideoFilesRevision = snap.videoFilesRevision
        lastXmlFilesRevision = snap.xmlFilesRevision
        if (tabFiles.visibility == View.VISIBLE) {
            val summary = activeFilesSummary(snap.activeSessions)
            val now = System.currentTimeMillis()
            val countChanged = snap.activeSessions.size != lastActiveSessionCount
            val splittingChanged = summary.substringAfter("##") != lastRenderedActiveSummary.substringAfter("##")
            if (videoFilesChanged || xmlFilesChanged || countChanged || splittingChanged ||
                (summary != lastRenderedActiveSummary && (now - lastFilesRenderMs >= 1500L))
            ) {
                lastRenderedActiveSummary = summary
                refreshFilesList()
            }
        }
    }

    private fun resolveAppVersionName(): String? {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            info.versionName
        }.getOrNull()
    }

    private fun isOsKilledState(): Boolean {
        if (!appInstance.configStore.isDesiredRunning() || appInstance.engine.isRunning()) {
            return false
        }
        val sinceMs = appInstance.configStore.desiredRunningUpdatedAtMs()
        return !KeepAliveAlarmReceiver.wasLastExitUserRequested(this, sinceMs)
    }

    private fun isCrashOrAnrReason(reason: String?): Boolean {
        val raw = reason.orEmpty()
        return raw.contains("CRASH", ignoreCase = true) ||
            raw.contains("ANR", ignoreCase = true) ||
            raw.contains("崩溃") ||
            raw.contains("无响应")
    }

    private fun refreshOsKillBanner() {
        if (appInstance.configStore.isDesiredRunning() && !appInstance.engine.isRunning()) {
            val sinceMs = appInstance.configStore.desiredRunningUpdatedAtMs()
            if (KeepAliveAlarmReceiver.wasLastExitUserRequested(this, sinceMs)) {
                appInstance.logger.info("UI", "Detected user-requested stop; clearing desired_running state")
                appInstance.configStore.trySetDesiredRunning(false)
                KeepAliveAlarmReceiver.cancel(this)
                cardOsKilled.visibility = View.GONE
                reportedKillRecovery = false
                return
            }
            cardOsKilled.visibility = View.VISIBLE
            val reason = KeepAliveAlarmReceiver.describeLastExitReason(this, sinceMs)
            tvOsKilledReason.text = if (isCrashOrAnrReason(reason)) "录制异常中断，请检查日志" else "后台录制被系统终止"
            if (!reportedKillRecovery) {
                reportedKillRecovery = true
                appInstance.logger.warn("UI", "Detected background recorder interrupted (${reason ?: "后台清理"})")
            }
        } else {
            cardOsKilled.visibility = View.GONE
            reportedKillRecovery = false
        }
    }

    private fun refreshKeepAliveCard(showFeedback: Boolean = false) {
        val batteryIgnored = runCatching {
            getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        }.getOrDefault(false)
        val permGranted = notificationPermissionGranted()
        val channelBlocked = runCatching {
            getSystemService(NotificationManager::class.java)?.getNotificationChannel(BiliDanmakuApp.CHANNEL_ID)
                ?.importance == NotificationManager.IMPORTANCE_NONE
        }.getOrDefault(false)
        val appNotifsEnabled = runCatching {
            NotificationManagerCompat.from(this).areNotificationsEnabled()
        }.getOrDefault(false)
        val notifOk = permGranted && appNotifsEnabled && !channelBlocked

        val needsOemManual = oemProfile.needsOemManual
        val oemConfirmed = !needsOemManual || uiPrefs.isOemStartupConfirmed()
        val osKilled = isOsKilledState()
        val lastExitReason = if (osKilled) {
            KeepAliveAlarmReceiver.describeLastExitReason(this, appInstance.configStore.desiredRunningUpdatedAtMs())
        } else {
            null
        }
        val crashOrAnr = osKilled && isCrashOrAnrReason(lastExitReason)

        val totalSteps = if (needsOemManual) 3 else 2
        val readySteps = (if (needsOemManual && oemConfirmed) 1 else 0) +
            (if (batteryIgnored) 1 else 0) +
            (if (notifOk) 1 else 0)
        val allReady = batteryIgnored && notifOk && oemConfirmed && !osKilled

        tvSettingsKeepAliveLabel.text = "后台保活"
        tvSettingsKeepAliveVal.text = if (allReady) "已就绪" else "去设置"
        findViewById<View>(R.id.keepAliveAlert).isVisible = !allReady && readySteps < totalSteps

        if (allReady) {
            cardKeepAliveReady.visibility = View.VISIBLE
            cardKeepAliveWarn.visibility = View.GONE
            renderKeepAliveExpansion()
            tvKeepAliveReadyTitle.text = oemProfile.readyCardTitle
            tvKeepAliveReadySub.text = if (needsOemManual) {
                "$readySteps/$totalSteps 项（含手动确认） · 锁屏可持续录制"
            } else {
                "$readySteps/$totalSteps 项 · 锁屏可持续录制"
            }
            tvReadyStartupLabel.text = oemProfile.readyStartupLabel
            tvReadyStartupDesc.text = oemProfile.readyStartupDesc
            tvReadyStartupStatus.text = if (needsOemManual) "已手动确认" else "已就绪"
            btnKeepAliveResetOem.visibility = if (needsOemManual) View.VISIBLE else View.GONE
            btnKeepAliveOpenOemReady.text = oemProfile.readyOpenButtonText
            btnKeepAliveOpenOemReady.visibility = if (needsOemManual) View.VISIBLE else View.GONE
        } else {
            cardKeepAliveReady.visibility = View.GONE
            cardKeepAliveWarn.visibility = View.VISIBLE
            when {
                crashOrAnr && readySteps == totalSteps -> {
                    tvKeepAliveWarnTitle.text = "上次录制异常中断 · 建议先查日志"
                    tvKeepAliveWarnSub.text = if (needsOemManual) {
                        "检测到上次非正常退出（$lastExitReason），可能并非锁屏杀后台；请先查看日志并顺手复核「${oemProfile.stepTitle}」。"
                    } else {
                        "检测到上次非正常退出（$lastExitReason），请查看日志并复核电池与通知设置。"
                    }
                }
                osKilled && readySteps == totalSteps -> {
                    val reasonLabel = lastExitReason ?: "后台清理"
                    tvKeepAliveWarnTitle.text = "上次锁屏后被系统终止 · 请复核保活设置"
                    tvKeepAliveWarnSub.text = if (needsOemManual) {
                        "3 项虽显示就绪，但${oemProfile.brandDisplayName}系统仍清除了后台进程（$reasonLabel）；请点击「去设置」重新确认放行并保持多任务加锁。"
                    } else {
                        "保活项虽已开启，但后台仍被系统清理（$reasonLabel），请重新确认电池无限制与常驻通知。"
                    }
                }
                else -> {
                    tvKeepAliveWarnTitle.text = "锁屏保活未完成 · $readySteps/$totalSteps"
                    tvKeepAliveWarnSub.text = oemProfile.warnSummary
                }
            }
            if (needsOemManual) {
                rowStepStartup.visibility = View.VISIBLE
                divStepStartup.visibility = View.VISIBLE
                cbHuaweiManualConfirmed.visibility = View.VISIBLE
                tvStepStartupTitle.text = oemProfile.stepTitle
                tvStepStartupSub.text = oemProfile.stepSubtitle
                cbHuaweiManualConfirmed.text = oemProfile.confirmCheckboxText
                btnOemStartup.text = if (oemConfirmed) "重新打开" else "去设置"
                syncingUiControls = true
                cbHuaweiManualConfirmed.isChecked = oemConfirmed
                syncingUiControls = false
            } else {
                rowStepStartup.visibility = View.GONE
                divStepStartup.visibility = View.GONE
                cbHuaweiManualConfirmed.visibility = View.GONE
            }

            styleKeepAliveStepBadge(tvStepStartupBadge, "1", oemConfirmed)
            styleKeepAliveStepBadge(tvStepBatteryBadge, if (needsOemManual) "2" else "1", batteryIgnored)
            styleKeepAliveStepBadge(tvStepNotifBadge, if (needsOemManual) "3" else "2", notifOk)

            btnBatteryIgnore.isEnabled = !batteryIgnored
            btnBatteryIgnore.text = if (batteryIgnored) "已放行" else "去放行"

            btnNotifPerm.isEnabled = !notifOk
            btnNotifPerm.text = if (notifOk) "已开启" else if (!permGranted) "去开启" else "开通知"
            tvStepNotifSub.text = when {
                notifOk -> "前台服务通知渠道已开启"
                !permGranted -> "未授予通知权限"
                channelBlocked -> "「直播后台录制」通知频道被关闭"
                else -> "系统总通知开关被关闭"
            }
        }

        if (showFeedback) {
            showSnackbar("保活检测完成：$readySteps/$totalSteps 项通过")
        }
    }

    private fun styleKeepAliveStepBadge(badge: TextView, text: String, done: Boolean) {
        badge.text = if (done) "" else text
        badge.contentDescription = if (done) "已完成" else "第 $text 步"
        badge.foreground = if (done) androidx.appcompat.content.res.AppCompatResources.getDrawable(this, R.drawable.ic_check)?.mutate()?.apply {
            setTint(getColor(R.color.status_live))
        } else null
        if (done) {
            badge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_live_bg))
            badge.setTextColor(getColor(R.color.status_live))
        } else {
            badge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
            badge.setTextColor(getColor(R.color.text_secondary))
        }
    }

    private fun openOemStartupManager() {
        val actions = oemProfile.actions
        when {
            actions.isEmpty() -> {
                openAppDetailsFallback(
                    oemProfile.launchToastText,
                    oemProfile.fallbackSnackbarText,
                )
            }
            actions.size == 1 -> {
                launchOemAction(actions.first())
            }
            else -> {
                val items = actions.mapIndexed { index, action ->
                    SheetHelper.ActionItem(
                        iconRes = if (index == 0) R.drawable.ic_shield_check else R.drawable.ic_battery,
                        label = action.label,
                        hint = action.hint,
                        onClick = { launchOemAction(action) },
                    )
                } + SheetHelper.ActionItem(
                    iconRes = R.drawable.ic_open_external,
                    label = "打开本应用系统信息页",
                    hint = "若上方入口在当前系统版本无效，可从这里手动进入耗电与权限设置",
                    onClick = {
                        openAppDetailsFallback(
                            oemProfile.fallbackToastText,
                            oemProfile.fallbackSnackbarText,
                        )
                    },
                )
                SheetHelper.showActionSheet(
                    context = this,
                    title = "${oemProfile.brandDisplayName}锁屏保活设置",
                    subtitle = "以下两项设置位于系统不同页面，请逐一打开并完成放行",
                    items = items,
                )
            }
        }
    }

    private fun launchOemAction(action: com.mumaomeme.bilidanmaku.core.OemSettingsAction) {
        val appLabel = getString(R.string.app_name)
        for (target in action.targets) {
            val intent = Intent().apply {
                if (target.className != null) {
                    component = ComponentName(target.packageName, target.className)
                } else {
                    setPackage(target.packageName)
                }
                val extras = OemKeepAliveGuide.resolveExtras(target, packageName, appLabel)
                for ((k, v) in extras) {
                    putExtra(k, v)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.resolveActivity(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
            }.getOrNull()
            val activityInfo = resolved?.activityInfo ?: continue
            if (!activityInfo.exported) continue
            val requiredPermission = activityInfo.permission
            if (!requiredPermission.isNullOrBlank() &&
                ContextCompat.checkSelfPermission(this, requiredPermission) != PackageManager.PERMISSION_GRANTED
            ) {
                appInstance.logger.info(
                    "UI",
                    "Skip OEM target ${activityInfo.packageName}/${activityInfo.name}: requires permission $requiredPermission",
                )
                continue
            }
            val launched = runCatching {
                startActivity(intent)
                true
            }.onFailure { err ->
                appInstance.logger.warn(
                    "UI",
                    "Failed to launch OEM target ${activityInfo.packageName}/${activityInfo.name}: ${err.message}",
                )
            }.getOrDefault(false)
            if (launched) {
                Toast.makeText(this, action.launchToastText, Toast.LENGTH_LONG).show()
                return
            }
        }
        openAppDetailsFallback(action.fallbackToastText, action.fallbackSnackbarText)
    }

    private fun openAppDetailsFallback(toastText: String, snackbarText: String) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching {
            startActivity(fallback)
            Toast.makeText(this, toastText, Toast.LENGTH_LONG).show()
        }.onFailure {
            showSnackbar(snackbarText)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryWhitelist() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                .onFailure { showSnackbar("请手动在系统设置 → 应用 → 耗电管理中允许后台高耗电") }
        }
    }

    private fun notificationPermissionGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || runCatching {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    private fun ensureNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationPermissionGranted()) {
            runCatching { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                .onFailure { showSnackbar("无法请求通知权限，请在系统设置中开启") }
        }
    }

    private fun requestNotificationPermission() {
        if (!notificationPermissionGranted()) {
            ensureNotifPermissionIfNeeded()
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }
    }

    private suspend fun <T> loadForRefresh(label: String, load: suspend () -> T): T? = try {
        withContext(Dispatchers.IO) { load() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        appInstance.logger.error("UI", "$label 刷新失败", e)
        if (!isFinishing && !isDestroyed) showSnackbar("$label 刷新失败，请稍后重试")
        null
    }

    private fun refreshRoomsStatusAsync(showToast: Boolean = false) {
        val seq = ++roomsRefreshSeq
        lifecycleScope.launch {
            val previews = loadForRefresh("直播间") { appInstance.engine.fetchRoomsLivePreview() } ?: return@launch
            if (seq != roomsRefreshSeq) return@launch
            lastLiveMap = previews.associateBy { it.roomId }
            renderRoomsList()
            if (showToast) showSnackbar("已刷新直播间状态")
        }
    }

    private fun renderRoomsList() {
        val cfg = appInstance.configStore.loadConfig()
        val snap = appInstance.engine.snapshot.value
        val engineRunning = snap.running
        tvRoomsCount.text = cfg.rooms.size.toString()
        roomsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val activeSessions = snap.activeSessions.associateBy { it.roomId }

        if (cfg.rooms.isEmpty()) {
            val empty = TextView(this).apply {
                text = "点右上角加号添加房间"
                setTextColor(getColor(R.color.text_muted))
                textSize = 13f
                setPadding(8, 12, 8, 16)
            }
            roomsContainer.addView(empty)
            return
        }

        for (room in cfg.rooms) {
            val card = inflater.inflate(R.layout.item_room_card, roomsContainer, false)
            val tvAvatar = card.findViewById<TextView>(R.id.tvRoomAvatar)
            val tvName = card.findViewById<TextView>(R.id.tvRoomName)
            val tvIds = card.findViewById<TextView>(R.id.tvRoomIds)
            val layoutBadge = card.findViewById<View>(R.id.layoutRoomBadge)
            val vBadgeDot = card.findViewById<View>(R.id.vRoomBadgeDot)
            val tvBadge = card.findViewById<TextView>(R.id.tvRoomLiveBadge)
            val tvTitle = card.findViewById<TextView>(R.id.tvRoomTitle)
            val swEnabled = card.findViewById<MaterialSwitch>(R.id.swRoomEnabled)
            val btnMore = card.findViewById<MaterialButton>(R.id.btnRoomMore)
            val chipDanmaku = card.findViewById<Chip>(R.id.chipRoomDanmaku)
            val chipVideo = card.findViewById<Chip>(R.id.chipRoomVideo)
            val tvLiveStat = card.findViewById<TextView>(R.id.tvRoomLiveStat)

            val live = lastLiveMap[room.roomId]
            val active = activeSessions[room.roomId] ?: live?.let { activeSessions[it.roomId] }

            val displayName = room.alias.ifBlank { live?.userName?.ifBlank { "房间 ${room.roomId}" } ?: "房间 ${room.roomId}" }
            tvAvatar.text = displayName.take(1)
            tvName.text = displayName
            val uidStr = (room.uid ?: live?.uid)?.let { " · UID $it" } ?: ""
            tvIds.text = "房间 ${room.roomId}$uidStr"

            when {
                !room.enabled -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                    vBadgeDot.visibility = View.GONE
                    tvBadge.setTextColor(getColor(R.color.text_secondary))
                    tvBadge.text = "已暂停"
                }
                active != null && (active.videoRecording || (active.danmakuEnabled && active.connected)) -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_rec_bg))
                    vBadgeDot.visibility = View.VISIBLE
                    vBadgeDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_rec))
                    tvBadge.setTextColor(getColor(R.color.status_rec))
                    tvBadge.text = "录制中"
                }
                active != null -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn_bg))
                    vBadgeDot.visibility = View.VISIBLE
                    vBadgeDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn))
                    tvBadge.setTextColor(getColor(R.color.status_warn))
                    tvBadge.text = "连接中"
                }
                live?.liveStatus == 1 -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_live_bg))
                    vBadgeDot.visibility = View.VISIBLE
                    vBadgeDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_live))
                    tvBadge.setTextColor(getColor(R.color.status_live))
                    tvBadge.text = "直播中"
                }
                live?.liveStatus == 2 -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn_bg))
                    vBadgeDot.visibility = View.GONE
                    tvBadge.setTextColor(getColor(R.color.status_warn))
                    tvBadge.text = "轮播中"
                }
                engineRunning -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.color_secondary_container))
                    vBadgeDot.visibility = View.GONE
                    tvBadge.setTextColor(getColor(R.color.color_on_secondary_container))
                    tvBadge.text = "未开播 · 监控中"
                }
                live?.liveStatus == 0 -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                    vBadgeDot.visibility = View.GONE
                    tvBadge.setTextColor(getColor(R.color.text_secondary))
                    tvBadge.text = "未开播"
                }
                else -> {
                    layoutBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                    vBadgeDot.visibility = View.GONE
                    tvBadge.setTextColor(getColor(R.color.text_secondary))
                    tvBadge.text = "待检查"
                }
            }

            val titleText = active?.roomTitle?.ifBlank { live?.title.orEmpty() } ?: live?.title.orEmpty()
            tvTitle.text = titleText
            tvTitle.isVisible = titleText.isNotBlank()

            val dimAlpha = if (room.enabled) 1.0f else 0.48f
            tvAvatar.alpha = dimAlpha
            tvTitle.alpha = dimAlpha

            swEnabled.setOnCheckedChangeListener(null)
            swEnabled.isChecked = room.enabled
            swEnabled.setOnCheckedChangeListener { _, enabled ->
                if (updateRoomConfig(room.roomId) { copy(enabled = enabled) }) {
                    renderRoomsList()
                }
            }

            val replayTrack = cfg.recordVideo && cfg.replayMinutes > 0 && room.recordVideo
            bindRoomTrackChip(
                chip = chipDanmaku,
                room = room,
                roomTrackEnabled = room.recordDanmaku || replayTrack,
                globalTrackEnabled = cfg.recordDanmaku || replayTrack,
                globalOffLabel = "弹幕 XML",
            ) { enabled ->
                copy(recordDanmaku = enabled)
            }

            chipDanmaku.isEnabled = !replayTrack
            bindRoomTrackChip(
                chip = chipVideo,
                room = room,
                roomTrackEnabled = room.recordVideo,
                globalTrackEnabled = cfg.recordVideo,
                globalOffLabel = "直播视频",
            ) { enabled ->
                copy(recordVideo = enabled)
            }

            val countFmt = NumberFormat.getIntegerInstance(Locale.US)
            tvLiveStat.text = if (active != null && room.enabled) {
                listOfNotNull(
                    ("弹幕 " + countFmt.format(active.danmakuCount)).takeIf { active.danmakuEnabled },
                    ("视频 " + formatFileSize(active.videoBytesWritten)).takeIf { active.videoEnabled && active.videoBytesWritten > 0L },
                ).joinToString(" · ")
            } else {
                live?.area.orEmpty()
            }

            btnMore.setOnClickListener {
                showRoomMenuSheet(room, displayName, active)
            }

            roomsContainer.addView(card)
        }
    }

    private fun bindRoomTrackChip(
        chip: Chip,
        room: RoomConfig,
        roomTrackEnabled: Boolean,
        globalTrackEnabled: Boolean,
        globalOffLabel: String,
        change: RoomConfig.(Boolean) -> RoomConfig,
    ) {
        chip.setOnCheckedChangeListener(null)
        chip.setOnClickListener(null)
        if (!globalTrackEnabled) {
            chip.isCheckable = false
            chip.isChecked = false
            chip.alpha = if (room.enabled) 0.45f else 0.3f
            chip.setOnClickListener {
                showSnackbar("全局「$globalOffLabel」已关闭", "录制参数") { btnParams.performClick() }
            }
        } else {
            chip.isCheckable = true
            chip.isChecked = roomTrackEnabled
            chip.alpha = if (room.enabled) 1.0f else 0.45f
            chip.setOnCheckedChangeListener { _, checked ->
                if (updateRoomConfig(room.roomId) { change(checked) }) renderRoomsList()
            }
        }
    }

    private fun updateRoomConfig(roomId: Int, transform: RoomConfig.() -> RoomConfig): Boolean {
        val cfg = appInstance.configStore.loadConfig()
        val updatedRooms = cfg.rooms.map { if (it.roomId == roomId) it.transform() else it }
        val updatedCfg = cfg.copy(rooms = updatedRooms)
        if (!persistConfigSafely(updatedCfg)) return false
        updateDirtyBanner(appInstance.engine.snapshot.value)
        return true
    }

    private fun showRoomMenuSheet(room: RoomConfig, displayName: String, activeSession: ActiveSessionInfo? = null) {
        val uidPart = room.uid?.let { " · UID $it" }.orEmpty()
        val items = mutableListOf<SheetHelper.ActionItem>()
        if (activeSession != null) {
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_cut,
                label = "截断",
                hint = when {
                    activeSession.isCutting -> "该直播间正在切段"
                    !activeSession.canCut(CutMode.BOTH_SYNC) && !activeSession.canCut(CutMode.DANMAKU_SNAPSHOT) -> "等待录制轨道就绪"
                    else -> "保存当前录制进度"
                },
                enabled = activeSession.canCut(CutMode.BOTH_SYNC) || activeSession.canCut(CutMode.DANMAKU_SNAPSHOT),
            ) {
                openCutOptionsForSession(activeSession, fromFilesTab = false)
            }
        }
        items += listOf(
                SheetHelper.ActionItem(
                    iconRes = R.drawable.ic_nav_settings,
                    label = "编辑备注名",
                ) {
                    SheetHelper.showEditAliasSheet(
                        context = this,
                        roomTitle = "房间 ${room.roomId}",
                        currentAlias = room.alias,
                    ) { newAlias ->
                        if (updateRoomConfig(room.roomId) { copy(alias = newAlias) }) {
                            renderRoomsList()
                            showSnackbar("已更新房间备注")
                        }
                    }
                },
                SheetHelper.ActionItem(
                    iconRes = R.drawable.ic_open_external,
                    label = "在 B站 打开直播间",
                ) {
                    val uri = Uri.parse("https://live.bilibili.com/${room.roomId}")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        .onFailure { showSnackbar("无法打开浏览器或 B站 客户端") }
                },
                SheetHelper.ActionItem(
                    iconRes = R.drawable.ic_copy,
                    label = "复制房间号",
                ) {
                    if (copyClip(ClipData.newPlainText("bili_room_id", room.roomId.toString()))) {
                        showSnackbar("已复制房间号 ${room.roomId}")
                    }
                },
                SheetHelper.ActionItem(
                    iconRes = R.drawable.ic_delete,
                    label = "移除该房间",
                    destructive = true,
                ) {
                    showConfirmSheet(
                        title = "移除「$displayName」？",
                        message = "只移除监控配置，已录制的弹幕或视频文件不会删除。",
                        confirmText = "移除",
                        destructive = true,
                    ) {
                        val cur = appInstance.configStore.loadConfig()
                        val nextCfg = cur.copy(rooms = cur.rooms.filterNot { it.roomId == room.roomId })
                        if (persistConfigSafely(nextCfg)) {
                            updateDirtyBanner(appInstance.engine.snapshot.value)
                            renderRoomsList()
                            showSnackbar("已移除 $displayName")
                        }
                    }
                },
        )
        SheetHelper.showActionSheet(
            context = this,
            title = displayName,
            subtitle = "房间 ${room.roomId}$uidPart",
            items = items,
        )
    }

    private fun handleHeroSplitClick() {
        val snap = appInstance.engine.snapshot.value
        val cuttable = snap.activeSessions.filter { it.canCut(CutMode.BOTH_SYNC) || it.canCut(CutMode.DANMAKU_SNAPSHOT) }
        if (!snap.running || cuttable.isEmpty()) {
            showSnackbar("当前没有正在录制的直播间")
            return
        }
        if (cuttable.size == 1) {
            openCutOptionsForSession(cuttable.first(), fromFilesTab = false)
            return
        }
        val items = mutableListOf<SheetHelper.ActionItem>()
        if (cuttable.all { it.canCut(CutMode.BOTH_SYNC) }) items += SheetHelper.ActionItem(
            iconRes = R.drawable.ic_cut,
            label = "全部直播间同步截断（${cuttable.size} 场）",
            hint = "为各房间当前可用的轨道切段",
        ) {
            performCutAllSessions(CutMode.BOTH_SYNC, fromFilesTab = false)
        }
        for (s in cuttable) {
            val tracks = listOfNotNull(
                "视频".takeIf { s.videoReady },
                "弹幕".takeIf { s.danmakuReady },
            ).joinToString(" + ")
            items += SheetHelper.ActionItem(
                iconRes = if (s.videoReady) R.drawable.ic_video else R.drawable.ic_danmaku,
                label = s.userName.ifBlank { "房间 ${s.roomId}" },
                hint = "$tracks · 房间 ${s.roomId}",
            ) {
                openCutOptionsForSession(s, fromFilesTab = false)
            }
        }
        SheetHelper.showActionSheet(
            context = this,
            title = "选择要截断的直播间",
            subtitle = "保存当前录制分段",
            items = items,
        )
    }

    private fun openCutOptionsForSession(selected: ActiveSessionInfo, fromFilesTab: Boolean) {
        val session = appInstance.engine.snapshot.value.activeSessions.firstOrNull { it.roomId == selected.roomId }
        if (session == null || (!session.canCut(CutMode.BOTH_SYNC) && !session.canCut(CutMode.DANMAKU_SNAPSHOT))) {
            showSnackbar(if (session?.isCutting == true) "该直播间正在切段" else "当前录制轨道尚未就绪")
            return
        }
        val displayName = session.userName.ifBlank { "房间 ${session.roomId}" }
        val hasVideoReady = session.canCut(CutMode.VIDEO_ONLY)
        val hasDanmaku = session.danmakuReady

        if (hasVideoReady && !hasDanmaku) {
            performCutSession(session.roomId, CutMode.VIDEO_ONLY, fromFilesTab = fromFilesTab)
            return
        }

        val items = mutableListOf<SheetHelper.ActionItem>()
        if (hasVideoReady && hasDanmaku) {
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_cut,
                label = "同步截断视频和弹幕（推荐）",
                hint = "在下一关键帧同步切出 p${(session.videoSegmentCount + 1).toString().padStart(2, '0')}，时间轴对齐",
            ) {
                performCutSession(session.roomId, CutMode.BOTH_SYNC, fromFilesTab = fromFilesTab)
            }
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_video,
                label = "仅截断直播视频",
                hint = "立即生成当前视频分段，弹幕继续录整场",
            ) {
                performCutSession(session.roomId, CutMode.VIDEO_ONLY, fromFilesTab = fromFilesTab)
            }
        }
        if (hasDanmaku) {
            if (session.canCut(CutMode.DANMAKU_SPLIT)) items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_cut,
                label = if (hasVideoReady) "仅切段弹幕 XML" else "截断弹幕并开启新段",
                hint = "生成当前分段 XML，后续弹幕写入新段并重新计时",
            ) {
                performCutSession(session.roomId, CutMode.DANMAKU_SPLIT, fromFilesTab = fromFilesTab)
            }
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_export,
                label = "导出当前弹幕快照（不切段）",
                hint = "保存截止目前的完整 XML，下播后仍会生成整场 XML",
            ) {
                performCutSession(session.roomId, CutMode.DANMAKU_SNAPSHOT, fromFilesTab = fromFilesTab)
            }
        }

        if (items.isEmpty()) {
            showSnackbar("当前轨道暂不可截断（${session.videoStateText.ifBlank { "等待连接" }}）")
            return
        }

        val subtitle = when {
            session.videoEnabled && !session.videoRecording ->
                "$displayName · 视频暂未写入（${session.videoStateText.ifBlank { "连接中" }}）"
            session.videoEnabled && !session.videoReady ->
                "$displayName · 视频分段数据尚少，请稍等几秒"
            else -> displayName
        }

        SheetHelper.showActionSheet(
            context = this,
            title = "截断",
            subtitle = subtitle,
            items = items,
        )
    }

    private fun performCutSession(roomId: Int, mode: CutMode, fromFilesTab: Boolean) {
        val session = appInstance.engine.snapshot.value.activeSessions.firstOrNull { it.roomId == roomId }
        if (session?.canCut(mode) != true) {
            showSnackbar(if (session?.isCutting == true) "该直播间正在切段" else "当前录制轨道尚未就绪")
            return
        }
        val waitMsg = when (mode) {
            CutMode.VIDEO_ONLY -> "正在等待下一个关键帧切段…"
            CutMode.BOTH_SYNC -> "正在等待关键帧同步截断视频与弹幕…"
            CutMode.DANMAKU_SPLIT -> "正在切段生成弹幕 XML…"
            CutMode.DANMAKU_SNAPSHOT -> "正在导出当前弹幕快照…"
        }
        showSnackbar(waitMsg)
        lifecycleScope.launch {
            val res = appInstance.engine.cutSession(roomId, mode)
            handleCutResults(listOf(res), fromFilesTab = fromFilesTab)
        }
    }

    private fun performCutAllSessions(mode: CutMode, fromFilesTab: Boolean) {
        showSnackbar("正在为已就绪的录制房间切段…")
        lifecycleScope.launch {
            val results = appInstance.engine.cutAllActiveSessions(mode)
            handleCutResults(results, fromFilesTab = fromFilesTab)
        }
    }

    private fun handleCutResults(results: List<CutResult>, fromFilesTab: Boolean) {
        if (isFinishing || isDestroyed) return
        if (tabFiles.visibility == View.VISIBLE) {
            refreshFilesList()
        }
        if (results.isEmpty()) {
            showSnackbar("没有正在录制的直播间")
            return
        }
        if (results.size == 1) {
            val r = results.first()
            val targetTab = when {
                r.videoFile != null -> FileTabMode.VIDEO
                r.xmlFile != null -> FileTabMode.DANMAKU
                else -> null
            }
            val errors = listOf(r.videoError, r.xmlError).filter { it.isNotBlank() }.distinct()
            val msg = if (!r.hasAnyFile) {
                "截断失败：${errors.joinToString("；").ifBlank { "当前暂不可截断" }}"
            } else {
                val saved = when {
                    r.videoFile != null && r.xmlFile != null -> "已保存视频与弹幕分段"
                    r.videoFile != null -> "已保存 ${r.videoFile.name}"
                    r.mode == CutMode.DANMAKU_SNAPSHOT -> "已导出快照 ${r.xmlFile?.name}"
                    else -> "已保存 ${r.xmlFile?.name}"
                }
                val continuation = when (r.status) {
                    CutStatus.SEAMLESS -> "继续录制中"
                    CutStatus.RECONNECT_SPLIT -> "视频将重连续录"
                    CutStatus.SAVED_ON_STOP_OR_PAUSE -> "视频录制已停止或暂停"
                    CutStatus.SAVED_ON_DISCONNECT -> "视频连接已中断"
                    CutStatus.FAILED -> null
                }
                (listOfNotNull(saved, continuation, "MP4 后台封装中".takeIf { r.videoAutoRemuxQueued }) + errors)
                    .joinToString(" · ")
            }
            if (!fromFilesTab && targetTab != null) {
                showSnackbar(msg, "查看") { switchToFilesTab(targetTab) }
            } else {
                showSnackbar(msg)
            }
            return
        }

        val allCount = results.count { it.allTracksSaved }
        val partialCount = results.count { it.hasAnyFile && !it.allTracksSaved }
        val failCount = results.count { !it.hasAnyFile }
        val reconnectCount = results.count { it.status == CutStatus.RECONNECT_SPLIT }
        val interruptedCount = results.count {
            it.status == CutStatus.SAVED_ON_STOP_OR_PAUSE || it.status == CutStatus.SAVED_ON_DISCONNECT
        }
        val targetTab = if (results.any { it.videoFile != null }) FileTabMode.VIDEO else FileTabMode.DANMAKU
        val msg = listOfNotNull(
            "全部轨道成功 $allCount 场",
            "部分轨道成功 $partialCount 场",
            "失败 $failCount 场",
            "视频重连 $reconnectCount 场".takeIf { reconnectCount > 0 },
            "视频已暂停或断开 $interruptedCount 场".takeIf { interruptedCount > 0 },
        ).joinToString(" · ")
        if (!fromFilesTab && allCount + partialCount > 0) {
            showSnackbar(msg, "查看") { switchToFilesTab(targetTab) }
        } else {
            showSnackbar(msg)
        }
    }

    private fun switchToFilesTab(targetMode: FileTabMode) {
        if (selectedNavId == R.id.nav_settings) resetVersionTaps()
        fileTabMode = targetMode
        selectedNavId = R.id.nav_files
        syncingUiControls = true
        bottomNav.selectedItemId = R.id.nav_files
        segFileFilter.check(if (targetMode == FileTabMode.VIDEO) R.id.btnFilterVideo else R.id.btnFilterDanmaku)
        syncingUiControls = false
        showSelectedNavTab(R.id.nav_files)
        invalidateVisibleFileEntries()
        refreshFilesList()
    }

    private fun openAddRoomSheet() {
        SheetHelper.showAddRoomSheet(this) { rawRoom, aliasInput ->
            val roomId = runCatching { ConfigStore.extractRoomId(rawRoom) }
                .onFailure { showSnackbar(it.message ?: "无效房间号") }
                .getOrNull() ?: return@showAddRoomSheet

            lifecycleScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    val api = BiliApiClient(appInstance.configStore.loadCookies())
                    try {
                        runCatching { api.getRoomStatus(roomId, aliasInput) }.getOrNull()
                    } finally {
                        api.close()
                    }
                }
                val cur = appInstance.configStore.loadConfig()
                if (cur.rooms.any { it.roomId == roomId || (resolved != null && it.roomId == resolved.roomId) }) {
                    showSnackbar("该直播间已在监控列表中")
                    return@launch
                }
                val finalRoomId = resolved?.roomId?.takeIf { it > 0 } ?: roomId
                val finalUid = resolved?.uid?.takeIf { it > 0L }
                val finalAlias = aliasInput.ifBlank { resolved?.userName.orEmpty() }
                val newRooms = cur.rooms + RoomConfig(
                    roomId = finalRoomId,
                    uid = finalUid,
                    alias = finalAlias,
                    enabled = true,
                )
                if (persistConfigSafely(cur.copy(rooms = newRooms))) {
                    updateDirtyBanner(appInstance.engine.snapshot.value)
                    refreshRoomsStatusAsync()
                    showSnackbar("已添加 ${finalAlias.ifBlank { finalRoomId.toString() }}")
                }
            }
        }
    }

    private fun refreshCookieSummary(verifyOnline: Boolean) {
        val seq = ++cookieVerifySeq
        val cookies = appInstance.configStore.loadCookies()
        val hasSession = !cookies["SESSDATA"].isNullOrBlank()
        if (!hasSession) {
            cookieAuthState = CookieAuthState.ANONYMOUS
            verifiedCookiesFingerprint = ""
            verifiedUname = ""
            verifiedMid = 0L
            authStatusMsg = ""
            renderAccountStateUi(cookies)
            return
        }

        val fp = RecorderEngine.cookiesFingerprint(cookies)
        if (fp != verifiedCookiesFingerprint) {
            cookieAuthState = CookieAuthState.LOCAL_UNVERIFIED
            verifiedCookiesFingerprint = ""
            verifiedUname = ""
            verifiedMid = 0L
            authStatusMsg = ""
        }
        renderAccountStateUi(cookies)
        if (!verifyOnline) return

        tvCookieStatus.text = "正在向 B 站校验登录状态..."
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                val api = BiliApiClient(cookies)
                try {
                    runCatching { api.verifyCookieNav(cookies) }
                        .getOrElse { err ->
                            com.mumaomeme.bilidanmaku.core.CookieVerifyResult(
                                configured = true,
                                verified = false,
                                isLogin = false,
                                uname = "",
                                mid = 0L,
                                message = "网络校验失败: ${err.message}",
                            )
                        }
                } finally {
                    api.close()
                }
            }
            if (seq != cookieVerifySeq || isFinishing || isDestroyed) return@launch
            verifiedCookiesFingerprint = fp
            if (res.isLogin) {
                cookieAuthState = CookieAuthState.VERIFIED
                verifiedUname = res.uname
                verifiedMid = res.mid
                authStatusMsg = res.message
            } else if (res.verified) {
                cookieAuthState = CookieAuthState.INVALID
                verifiedUname = ""
                verifiedMid = 0L
                authStatusMsg = res.message
            } else {
                cookieAuthState = CookieAuthState.NETWORK_ERROR
                authStatusMsg = res.message
            }
            renderAccountStateUi(appInstance.configStore.loadCookies())
        }
    }

    private fun renderAccountStateUi(cookies: Map<String, String>) {
        val name = when (cookieAuthState) {
            CookieAuthState.ANONYMOUS, CookieAuthState.INVALID -> "匿名"
            else -> verifiedUname.ifBlank { cookies["DedeUserID"].orEmpty().ifBlank { "待校验" } }
        }
        findViewById<TextView>(R.id.tvAccountName).text = "B 站账号 · $name"
        findViewById<TextView>(R.id.tvAccountSummary).text = when (cookieAuthState) {
            CookieAuthState.VERIFIED -> "已登录 · 原画"
            CookieAuthState.INVALID -> "登录失效 · 重新登录"
            CookieAuthState.LOCAL_UNVERIFIED, CookieAuthState.NETWORK_ERROR -> "凭证待校验"
            CookieAuthState.ANONYMOUS -> "未登录 · 登录解锁原画"
        }
        updateQualityLink(appInstance.configStore.loadConfig())
        val uidStr = (verifiedMid.takeIf { it > 0L }?.toString() ?: cookies["DedeUserID"]).orEmpty().ifBlank { "未知" }
        when (cookieAuthState) {
            CookieAuthState.ANONYMOUS -> {
                vAccountAvatarBg.setBackgroundResource(R.drawable.bg_circle_dot)
                vAccountAvatarBg.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                ivAccountAvatar.imageTintList = ColorStateList.valueOf(getColor(R.color.text_muted))
                tvAccountTitle.text = "匿名模式"
                tvAccountBadge.text = "未登录"
                tvAccountBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                tvAccountBadge.setTextColor(getColor(R.color.text_secondary))
                tvCookieStatus.text = "登录可请求原画和完整昵称"
                layoutAccountActions.visibility = View.GONE
                cardQrLogin.visibility = View.VISIBLE
            }
            CookieAuthState.INVALID -> {
                vAccountAvatarBg.setBackgroundResource(R.drawable.bg_circle_dot)
                vAccountAvatarBg.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn_bg))
                ivAccountAvatar.imageTintList = ColorStateList.valueOf(getColor(R.color.status_warn))
                tvAccountTitle.text = "登录凭证失效"
                tvAccountBadge.text = "需重新登录"
                tvAccountBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_error_bg))
                tvAccountBadge.setTextColor(getColor(R.color.status_error))
                tvCookieStatus.text = authStatusMsg.ifBlank { "Cookie 已失效，当前已回退匿名权限，请重新扫码登录" }
                layoutAccountActions.visibility = View.VISIBLE
                cardQrLogin.visibility = View.VISIBLE
            }
            CookieAuthState.NETWORK_ERROR -> {
                vAccountAvatarBg.backgroundTintList = null
                vAccountAvatarBg.setBackgroundResource(R.drawable.bg_circle_avatar_logged)
                ivAccountAvatar.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                tvAccountTitle.text = verifiedUname.ifBlank { "已配置凭证" }
                tvAccountBadge.text = "网络未校验"
                tvAccountBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_warn_bg))
                tvAccountBadge.setTextColor(getColor(R.color.status_warn))
                tvCookieStatus.text = "UID $uidStr · ${authStatusMsg.ifBlank { "校验时网络不可达，可稍后重试" }}"
                layoutAccountActions.visibility = View.VISIBLE
                cardQrLogin.visibility = View.GONE
            }
            CookieAuthState.LOCAL_UNVERIFIED -> {
                vAccountAvatarBg.backgroundTintList = null
                vAccountAvatarBg.setBackgroundResource(R.drawable.bg_circle_avatar_logged)
                ivAccountAvatar.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                tvAccountTitle.text = "已配置凭证"
                tvAccountBadge.text = "Cookie 本地"
                tvAccountBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.color_secondary_container))
                tvAccountBadge.setTextColor(getColor(R.color.color_on_secondary_container))
                tvCookieStatus.text = "UID $uidStr · 可请求原画 / 蓝光，建议点击「在线校验」确认有效"
                layoutAccountActions.visibility = View.VISIBLE
                cardQrLogin.visibility = View.GONE
            }
            CookieAuthState.VERIFIED -> {
                vAccountAvatarBg.backgroundTintList = null
                vAccountAvatarBg.setBackgroundResource(R.drawable.bg_circle_avatar_logged)
                ivAccountAvatar.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                tvAccountTitle.text = verifiedUname.ifBlank { "已登录" }
                tvAccountBadge.text = "Cookie 有效"
                tvAccountBadge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_live_bg))
                tvAccountBadge.setTextColor(getColor(R.color.status_live))
                tvCookieStatus.text = "UID $uidStr · ${authStatusMsg.ifBlank { "已登录，可请求原画 / 蓝光" }}"
                layoutAccountActions.visibility = View.VISIBLE
                cardQrLogin.visibility = View.GONE
            }
        }
    }

    private fun startQrLoginFlow() {
        val seq = ++qrGenerationSeq
        cookieVerifySeq += 1L
        qrJob?.cancel()
        btnStartQr.isEnabled = false
        btnCancelQr.visibility = View.VISIBLE
        qrActionsRow.visibility = View.GONE
        layoutQrContainer.visibility = View.VISIBLE
        ivQrCode.visibility = View.GONE
        tvQrStatus.text = "正在向 B 站申请登录二维码..."

        qrJob = lifecycleScope.launch {
            val api = BiliApiClient(emptyMap())
            try {
                val session: QrGenerateResult = withContext(Dispatchers.IO) { api.generateQrCode() }
                if (!isActive || seq != qrGenerationSeq) return@launch

                val bmp = withContext(Dispatchers.Default) {
                    MediaExportHelper.generateQrBitmap(session.qrUrl, 560)
                }
                if (!isActive || seq != qrGenerationSeq) return@launch

                currentQrBitmap = bmp
                ivQrCode.setImageBitmap(bmp)
                ivQrCode.visibility = View.VISIBLE
                qrActionsRow.visibility = View.VISIBLE
                btnStartQr.isEnabled = true
                btnStartQr.text = "刷新二维码"
                tvQrStatus.text = "请存到相册后用 B 站 App 扫一扫，或另一台设备直接扫"

                val startAt = System.currentTimeMillis()
                while (isActive && seq == qrGenerationSeq && (System.currentTimeMillis() - startAt) < 180_000L) {
                    val poll = runCatching { withContext(Dispatchers.IO) { api.pollQrCode(session) } }.getOrNull()
                    if (!isActive || seq != qrGenerationSeq) return@launch
                    if (poll != null) {
                        when (poll.code) {
                            86101 -> tvQrStatus.text = "等待 B 站 App 扫码..."
                            86090 -> tvQrStatus.text = "已扫码！请在 B 站 App 点击「确认登录」"
                            86038 -> {
                                tvQrStatus.text = "二维码已过期，请点击刷新"
                                btnCancelQr.visibility = View.GONE
                                return@launch
                            }
                            0 -> {
                                val nav = withContext(Dispatchers.IO) { api.verifyCookieNav(poll.cookies) }
                                if (!isActive || seq != qrGenerationSeq) return@launch
                                if (nav.isLogin) {
                                    appInstance.configStore.saveCookies(poll.cookies)
                                    verifiedCookiesFingerprint = RecorderEngine.cookiesFingerprint(poll.cookies)
                                    verifiedUname = nav.uname
                                    verifiedMid = nav.mid
                                    authStatusMsg = nav.message
                                    cookieAuthState = CookieAuthState.VERIFIED
                                    btnCancelQr.visibility = View.GONE
                                    qrActionsRow.visibility = View.GONE
                                    layoutQrContainer.visibility = View.GONE
                                    updateDirtyBanner(appInstance.engine.snapshot.value)
                                    refreshCookieSummary(verifyOnline = false)
                                    showSnackbar("扫码登录成功：${nav.uname}")
                                } else {
                                    tvQrStatus.text = "登录校验失败：${nav.message}"
                                }
                                return@launch
                            }
                        }
                    }
                    delay(2000L)
                }
                if (seq == qrGenerationSeq) {
                    tvQrStatus.text = "扫码超时，请点击刷新二维码"
                    btnCancelQr.visibility = View.GONE
                }
            } catch (err: Exception) {
                if (seq == qrGenerationSeq) {
                    tvQrStatus.text = "申请二维码失败：${err.message}"
                    btnStartQr.isEnabled = true
                    btnCancelQr.visibility = View.GONE
                }
            } finally {
                api.close()
            }
        }
    }

    private fun cancelQrLoginFlow() {
        qrGenerationSeq += 1L
        qrJob?.cancel()
        qrJob = null
        btnStartQr.isEnabled = true
        btnStartQr.text = "扫码登录"
        currentQrBitmap = null
        ivQrCode.setImageDrawable(null)
        btnCancelQr.visibility = View.GONE
        qrActionsRow.visibility = View.GONE
        layoutQrContainer.visibility = View.GONE
    }

    private fun saveCurrentQrToGallery() {
        val bitmap = currentQrBitmap ?: return
        if (needsLegacyStoragePermission()) {
            requestLegacyStorage(LegacyStorageRequests.Kind.SAVE_QR, bitmap = bitmap)
        } else {
            appInstance.saveQrToGallery(bitmap = bitmap)
        }
    }

    private fun openBilibiliApp() {
        val candidates = listOf("tv.danmaku.bili", "com.bilibili.app.in")
        for (pkg in candidates) {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                startActivity(launch)
                return
            }
        }
        showSnackbar("未检测到 B 站客户端，请手动切到 B 站 App 扫一扫")
    }

    private fun saveManualCookie() {
        val raw = etManualCookie.text?.toString().orEmpty()
        val parsed = ConfigStore.parseCookieString(raw)
        if (parsed["SESSDATA"].isNullOrBlank()) {
            showSnackbar("Cookie 中缺少 SESSDATA，请粘贴完整请求头 Cookie")
            return
        }
        cancelQrLoginFlow()
        val seq = ++cookieVerifySeq
        btnSaveManualCookie.isEnabled = false
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                val api = BiliApiClient(parsed)
                try {
                    runCatching { api.verifyCookieNav(parsed) }.getOrNull()
                } finally {
                    api.close()
                }
            }
            btnSaveManualCookie.isEnabled = true
            if (seq != cookieVerifySeq || isFinishing || isDestroyed) return@launch
            if (res != null && res.isLogin) {
                appInstance.configStore.saveCookies(parsed)
                verifiedCookiesFingerprint = RecorderEngine.cookiesFingerprint(parsed)
                verifiedUname = res.uname
                verifiedMid = res.mid
                authStatusMsg = res.message
                cookieAuthState = CookieAuthState.VERIFIED
                etManualCookie.setText("")
                manualCookieExpanded = false
                renderManualCookieExpansion()
                updateDirtyBanner(appInstance.engine.snapshot.value)
                refreshCookieSummary(verifyOnline = false)
                showSnackbar("登录成功：${res.uname}")
            } else {
                showSnackbar(res?.message ?: "校验 Cookie 失败，请检查网络或重新复制")
            }
        }
    }

    private fun refreshFilesList() {
        val seq = ++filesRefreshSeq
        lastFilesRenderMs = System.currentTimeMillis()
        lifecycleScope.launch {
            val data = loadForRefresh("文件") {
                val xmlFiles = appInstance.engine.listRecordedFiles()
                val videoFiles = appInstance.engine.listRecordedVideos()
                val freeBytes = runCatching {
                    StatFs(appInstance.configStore.videoDir.absolutePath).availableBytes
                }.getOrDefault(-1L)
                Triple(xmlFiles, videoFiles, freeBytes)
            } ?: return@launch
            if (seq != filesRefreshSeq || selectedNavId != R.id.nav_files || isFinishing || isDestroyed) return@launch
            val (xmlFiles, videoFiles, freeBytes) = data
            tvStorageFree.text = if (freeBytes >= 0L) "可用 ${formatStorageSpace(freeBytes)}" else "可用 --"
            val active = appInstance.engine.snapshot.value.activeSessions
            lastActiveSessionCount = active.size
            lastRenderedActiveSummary = activeFilesSummary(active)
            renderFilesListContent(active, xmlFiles, videoFiles)
        }
    }

    private fun activeFilesSummary(sessions: List<ActiveSessionInfo>): String {
        val base = sessions.joinToString("|") {
            "${it.sessionKey}:${it.connected}:${it.danmakuCount}:${it.scCount}:${it.giftCount}:${it.stagingFileBytes}:" +
                "${it.danmakuSegmentCount}:${it.danmakuCurrentSegmentCount}:" +
                "${it.videoStateText}:${it.videoRecording}:${it.videoStagingFileName}:${it.videoSegmentCount}:${it.videoBytesWritten}:${it.videoSegmentBytes}"
        }
        val splitFlags = sessions.joinToString(",") { "${it.roomId}:${it.isCutting}:${it.videoReady}:${it.danmakuReady}:${it.lastError}" }
        return "$base##$splitFlags"
    }

    private fun renderFilesListContent(
        activeSessions: List<ActiveSessionInfo>,
        xmlFiles: List<RecordedFileInfo>,
        videoFiles: List<RecordedVideoInfo>,
    ) {
        filesContainer.removeAllViews()
        activeStagingTimerBindings.clear()
        renderedFileCardUpdaters.clear()

        val showVideo = fileTabMode == FileTabMode.VIDEO
        btnFilterDanmaku.text = "弹幕 XML (${xmlFiles.size})"
        btnFilterVideo.text = "直播视频 (${videoFiles.size})"

        syncingUiControls = true
        segFileFilter.check(if (showVideo) R.id.btnFilterVideo else R.id.btnFilterDanmaku)
        syncingUiControls = false

        val snapshot = appInstance.engine.snapshot.value
        val effectiveCfg = snapshot.activeConfig ?: appInstance.configStore.loadConfig()
        val blockedPaths = snapshot.videoRemuxPaths + pendingManualRemuxPaths

        val videoEntries = videoFiles.map { item ->
            BatchFileEntry(
                absolutePath = item.absolutePath,
                name = item.name,
                sizeBytes = item.sizeBytes,
                isVideo = true,
                videoFormat = item.format,
            )
        }
        val xmlEntries = xmlFiles.map { item ->
            BatchFileEntry(
                absolutePath = item.absolutePath,
                name = item.name,
                sizeBytes = item.sizeBytes,
                isVideo = false,
                videoFormat = null,
            )
        }
        val availableByPath = LinkedHashMap<String, BatchFileEntry>(videoEntries.size + xmlEntries.size)
        for (entry in videoEntries) availableByPath[entry.absolutePath] = entry
        for (entry in xmlEntries) availableByPath[entry.absolutePath] = entry

        fileBatches.updateSelection { selected ->
            for (item in selected.entries) {
                availableByPath[item.key]?.let(item::setValue)
            }
        }
        lastTotalRecordedFilesCount = availableByPath.size

        lastVisibleSelectableEntries = if (showVideo) {
            videoEntries.filter { it.absolutePath !in blockedPaths }
        } else {
            xmlEntries.filter { it.absolutePath !in blockedPaths }
        }

        searchableFiles = xmlFiles.map { File(it.absolutePath) }
        if (!fileSelectionMode) {
            activeSessions.filter { if (showVideo) it.videoEnabled else it.danmakuEnabled }.forEach { session ->
                filesContainer.addView(buildActiveStagingCard(session, showVideo, effectiveCfg.videoSplitSizeMb, snapshot.startedAtMs))
            }
        }

        if (showVideo) {
            for ((idx, item) in videoFiles.withIndex()) {
                val entry = videoEntries[idx]
                val file = File(item.absolutePath)
                addRecordedFileCard(
                    entry = entry,
                    file = file,
                    size = item.sizeBytes,
                    modifiedAt = item.modifiedAtMs,
                    userName = item.userName,
                    roomTitle = item.roomTitle,
                    videoFormat = item.format,
                    remuxing = file.absolutePath in blockedPaths,
                )
            }
        } else {
            for ((idx, item) in xmlFiles.withIndex()) {
                val entry = xmlEntries[idx]
                addRecordedFileCard(
                    entry = entry,
                    file = File(item.absolutePath),
                    size = item.sizeBytes,
                    modifiedAt = item.modifiedAtMs,
                    userName = item.userName,
                    roomTitle = item.roomTitle,
                    videoFormat = null,
                    remuxing = false,
                )
            }
        }

        if (filesContainer.childCount == 0) {
            filesContainer.addView(TextView(this).apply {
                text = if (showVideo) "暂无直播视频" else "暂无弹幕 XML"
                setTextColor(getColor(R.color.text_muted))
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(8, 48, 8, 48)
            })
        }

        updateFileSelectionUi()
    }

    private fun buildActiveStagingCard(
        session: ActiveSessionInfo,
        showVideo: Boolean,
        splitMb: Int,
        engineStartedAtMs: Long?,
    ): View {
        val card = layoutInflater.inflate(R.layout.item_active_staging_card, filesContainer, false)
        val tvTitle = card.findViewById<TextView>(R.id.tvStagingTitle)
        val tvRight = card.findViewById<TextView>(R.id.tvStagingRight)
        val tvDetail = card.findViewById<TextView>(R.id.tvStagingDetail)
        val pbSegment = card.findViewById<LinearProgressIndicator>(R.id.pbStagingSegment)
        val layoutActions = card.findViewById<View>(R.id.layoutStagingActions)
        val btnPrimary = card.findViewById<MaterialButton>(R.id.btnStagingPrimary)
        val btnSecondary = card.findViewById<MaterialButton>(R.id.btnStagingSecondary)

        activeStagingTimerBindings += Triple(session.roomId, showVideo, tvRight)

        val roomLabel = session.roomTitle.ifBlank { "房间 ${session.roomId}" }
        val fmtCount = NumberFormat.getIntegerInstance(Locale.US)
        val elapsedStr = formatElapsedHms(computeSessionElapsedSeconds(session, engineStartedAtMs))

        if (showVideo) {
            tvTitle.text = "${session.videoStateText.ifBlank { "正在录制" }} · ${session.userName}"
            tvRight.text = listOfNotNull(
                elapsedStr,
                formatBitrate(session.videoBitrateKbps).takeIf { session.videoRecording && session.videoBitrateKbps > 0 },
            ).joinToString(" · ")
            val segLabel = if (splitMb >= 1024) String.format(Locale.US, "%.2f GB", splitMb / 1024.0) else "$splitMb MB"
            tvDetail.text = listOfNotNull(
                roomLabel,
                "第 ${session.videoSegmentCount + 1} 段 · ${formatFileSize(session.videoSegmentBytes)} / $segLabel" +
                    (session.videoQualityLabel.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                "已完成 ${session.videoSegmentCount} 段 · 累计 ${formatFileSize(session.videoBytesWritten)}",
                session.videoLastError.takeIf { it.isNotBlank() }?.take(100),
            ).joinToString("\n")

            if (session.replayMinutes>0) {
                tvDetail.text = roomLabel+"\n弹幕全量保存 · 仅保留最近 "+session.replayMinutes+" 分钟视频"
                pbSegment.visibility = View.GONE
                layoutActions.visibility = View.GONE
            } else if (session.videoRecording) {
                pbSegment.visibility = View.VISIBLE
                val splitBytes = max(1L, splitMb.toLong() * 1024L * 1024L)
                pbSegment.progress = ((session.videoSegmentBytes.toDouble() / splitBytes) * 1000.0).toInt().coerceIn(0, 1000)
                layoutActions.visibility = View.VISIBLE
                btnSecondary.visibility = View.GONE
                btnPrimary.isEnabled = session.canCut(CutMode.VIDEO_ONLY)
                btnPrimary.text = if (session.isCutting) "正在切段…" else "立即截断生成此段"
                btnPrimary.setOnClickListener {
                    performCutSession(session.roomId, CutMode.VIDEO_ONLY, fromFilesTab = true)
                }
            } else {
                pbSegment.visibility = View.GONE
                layoutActions.visibility = View.GONE
            }
        } else {
            tvTitle.text = if (session.connected) {
                "弹幕已连接 · ${session.userName}"
            } else {
                "弹幕重连中 (#${session.reconnectCount}) · ${session.userName}"
            }
            tvRight.text = "$elapsedStr · 实时缓存"
            val countLine = if (session.danmakuSegmentCount > 0) {
                "第 ${session.danmakuSegmentCount + 1} 段 · 本段 ${fmtCount.format(session.danmakuCurrentSegmentCount)} 条 · " +
                    "已切出 ${session.danmakuSegmentCount} 段 · 累计 ${fmtCount.format(session.danmakuCount)} 条"
            } else {
                "已收 ${fmtCount.format(session.danmakuCount)} 条 · SC ${session.scCount} · 礼物 ${fmtCount.format(session.giftCount)} · ${formatFileSize(session.stagingFileBytes)}"
            }
            tvDetail.text = listOfNotNull(
                roomLabel,
                countLine,
                if (session.replayMinutes>0) "回溯期间全量保留弹幕，支持导出快照" else "录制中可随时切段或导出快照，下播/停止后自动收尾",
                session.lastError.takeIf { it.isNotBlank() }?.take(100),
            ).joinToString("\n")
            pbSegment.visibility = View.GONE
            layoutActions.visibility = View.VISIBLE
            btnPrimary.visibility = if (session.replayMinutes>0) View.GONE else View.VISIBLE
            btnPrimary.isEnabled = session.canCut(CutMode.DANMAKU_SPLIT)
            btnPrimary.text = if (session.isCutting) "正在切段…" else "切段生成 XML"
            btnPrimary.setOnClickListener {
                performCutSession(session.roomId, CutMode.DANMAKU_SPLIT, fromFilesTab = true)
            }
            btnSecondary.visibility = View.VISIBLE
            btnSecondary.isEnabled = session.canCut(CutMode.DANMAKU_SNAPSHOT)
            btnSecondary.text = "导出快照"
            btnSecondary.setOnClickListener {
                performCutSession(session.roomId, CutMode.DANMAKU_SNAPSHOT, fromFilesTab = true)
            }
        }
        return card
    }

    private fun addRecordedFileCard(
        entry: BatchFileEntry,
        file: File,
        size: Long,
        modifiedAt: Long,
        userName: String,
        roomTitle: String,
        videoFormat: String?,
        remuxing: Boolean,
    ) {
        val card = layoutInflater.inflate(R.layout.item_xml_file_card, filesContainer, false)
        val cardRoot = card.findViewById<MaterialCardView>(R.id.cardFileRoot)
        val cbSelect = card.findViewById<MaterialCheckBox>(R.id.cbFileSelect)
        val layoutTile = card.findViewById<View>(R.id.layoutFileTile)
        val tvFormatBadge = card.findViewById<TextView>(R.id.tvFileFormatBadge)
        val pbRemux = card.findViewById<LinearProgressIndicator>(R.id.pbFileRemuxIndet)
        val tvTitle = card.findViewById<TextView>(R.id.tvFileTitle)
        val tvMeta = card.findViewById<TextView>(R.id.tvFileMeta)
        val sparkline = card.findViewById<MiniSparklineView>(R.id.miniSparkline)
        val btnRecap = card.findViewById<MaterialButton>(R.id.btnFileRecap)
        val btnMore = card.findViewById<MaterialButton>(R.id.btnFileMore)
        val layoutActions = card.findViewById<View>(R.id.layoutFileActions)
        val tvRemuxing = card.findViewById<TextView>(R.id.tvFileRemuxing)
        val btnPrimary = card.findViewById<MaterialButton>(R.id.btnFilePrimary)
        val btnSecondary = card.findViewById<MaterialButton>(R.id.btnFileSecondary)

        layoutTile.clipToOutline = true

        val fmtDate = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        val isVideo = videoFormat != null
        val isFlv = videoFormat == "flv"
        val isMp4 = videoFormat == "mp4"

        tvFormatBadge.text = (videoFormat ?: "xml").uppercase(Locale.ROOT)
        when {
            remuxing -> {
                layoutTile.backgroundTintList = ColorStateList.valueOf(getColor(R.color.bg_surface_3))
                tvFormatBadge.setTextColor(getColor(R.color.text_secondary))
                pbRemux.visibility = View.VISIBLE
            }
            isFlv -> {
                layoutTile.backgroundTintList = ColorStateList.valueOf(getColor(R.color.status_amber_bg))
                tvFormatBadge.setTextColor(getColor(R.color.status_amber))
                pbRemux.visibility = View.GONE
            }
            isMp4 -> {
                layoutTile.backgroundTintList = ColorStateList.valueOf(getColor(R.color.color_primary_container))
                tvFormatBadge.setTextColor(getColor(R.color.color_on_primary_container))
                pbRemux.visibility = View.GONE
            }
            else -> {
                layoutTile.backgroundTintList = ColorStateList.valueOf(getColor(R.color.color_secondary_container))
                tvFormatBadge.setTextColor(getColor(R.color.color_on_secondary_container))
                pbRemux.visibility = View.GONE
            }
        }

        val cleanTitle = roomTitle.ifBlank { userName }.ifBlank { file.nameWithoutExtension }
        tvTitle.text = cleanTitle
        tvMeta.text = listOfNotNull(
            userName.takeIf { it.isNotBlank() && it != cleanTitle },
            fmtDate.format(Date(modifiedAt)),
            formatFileSize(size),
        ).joinToString(" · ")
        btnRecap.isVisible = !isVideo && !remuxing
        if (!isVideo && !fileSelectionMode) {
            sparkline.isVisible = true
            sparkline.bind(file, size, modifiedAt)
            sparkline.setOnClickListener { openXmlAnalysisFile(file) }
        }

        if (remuxing) {
            btnMore.isEnabled = false
            btnMore.alpha = 0.35f
            tvRemuxing.visibility = View.VISIBLE
            btnPrimary.visibility = View.GONE
            btnSecondary.visibility = View.GONE
        } else {
            tvRemuxing.visibility = View.GONE
            btnMore.isEnabled = true
            btnMore.alpha = 1.0f
            btnPrimary.visibility = View.VISIBLE
            btnSecondary.visibility = View.VISIBLE

            if (isVideo) {
                btnPrimary.text = if (isFlv) "转 MP4" else "存相册"
                btnPrimary.setIconResource(if (isFlv) R.drawable.ic_convert else R.drawable.ic_export)
                btnPrimary.setOnClickListener {
                    if (isFlv) remuxRecordedVideo(file) else exportRecordedFile(file, true)
                }
                btnSecondary.text = if (isFlv) "导出" else "分享"
                btnSecondary.setIconResource(if (isFlv) R.drawable.ic_export else R.drawable.ic_share)
                btnSecondary.setOnClickListener {
                    if (isFlv) exportRecordedFile(file, true) else shareRecordedFile(file, true)
                }
            } else {
                btnPrimary.setOnClickListener { openXmlAnalysisFile(file) }
                btnSecondary.setOnClickListener { openXmlAnalysisFile(file, clip = true) }
                btnRecap.setOnClickListener { openXmlAnalysisFile(file, recap = true) }
            }

            btnMore.setOnClickListener {
                showFileMenuSheet(file, cleanTitle, size, isVideo)
            }
        }

        val density = resources.displayMetrics.density
        fun applyCardSelectionVisual() {
            if (fileSelectionMode) {
                val checked = fileBatches.isSelected(entry.absolutePath)
                cbSelect.visibility = View.VISIBLE
                cbSelect.isChecked = checked
                cbSelect.isEnabled = !batchOperationRunning && (!remuxing || checked)
                cbSelect.alpha = if (remuxing) 0.35f else 1.0f
                cardRoot.strokeColor = getColor(if (checked) R.color.color_primary else R.color.border_subtle)
                cardRoot.strokeWidth = ((if (checked) 2f else 1f) * density).toInt().coerceAtLeast(1)
                cardRoot.setCardBackgroundColor(getColor(if (checked) R.color.bg_surface_2 else R.color.bg_surface))
                btnMore.visibility = View.GONE
                layoutActions.visibility = if (remuxing) View.VISIBLE else View.GONE
            } else {
                cbSelect.visibility = View.GONE
                cardRoot.strokeColor = getColor(R.color.border_subtle)
                cardRoot.strokeWidth = (1f * density).toInt().coerceAtLeast(1)
                cardRoot.setCardBackgroundColor(getColor(R.color.bg_surface))
                btnMore.visibility = View.VISIBLE
                layoutActions.visibility = View.VISIBLE
            }
        }
        applyCardSelectionVisual()
        renderedFileCardUpdaters += ::applyCardSelectionVisual

        if (fileSelectionMode) {
            cardRoot.setOnLongClickListener(null)
            cardRoot.setOnClickListener {
                if (batchOperationRunning) return@setOnClickListener
                val busy = remuxing || (entry.isVideo && appInstance.engine.isVideoRemuxing(file))
                if (busy && !fileBatches.isSelected(entry.absolutePath)) {
                    showSnackbar("该文件正在封装 MP4，暂不可选")
                    return@setOnClickListener
                }
                fileBatches.updateSelection { selected ->
                    if (selected.remove(entry.absolutePath) == null) selected[entry.absolutePath] = entry
                }
                applyCardSelectionVisual()
                updateFileSelectionUi()
            }
        } else {
            if (isVideo && !remuxing) cardRoot.setOnClickListener { playVideoFile(file) }
            if (!remuxing) {
                cardRoot.setOnLongClickListener {
                    enterFileSelectionMode(initialEntry = entry)
                    true
                }
                for (child in listOf(sparkline, btnPrimary, btnSecondary, btnRecap, btnMore)) {
                    child.setOnLongClickListener { cardRoot.performLongClick() }
                }
            } else {
                cardRoot.setOnLongClickListener(null)
            }
        }

        filesContainer.addView(card)
    }

    private fun invalidateVisibleFileEntries() {
        lastVisibleSelectableEntries = emptyList()
        renderedFileCardUpdaters.clear()
        activeStagingTimerBindings.clear()
        filesContainer.removeAllViews()
        updateFileSelectionUi()
    }

    private fun enterFileSelectionMode(initialEntry: BatchFileEntry?) {
        if (batchOperationRunning || lastTotalRecordedFilesCount == 0) return
        fileSelectionMode = true
        fileBatches.updateSelection {
            it.clear()
            if (initialEntry != null) it[initialEntry.absolutePath] = initialEntry
        }
        invalidateVisibleFileEntries()
        refreshFilesList()
    }

    private fun exitFileSelectionMode(refresh: Boolean = true) {
        if (batchOperationRunning) return
        dismissBatchSnackbar()
        fileSelectionMode = false
        invalidateVisibleFileEntries()
        if (refresh) refreshFilesList()
    }

    private fun updateFileSelectionUi() {
        val onFilesTab = selectedNavId == R.id.nav_files
        val canSelect = onFilesTab && lastTotalRecordedFilesCount > 0
        val activeBatch = onFilesTab && fileSelectionMode
        fileSelectionBackCallback.isEnabled = activeBatch

        btnToggleFileSelect.visibility = if (canSelect || activeBatch) View.VISIBLE else View.GONE
        btnToggleFileSelect.isEnabled = !batchOperationRunning
        btnToggleFileSelect.text = if (activeBatch) "完成" else "多选"

        tvStorageFree.isEnabled = !batchOperationRunning
        findViewById<View>(R.id.quickSearch).isEnabled = !activeBatch
        btnFilterDanmaku.isEnabled = !batchOperationRunning
        btnFilterVideo.isEnabled = !batchOperationRunning

        cardFileBatchHeader.visibility = if (activeBatch) View.VISIBLE else View.GONE
        layoutFileBatchBar.visibility = if (activeBatch) View.VISIBLE else View.GONE

        if (!activeBatch) return

        val batch = fileBatches.state.value
        val selected = selectedFileItems
        tvBatchSelectSummary.text = when {
            batch.running -> {
                val action = if (batch.kind == FileBatchKind.DELETE) "删除" else "导出"
                "正在$action (${batch.processed}/${batch.total})…"
            }
            batchOperationRunning -> "等待存储权限…"
            else -> FileBatchHelper.formatSelectionSummary(selected.values, ::formatFileSize)
        }
        pbBatchProgress.isVisible = batch.running
        if (batch.running) {
            pbBatchProgress.isIndeterminate = false
            pbBatchProgress.max = batch.total
            pbBatchProgress.progress = batch.processed
        }
        val allTabSelected = FileBatchHelper.isCurrentTabAllSelected(
            lastVisibleSelectableEntries.map { it.absolutePath },
            selected.keys,
        )
        btnBatchSelectAll.isEnabled = !batchOperationRunning && lastVisibleSelectableEntries.isNotEmpty()
        btnBatchSelectAll.text = if (allTabSelected) "取消全选" else "全选本页"

        val selectedCount = selected.size
        val hasSelection = selectedCount > 0 && !batchOperationRunning
        btnBatchExport.isEnabled = hasSelection
        btnBatchShare.isEnabled = hasSelection
        btnBatchDelete.isEnabled = hasSelection
    }

    private fun needsLegacyStoragePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    private fun requestLegacyStorage(
        kind: LegacyStorageRequests.Kind,
        entries: List<BatchFileEntry> = emptyList(),
        bitmap: Bitmap? = null,
        assSource: File? = null,
    ) {
        val requests = appInstance.legacyStorageRequests
        try {
            if (!requests.begin(kind, entries, bitmap, assSource)) return
            updateFileSelectionUi()
            legacyStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } catch (err: Exception) {
            runCatching {
                requests.consume()?.let { consumed ->
                    consumed.qr?.delete()
                    consumed.assFile?.let { f ->
                        f.delete()
                        f.parentFile?.delete()
                    }
                }
            }
            updateFileSelectionUi()
            showSnackbar("无法请求存储权限：${err.message}")
        }
    }

    private fun batchExportFiles(entries: List<BatchFileEntry>) {
        if (entries.isEmpty() || batchOperationRunning) return
        if (needsLegacyStoragePermission()) {
            requestLegacyStorage(LegacyStorageRequests.Kind.BATCH_EXPORT, entries)
        } else {
            startFileBatch(FileBatchKind.EXPORT, entries)
        }
    }

    private fun startFileBatch(kind: FileBatchKind, entries: List<BatchFileEntry>) {
        if (fileBatches.start(kind, entries) != null) updateFileSelectionUi()
    }

    private fun renderFileBatch(batch: FileBatchState) {
        val completion = batch.completion
        if (completion != null && fileBatches.consumeCompletion(completion)) {
            if (!fileSelectionMode) dismissBatchSnackbar()
            invalidateVisibleFileEntries()
            refreshFilesList()
            val blocked = batch.failed.count { it.busy }
            val missing = batch.failed.count { it.missing }
            val skippedText = buildString {
                if (blocked > 0) append(" · $blocked 个正在封装或被占用")
                if (missing > 0) append(" · $missing 个文件已不存在")
            }
            val message = when {
                completion.cancelled -> "批量操作已取消，已处理 ${batch.processed} 个"
                batch.kind == FileBatchKind.DELETE -> {
                    if (batch.failed.isEmpty()) "已删除 ${batch.succeeded.size} 个文件"
                    else "已删除 ${batch.succeeded.size} 个，失败 ${batch.failed.size} 个"
                }
                else -> FileBatchHelper.formatBatchExportResult(
                    batch.succeeded.count { it.isMp4 },
                    batch.succeeded.count { it.isFlv },
                    batch.succeeded.count { !it.isVideo },
                    batch.failed.size,
                    batch.failed.firstOrNull { !it.busy && !it.missing }?.message.orEmpty(),
                )
            }
            showSnackbar(message + skippedText)
        }
        renderedFileCardUpdaters.forEach { it() }
        updateFileSelectionUi()
    }

    private fun batchShareFiles(entries: List<BatchFileEntry>) {
        val busy = entries.filter { entry ->
            entry.isVideo && (entry.absolutePath in pendingManualRemuxPaths ||
                appInstance.engine.isVideoRemuxing(File(entry.absolutePath)))
        }.toSet()
        val valid = entries.filter { it !in busy && File(it.absolutePath).isFile }
        if (valid.isEmpty()) {
            showSnackbar(if (busy.isEmpty()) "选中的文件已不可用" else "请等待 MP4 封装完成后再分享")
            refreshFilesList()
            return
        }
        if (!FileBatchHelper.canShareFileCount(valid.size)) {
            showSnackbar("单次分享文件过多，请分批分享")
            return
        }

        val title = FileBatchHelper.formatShareChooserTitle(valid)
        try {
            val uris = ArrayList(valid.map { FileProvider.getUriForFile(this, "$packageName.fileprovider", File(it.absolutePath)) })
            if (!FileBatchHelper.fitsSharePayload(uris.map(Uri::toString))) {
                showSnackbar("单次分享文件过多，请分批分享")
                return
            }
            val (intentType, distinctMimes) = FileBatchHelper.computeShareMime(valid)
            val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = intentType
                if (distinctMimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, distinctMimes.toTypedArray())
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
                else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, title)
                clipData = ClipData.newRawUri(valid.first().name, uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, title))
            val missing = entries.size - valid.size - busy.size
            val skipped = listOfNotNull(
                busy.size.takeIf { it > 0 }?.let { "$it 个正在封装的文件" },
                missing.takeIf { it > 0 }?.let { "$it 个已不存在的文件" },
            )
            if (skipped.isNotEmpty()) {
                Toast.makeText(this, "已跳过 ${skipped.joinToString("、")}", Toast.LENGTH_LONG).show()
            }
        } catch (_: ActivityNotFoundException) {
            showSnackbar("没有找到可接收这些文件的应用")
        } catch (_: TransactionTooLargeException) {
            showSnackbar("单次分享文件过多，请分批分享")
        } catch (err: RuntimeException) {
            showSnackbar("分享失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun batchDeleteFiles(entries: List<BatchFileEntry>) {
        if (!batchOperationRunning) startFileBatch(FileBatchKind.DELETE, entries)
    }

    private fun showFileMenuSheet(
        file: File,
        title: String,
        size: Long,
        isVideo: Boolean,
    ) {
        val extLabel = file.extension.uppercase(Locale.ROOT).ifBlank { "FILE" }
        val items = mutableListOf<SheetHelper.ActionItem>()
        if (!isVideo) {
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_export,
                label = "导出 XML",
            ) { exportRecordedFile(file, false) }
            items += SheetHelper.ActionItem(R.drawable.ic_lan_transfer, "局域网单场分享") {
                if (LanConnectService.active) {
                    showSnackbar("请先断开当前共享，再选择单场")
                } else {
                    startActivity(Intent(this, ConnectActivity::class.java).putExtra(LanConnectService.SINGLE_XML, file.name))
                }
            }
            items += SheetHelper.ActionItem(
                iconRes = R.drawable.ic_convert,
                label = "一键转 ASS 字幕",
            ) {
                openAssExportForFile(file, preloadedDoc = null, clipMoment = null)
            }
        }
        items += listOf(
            SheetHelper.ActionItem(
                iconRes = R.drawable.ic_share,
                label = "分享",
            ) {
                shareRecordedFile(file, isVideo)
            },
            SheetHelper.ActionItem(
                iconRes = R.drawable.ic_open_external,
                label = if (isVideo) "播放" else "用其他应用打开",
            ) {
                if (isVideo) playVideoFile(file) else openXmlExternal(file)
            },
        )
        items += SheetHelper.ActionItem(
            iconRes = R.drawable.ic_delete,
            label = "删除文件",
            destructive = true,
        ) {
            showConfirmSheet(
                title = "删除这个 $extLabel 文件？",
                message = "${file.name}（${formatFileSize(size)}）删除后无法恢复。",
                confirmText = "删除",
                destructive = true,
            ) {
                lifecycleScope.launch {
                    val deleted = if (isVideo) appInstance.engine.deleteRecordedVideo(file)
                    else withContext(Dispatchers.IO) { com.mumaomeme.bilidanmaku.core.PocketSession.delete(file) }
                    showSnackbar(if (deleted) "已删除 ${file.name}" else "删除失败")
                    refreshFilesList()
                }
            }
        }

        SheetHelper.showActionSheet(
            context = this,
            title = title,
            subtitle = file.name,
            items = items,
        )
    }

    private fun remuxRecordedVideo(file: File) {
        val path = file.absolutePath
        if (!pendingManualRemuxPaths.add(path)) {
            showSnackbar("该视频正在 MP4 封装中")
            return
        }
        refreshFilesList()
        lifecycleScope.launch {
            try {
                showSnackbar("已加入后台 MP4 封装队列（原 FLV 将保留）")
                val result = appInstance.engine.remuxFlvToMp4(file, deleteSource = false)
                showSnackbar("已转为 ${result.name}（原 FLV 已保留）")
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                showSnackbar("封装失败：${err.message}")
            } finally {
                pendingManualRemuxPaths.remove(path)
                refreshFilesList()
            }
        }
    }

    private fun exportRecordedFile(file: File, isVideo: Boolean) {
        val entry = BatchFileEntry(file.absolutePath, file.name, file.length(), isVideo)
        if (needsLegacyStoragePermission()) {
            requestLegacyStorage(LegacyStorageRequests.Kind.EXPORT, listOf(entry))
        } else {
            appInstance.exportOneRecording(entry)
        }
    }

    private fun shareRecordedFile(file: File, isVideo: Boolean) {
        batchShareFiles(listOf(BatchFileEntry(file.absolutePath, file.name, file.length(), isVideo)))
    }

    private fun openXmlExternal(file: File) {
        if (!file.isFile) {
            showSnackbar("文件不存在")
            return
        }
        openRecording(file, "text/xml", "没有可直接打开 XML 的应用")
    }

    private fun playVideoFile(file: File) {
        if (!file.isFile) {
            showSnackbar("文件不存在")
            return
        }
        openRecording(file, MediaExportHelper.videoMimeType(file), "没有可播放 ${file.extension.uppercase(Locale.ROOT)} 的应用")
    }

    private fun openRecording(file: File, mime: String, missing: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: ActivityNotFoundException) {
            showSnackbar(missing)
        } catch (e: RuntimeException) {
            showSnackbar("无法打开文件：${e.message}")
        }
    }

    private fun openXmlAnalysisFile(file: File, clip: Boolean = false, recap: Boolean = false) {
        if (!file.isFile) {
            showSnackbar("文件不存在")
            return
        }
        DanmakuSheets.showXmlAnalysisSheet(
            openClip = clip,
            openRecap = recap,
            activity = this,
            file = file,
            rawSnippetLoader = { readXmlSnippet(file) },
            savePocket = ::savePocketFiles,
            fetcher = appInstance.emoteFetcher,
            onCopySummary = { summary ->
                if (copyClip(ClipData.newPlainText("高能时刻清单", summary))) showSnackbar("已复制高能时刻清单")
            },
            onOpenAssExport = { doc, clipMoment ->
                openAssExportForFile(file, preloadedDoc = doc, clipMoment = clipMoment)
            },
            onDialogTracked = { confirmationDialogs.add(it) },
            onDialogClosed = { confirmationDialogs.remove(it) },
        )
    }

    private fun openAssExportForFile(
        file: File,
        preloadedDoc: DanmakuDocument?,
        clipMoment: HighlightMoment?,
    ) {
        if (!file.isFile) {
            showSnackbar("文件不存在")
            return
        }
        DanmakuSheets.showAssExportSheet(
            activity = this,
            file = file,
            preloadedDoc = preloadedDoc,
            clipMoment = clipMoment,
            emoteFetcher = appInstance.emoteFetcher,
            onExportFile = { outFile, result ->
                exportGeneratedAssFile(outFile, result)
            },
            onShareFile = { outFile, result ->
                shareGeneratedAssFile(outFile, result)
            },
            onFeedback = { showSnackbar(it) },
            onDialogTracked = { confirmationDialogs.add(it) },
            onDialogClosed = { confirmationDialogs.remove(it) },
        )
    }

    private fun exportGeneratedAssFile(outFile: File, result: AssConvertResult) {
        if (needsLegacyStoragePermission()) {
            requestLegacyStorage(LegacyStorageRequests.Kind.EXPORT_ASS, assSource = outFile)
            return
        }
        lifecycleScope.launch {
            val msg = try {
                val savedPath = withContext(Dispatchers.IO) {
                    MediaExportHelper.exportAssToDownloads(this@MainActivity, outFile)
                }
                val total = result.commentCount + result.scCount
                val emoteSuffix = if (result.renderedVectorEmoteCount > 0) {
                    " · 含 ${result.renderedVectorEmoteCount} 个矢量表情"
                } else {
                    ""
                }
                "已导出 $total 条弹幕至 $savedPath$emoteSuffix"
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                "导出 ASS 失败：${err.message}"
            }
            showSnackbar(msg)
        }
    }

    private fun shareGeneratedAssFile(outFile: File, result: AssConvertResult) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = MediaExportHelper.ASS_SHARE_MIME_TYPE
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, outFile.name)
                clipData = ClipData.newRawUri(outFile.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享 ASS 弹幕字幕"))
            val total = result.commentCount + result.scCount
            val emoteNote = if (result.renderedVectorEmoteCount > 0) "（含 ${result.renderedVectorEmoteCount} 个矢量表情）" else ""
            Toast.makeText(this, "已生成 ${outFile.name}（$total 条弹幕$emoteNote）", Toast.LENGTH_SHORT).show()
        } catch (_: ActivityNotFoundException) {
            showSnackbar("没有找到可接收 ASS 字幕的应用")
        } catch (err: RuntimeException) {
            showSnackbar("分享失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun readXmlSnippet(file: File): String {
        val headLines = mutableListOf<String>()
        var hasMoreThan45 = false
        file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            var count = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (count < 45) {
                    headLines.add(line)
                } else {
                    hasMoreThan45 = true
                    break
                }
                count += 1
            }
        }
        return if (!hasMoreThan45) {
            headLines.joinToString("\n")
        } else {
            val tailLines = readTailUtf8Lines(file, maxLines = 15, maxBytes = 16384)
            val head = headLines.take(25).joinToString("\n")
            val tail = tailLines.joinToString("\n")
            val sizeKb = String.format(Locale.US, "%.1f KB", file.length() / 1024.0)
            "$head\n\n... (文件共 $sizeKb，仅预览首 25 行与末 ${tailLines.size} 行) ...\n\n$tail"
        }
    }

    private fun readTailUtf8Lines(file: File, maxLines: Int, maxBytes: Int): List<String> {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen <= 0L) return emptyList()
            val startPos = max(0L, fileLen - maxBytes.toLong())
            val len = (fileLen - startPos).toInt()
            val buf = ByteArray(len)
            raf.seek(startPos)
            raf.readFully(buf)
            var text = String(buf, StandardCharsets.UTF_8)
            if (startPos > 0L) {
                val firstNl = text.indexOf('\n')
                if (firstNl >= 0 && firstNl + 1 < text.length) {
                    text = text.substring(firstNl + 1)
                }
            }
            val lines = text.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
            return if (lines.size <= maxLines) lines else lines.takeLast(maxLines)
        }
    }

    private fun showVideoQualitySheet() {
        val current = appInstance.configStore.loadConfig()
        val hasLogin = !appInstance.configStore.loadCookies()["SESSDATA"].isNullOrBlank()
        val choices = listOf(10000, 400, 250, 150, 80).map { qn ->
            val hint = buildString {
                append(qn)
                if (!hasLogin && qn >= 400) append(" · 建议登录")
            }
            SheetHelper.ChoiceItem(
                value = qn,
                iconRes = R.drawable.ic_video,
                label = videoQualityName(qn),
                hint = hint,
            )
        }
        SheetHelper.showSingleChoiceSheet(
            context = this,
            title = "视频清晰度",
            subtitle = "实际清晰度以 B 站返回的线路为准" + if (hasLogin) "" else " · 匿名通常降为超清",
            choices = choices,
            selectedValue = current.videoQualityQn,
        ) { pickedQn ->
            updateConfigImmediate { copy(videoQualityQn = pickedQn) }
        }
    }

    private fun persistConfigSafely(updated: AppConfig): Boolean {
        val result = appInstance.configStore.trySaveConfig(updated)
        if (result.isFailure) {
            appInstance.logger.error("UI", "Failed to persist config", result.exceptionOrNull())
            syncAllControlsFromConfig(appInstance.configStore.loadConfig())
            renderRoomsList()
            showSnackbar("保存失败，请检查手机剩余存储空间")
            return false
        }
        return true
    }

    private fun updateConfigImmediate(
        refreshServiceLocks: Boolean = false,
        showSaveFeedback: Boolean = true,
        transform: AppConfig.() -> AppConfig,
    ) {
        val current = appInstance.configStore.loadConfig()
        val updated = current.transform()
        if (updated != current) {
            if (!persistConfigSafely(updated)) return
            if (refreshServiceLocks && appInstance.engine.isRunning()) {
                RecorderForegroundService.refreshLocks(this)
            }
            updateDirtyBanner(appInstance.engine.snapshot.value)
            syncAllControlsFromConfig(updated)
            if (updated.recordDanmaku != current.recordDanmaku || updated.recordVideo != current.recordVideo ||
                updated.replayMinutes != current.replayMinutes) {
                renderRoomsList()
            }
            if (showSaveFeedback) {
                showSavedSnackbar()
            }
        } else {
            syncAllControlsFromConfig(updated)
        }
    }

    private fun commitNumericSettingsIfChanged(showFeedback: Boolean) {
        val cur = appInstance.configStore.loadConfig()
        val split = etVideoSplitMb.text?.toString()?.toIntOrNull()?.coerceIn(100, 16384) ?: cur.videoSplitSizeMb
        val minFree = etVideoMinFreeMb.text?.toString()?.toIntOrNull()?.coerceIn(256, 102400) ?: cur.videoMinFreeMb
        val poll = etPollInterval.text?.toString()?.toIntOrNull()?.coerceIn(5, 600) ?: cur.pollIntervalSec
        val liveCheck = etLiveCheckInterval.text?.toString()?.toIntOrNull()?.coerceIn(5, 300) ?: cur.liveCheckIntervalSec

        val updated = cur.copy(
            videoSplitSizeMb = split,
            videoMinFreeMb = minFree,
            pollIntervalSec = poll,
            liveCheckIntervalSec = liveCheck,
        )
        val changed = updated != cur
        if (changed) {
            if (!persistConfigSafely(updated)) return
            updateDirtyBanner(appInstance.engine.snapshot.value)
        }
        syncAllControlsFromConfig(updated)
        if (changed && showFeedback) {
            showSavedSnackbar()
        }
    }

    private fun updateQualityLink(cfg: AppConfig) {
        paramsSheet.child<View>(R.id.btnUnlockQuality).isVisible = cfg.recordVideo && cfg.videoQualityQn >= 400 &&
            cookieAuthState in listOf(CookieAuthState.ANONYMOUS, CookieAuthState.INVALID)
    }

    private fun syncAllControlsFromConfig(cfgOverride: AppConfig? = null) {
        val cfg = cfgOverride ?: appInstance.configStore.loadConfig()
        syncingUiControls = true

        val rolling = cfg.recordVideo && cfg.replayMinutes > 0
        val qualityShort = videoQualityName(cfg.videoQualityQn)
        swQuickDanmaku.isChecked = cfg.recordDanmaku || rolling
        swQuickDanmaku.isEnabled = !rolling
        swQuickDanmaku.text = if (rolling) "弹幕 XML · 全量保留" else "弹幕 XML"
        swQuickVideo.isChecked = cfg.recordVideo
        layoutVideoFormatRow.isVisible = cfg.recordVideo
        segQuickFormat.isVisible = !rolling
        segQuickFormat.check(if (cfg.videoOutputFormat == "mp4") R.id.btnQuickFmtMp4 else R.id.btnQuickFmtFlv)
        segReplay.check(when (cfg.replayMinutes) {
            3 -> R.id.btnReplay3
            5 -> R.id.btnReplay5
            else -> R.id.btnFull
        })
        btnQuickQuality.text = "清晰度 · $qualityShort"
        btnParams.text = when {
            rolling -> "$qualityShort · 回溯 ${cfg.replayMinutes} 分钟"
            cfg.recordVideo -> "$qualityShort · ${cfg.videoOutputFormat.uppercase(Locale.ROOT)} · 全量"
            cfg.recordDanmaku -> "仅弹幕"
            else -> "选择录制内容"
        }
        updateQualityLink(cfg)

        // Settings form
        swRecordSc.isChecked = cfg.recordSc
        swRecordGifts.isChecked = cfg.recordGifts
        swRecordGuard.isChecked = cfg.recordGuardAsGift
        tvVideoQualityVal.text = "$qualityShort ${cfg.videoQualityQn}"

        val isMp4Mode = cfg.videoOutputFormat == "mp4" && !rolling
        swKeepFlvAfterRemux.isChecked = cfg.videoKeepFlvAfterRemux
        swKeepFlvAfterRemux.isEnabled = isMp4Mode
        rowKeepFlv.alpha = if (isMp4Mode) 1.0f else 0.45f

        swVideoWifiOnly.isChecked = cfg.videoWifiOnly
        swAutoStop.isChecked = cfg.autoStopAfterLive
        swWakeLockWait.isChecked = cfg.wakeLockWhileWaiting

        setTextIfNotFocused(etVideoSplitMb, cfg.videoSplitSizeMb.toString())
        setTextIfNotFocused(etVideoMinFreeMb, cfg.videoMinFreeMb.toString())
        setTextIfNotFocused(etPollInterval, cfg.pollIntervalSec.toString())
        setTextIfNotFocused(etLiveCheckInterval, cfg.liveCheckIntervalSec.toString())

        val themeBtnId = when (uiPrefs.getThemeMode()) {
            UiPreferences.ThemeMode.LIGHT -> R.id.btnThemeLight
            UiPreferences.ThemeMode.DARK -> R.id.btnThemeDark
            UiPreferences.ThemeMode.SYSTEM -> R.id.btnThemeSystem
        }
        segThemeMode.check(themeBtnId)

        syncingUiControls = false
    }

    private fun setTextIfNotFocused(edit: TextInputEditText, value: String) {
        if (!edit.hasFocus() && edit.text?.toString() != value) {
            edit.setText(value)
        }
    }

    private fun showConfirmSheet(
        title: String,
        message: String,
        confirmText: String,
        destructive: Boolean,
        onConfirm: () -> Unit,
    ) {
        val dialog = SheetHelper.showConfirmSheet(this, title, message, confirmText, destructive, onConfirm)
        confirmationDialogs.add(dialog)
        dialog.setOnDismissListener { confirmationDialogs.remove(dialog) }
    }

    private fun parseLogLevel(line: String): String? {
        val m = LOG_LINE_REGEX.matchEntire(line) ?: return null
        return m.groupValues[2].let { if (it == "WARNING") "WARN" else it }
    }

    private fun showDiagnosticLogsSheet() {
        if (diagnosticLogsDialog?.isShowing == true) return
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_Bili_BottomSheetDialog)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_diagnostic_logs, null)
        val cgLevel = view.findViewById<ChipGroup>(R.id.cgDiagLogLevel)
        val btnCopy = view.findViewById<MaterialButton>(R.id.btnDiagCopyLogs)
        val btnShare = view.findViewById<MaterialButton>(R.id.btnDiagShareLogs)
        val btnClear = view.findViewById<MaterialButton>(R.id.btnDiagClearLogs)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnDiagLogClose)
        val svConsole = view.findViewById<NestedScrollView>(R.id.svDiagLogConsole)
        val tvConsole = view.findViewById<TextView>(R.id.tvDiagLogs)
        val swAutoScroll = view.findViewById<MaterialSwitch>(R.id.swDiagLogAutoScroll)

        diagCrash = appInstance.crashLog.read()?.let { "【上次崩溃】\n$it\n\n【运行日志】\n" }
        if (diagCrash != null) swAutoScroll.isChecked = false
        cgLevel.check(
            when (logFilter) {
                LogFilter.WARN -> R.id.chipDiagLogWarn
                LogFilter.ERROR -> R.id.chipDiagLogError
                LogFilter.ALL -> R.id.chipDiagLogAll
            }
        )
        cgLevel.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: R.id.chipDiagLogAll
            logFilter = when (id) {
                R.id.chipDiagLogWarn -> LogFilter.WARN
                R.id.chipDiagLogError -> LogFilter.ERROR
                else -> LogFilter.ALL
            }
            renderDiagnosticLogsContent(latestLogs)
        }
        btnCopy.setOnClickListener {
            val logs = diagnosticLogsForExport() ?: return@setOnClickListener
            if (!copyClip(ClipData.newPlainText("bili_danmaku_logs", logs))) return@setOnClickListener
            Toast.makeText(this, "已复制诊断日志", Toast.LENGTH_SHORT).show()
        }
        btnShare.setOnClickListener {
            val logs = diagnosticLogsForExport() ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "口袋切片机诊断日志")
                putExtra(Intent.EXTRA_TEXT, logs)
            }
            runCatching {
                startActivity(Intent.createChooser(shareIntent, "分享诊断日志"))
            }.onFailure {
                Toast.makeText(this, "未找到可分享的应用", Toast.LENGTH_SHORT).show()
            }
        }
        btnClear.setOnClickListener {
            showConfirmSheet(
                title = "清空运行日志？",
                message = "将清空上次崩溃记录与运行日志（含历史轮转日志，不影响已录制的弹幕或视频）。",
                confirmText = "清空",
                destructive = true,
            ) {
                val clearedDisk = appInstance.logger.clearRecentLogs() and appInstance.crashLog.clear()
                diagCrash = appInstance.crashLog.read()
                renderDiagnosticLogsContent(appInstance.logger.recentLogs.value)
                Toast.makeText(
                    this,
                    if (clearedDisk) "已清空全部运行日志" else "已清空界面日志，但部分磁盘旧日志清除失败",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        btnClose.setOnClickListener { dialog.dismiss() }

        dialog.setOnDismissListener {
            if (diagnosticLogsDialog === dialog) {
                diagCrash = null
                diagnosticLogsDialog = null
                diagTvLogs = null
                diagSvLogs = null
                diagSwAutoScroll = null
                diagExportButtons = emptyList()
            }
        }

        diagnosticLogsDialog = dialog
        diagTvLogs = tvConsole
        diagSvLogs = svConsole
        diagSwAutoScroll = swAutoScroll
        diagExportButtons = listOf(btnCopy, btnShare)

        dialog.setContentView(view)
        dialog.show()
        latestLogs = appInstance.logger.recentLogs.value
        renderDiagnosticLogsContent(latestLogs)
    }

    private fun filteredDiagnosticLogs(lines: List<String>): List<String> = when (logFilter) {
        LogFilter.ALL -> lines
        LogFilter.WARN -> lines.filter {
            val level = parseLogLevel(it)
            level == "WARN" || level == "ERROR"
        }
        LogFilter.ERROR -> lines.filter { parseLogLevel(it) == "ERROR" }
    }

    private fun diagnosticLogsForExport(): String? =
        (diagCrash.orEmpty() + filteredDiagnosticLogs(appInstance.logger.recentLogs.value)
            .joinToString("\n", transform = DiagnosticLogRedactor::redact))
            .take(96 * 1024).takeIf { it.isNotBlank() }

    private fun renderDiagnosticLogsContent(lines: List<String>) {
        if (diagnosticLogsDialog?.isShowing != true) return
        val tvConsole = diagTvLogs ?: return
        val svConsole = diagSvLogs ?: return
        val swAutoScroll = diagSwAutoScroll ?: return
        val filtered = filteredDiagnosticLogs(lines).map(DiagnosticLogRedactor::redact)
        diagExportButtons.forEach { it.isEnabled = diagCrash != null || filtered.isNotEmpty() }

        if (filtered.isEmpty()) {
            tvConsole.text = diagCrash.orEmpty() + if (lines.isEmpty()) "暂无日志" else "当前筛选下暂无日志"
            return
        }

        val sb = SpannableStringBuilder(diagCrash.orEmpty())
        val timeColor = getColor(R.color.log_text_time)
        val infoColor = getColor(R.color.log_level_info)
        val warnColor = getColor(R.color.log_level_warn)
        val errorColor = getColor(R.color.log_level_error)

        for ((idx, line) in filtered.withIndex()) {
            val start = sb.length
            sb.append(line)
            val m = LOG_LINE_REGEX.matchEntire(line)
            if (m != null) {
                val tsEnd = m.groups[1]?.range?.last?.plus(1) ?: 0
                if (tsEnd > 0) {
                    sb.setSpan(ForegroundColorSpan(timeColor), start, start + tsEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                val lvlGroup = m.groups[2]
                if (lvlGroup != null) {
                    val lvlStart = lvlGroup.range.first - 1
                    val lvlEnd = lvlGroup.range.last + 2
                    val color = when (lvlGroup.value) {
                        "ERROR" -> errorColor
                        "WARN", "WARNING" -> warnColor
                        else -> infoColor
                    }
                    sb.setSpan(ForegroundColorSpan(color), start + lvlStart, start + lvlEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (color == errorColor || color == warnColor) {
                        sb.setSpan(ForegroundColorSpan(color), start + lvlEnd, start + line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
            if (idx < filtered.lastIndex) sb.append('\n')
        }
        tvConsole.text = sb
        if (swAutoScroll.isChecked) {
            svConsole.post { svConsole.scrollTo(0, tvConsole.bottom) }
        }
    }

    private fun showSavedSnackbar() {
        if (appInstance.engine.isRunning()) {
            showSnackbar("已保存 · 重启录制后生效", "重启") {
                performEngineRestart()
            }
        } else {
            showSnackbar("已保存")
        }
    }

    private fun dismissBatchSnackbar() {
        if (activeSnackbar?.anchorView === layoutFileBatchBar) {
            activeSnackbar?.dismiss()
            activeSnackbar = null
        }
    }

    private fun showSnackbar(
        msg: String,
        actionText: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        activeSnackbar?.dismiss()
        val sheet = listOf(accountSheet, keepAliveSheet, paramsSheet).firstOrNull { it.isShowing }
        val host = sheet?.findViewById<View>(R.id.sheetHeading) ?: coordinatorRoot
        val sb = Snackbar.make(host, msg, Snackbar.LENGTH_SHORT).apply {
            if (sheet == null) when {
                selectedNavId == R.id.nav_files && layoutFileBatchBar.isVisible -> anchorView = layoutFileBatchBar
                bottomNav.visibility == View.VISIBLE -> anchorView = bottomNav
            }
            if (!actionText.isNullOrBlank() && onAction != null) {
                setAction(actionText) { onAction() }
            }
        }
        activeSnackbar = sb
        sb.show()
    }

    private fun formatFileSize(bytes: Long): String = when {
        bytes < 1_048_576L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1_073_741_824L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
    }

    private fun formatStorageSpace(bytes: Long): String = when {
        bytes < 1_073_741_824L -> String.format(Locale.US, "%.0f MB", bytes / 1048576.0)
        else -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
    }

    private fun formatBitrate(kbps: Int): String = if (kbps >= 1000) {
        String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
    } else {
        "$kbps kbps"
    }

    private fun formatElapsedHms(totalSeconds: Long): String {
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val s = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    companion object {
        private const val STATE_NAV_ID = "state_nav_id"
        private const val STATE_FILE_TAB = "state_file_tab"
        private const val STATE_LOG_FILTER = "state_log_filter"
        private const val STATE_KA_EXPANDED = "state_ka_expanded"
        private const val STATE_COOKIE_EXPANDED = "state_cookie_expanded"
        private const val STATE_FILE_SELECTION_MODE = "state_file_selection_mode"
        private const val STATE_SELECTED_FILE_KEYS = "state_selected_file_keys"
        private const val STATE_STORAGE_REQUEST_ID = "state_storage_request_id"
        private const val STATE_STORAGE_REQUEST_KIND = "state_storage_request_kind"
        private val LOG_LINE_REGEX = Regex("^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) \\[(DEBUG|INFO|WARN|WARNING|ERROR)]\\s*(.*)$")
    }
}
