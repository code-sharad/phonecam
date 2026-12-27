package com.phonecam.companion

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private enum class PendingAction {
        NONE,
        START_SERVER,
        PAIR_QR,
        PAIR_CODE,
    }

    private enum class NavTab {
        STUDIO,
        CONNECT,
    }

    private enum class StudioTray {
        CAMERA,
        ADJUST,
    }

    // Top bar & chrome
    private lateinit var topBar: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var btnDimScreen: ImageButton
    private lateinit var btnToggleServerTop: Button
    private lateinit var errorBanner: TextView

    // Tab containers & bottom nav
    private lateinit var studioTabContainer: View
    private lateinit var connectTabContainer: View
    private lateinit var bottomNavBar: View
    private lateinit var navStudio: View
    private lateinit var navStudioPill: View
    private lateinit var navStudioIcon: ImageView
    private lateinit var navStudioLabel: TextView
    private lateinit var navConnect: View
    private lateinit var navConnectPill: View
    private lateinit var navConnectIcon: ImageView
    private lateinit var navConnectLabel: TextView
    private lateinit var navConnectDot: View

    // Onboarding nudge
    private lateinit var onboardingNudgeBanner: View

    // Viewfinder
    private lateinit var viewfinderFrame: FrameLayout
    private lateinit var previewTexture: TextureView
    private lateinit var viewfinderOverlayLayer: FrameLayout
    private lateinit var gridOverlayView: RuleOfThirdsView
    private lateinit var focusReticleView: FocusReticleView
    private lateinit var viewfinderPlaceholder: View
    private lateinit var viewfinderPlaceholderText: TextView
    private lateinit var btnViewfinderCta: Button
    private lateinit var viewfinderLiveBadge: View
    private lateinit var viewfinderRecDot: View
    private lateinit var viewfinderLiveBadgeText: TextView
    private lateinit var btnOverlayLookBadge: TextView
    private lateinit var btnOverlayPreviewToggle: TextView
    private lateinit var btnHoldCompare: View
    private lateinit var holdCompareText: TextView

    // Telemetry ribbon
    private lateinit var telemetryContainer: HorizontalScrollView
    private lateinit var telResFps: TextView
    private lateinit var telBitrate: TextView
    private lateinit var telDrops: TextView
    private lateinit var telBattery: TextView
    private lateinit var telTemp: TextView
    private lateinit var telElapsed: TextView
    private lateinit var telRtt: TextView

    // Studio Looks strip
    private lateinit var activeLookSummaryText: TextView
    private lateinit var looksStripContainer: LinearLayout
    private val lookChipViews = mutableMapOf<StudioLook.Preset, View>()

    // Segmented tray switch
    private lateinit var segCameraTab: TextView
    private lateinit var segAdjustTab: TextView
    private lateinit var cameraTrayContent: View
    private lateinit var adjustTrayContent: View

    // Camera tray controls
    private lateinit var controlsStatusBadge: TextView
    private lateinit var controlsInteractiveGroup: View
    private lateinit var btnZoom05: Button
    private lateinit var btnZoom1: Button
    private lateinit var btnZoom2: Button
    private lateinit var zoomValueText: TextView
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var exposureValueText: TextView
    private lateinit var exposureSeekBar: SeekBar
    private lateinit var btnTorch: Button
    private lateinit var btnAeAfLock: Button
    private lateinit var btnGrid: Button
    private lateinit var btnMirror: Button
    private lateinit var btnPreviewToggle: Button

    // Adjust tray controls
    private lateinit var adjustLookSwatch: ImageView
    private lateinit var adjustLookTitle: TextView
    private lateinit var btnResetLook: View
    private lateinit var lookIntensitySeekBar: SeekBar
    private lateinit var lookIntensityValue: TextView
    private lateinit var lookWarmthSeekBar: SeekBar
    private lateinit var lookWarmthValue: TextView
    private lateinit var lookBrightnessSeekBar: SeekBar
    private lateinit var lookBrightnessValue: TextView
    private lateinit var lookVignetteSeekBar: SeekBar
    private lateinit var lookVignetteValue: TextView

    // Connect tab
    private lateinit var connectStatusText: TextView
    private lateinit var streamInfoText: TextView
    private lateinit var btnToggleServer: Button
    private lateinit var autoListenRow: View
    private lateinit var switchAutoListen: SwitchCompat
    private lateinit var addressesEmptyText: TextView
    private lateinit var addressesListContainer: LinearLayout
    private lateinit var fingerprintText: TextView
    private lateinit var btnPairQr: Button
    private lateinit var btnPairCode: Button
    private lateinit var pairingActiveBox: View
    private lateinit var pairingCodeText: TextView
    private lateinit var pairingStatusText: TextView
    private lateinit var btnCancelPairing: Button
    private lateinit var pairedCountBadge: TextView
    private lateinit var pairedEmptyText: TextView
    private lateinit var pairedListContainer: LinearLayout

    // OLED blackout overlay
    private lateinit var dimOverlay: View
    private lateinit var dimStatusText: TextView

    // State & lifecycle
    private lateinit var prefs: SharedPreferences
    private var service: CompanionService? = null
    private var bound = false
    private var activityActive = false
    private var pendingAction = PendingAction.NONE
    private var pendingQrPayload: PairingManager.QrPairPayload? = null
    private var pendingStartCode = false

    private var activeTab = NavTab.STUDIO
    private var activeTray = StudioTray.CAMERA
    private var previewEnabled = true
    private var gridEnabled = false
    private var isDimmed = false
    private var isComparingOriginal = false
    private var localLookParams = StudioLook.Params()
    private var lastState: CompanionService.ServiceState = CompanionService.currentState

    // Preview surface tracking
    private var surfaceReady = false
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var attachedSurface: Surface? = null
    private var attachedWidth = 0
    private var attachedHeight = 0
    private var lastViewfinderAspectKey = ""

    // Control drag/gesture tracking (guards prevent thumb jitter from async state updates)
    private var userDraggingZoom = false
    private var userDraggingEv = false
    private var userDraggingIntensity = false
    private var userDraggingWarmth = false
    private var userDraggingBrightness = false
    private var userDraggingVignette = false
    private var suppressZoomListener = false
    private var suppressEvListener = false
    private var suppressLookListeners = false
    private var suppressAutoListenListener = false

    private var currentMinZoom = 1f
    private var currentMaxZoom = 1f
    private var currentZoomRatio = 1f
    private var currentEvMin = 0
    private var currentEvMax = 0
    private var lastSentZoom = -1f

    // Gestures
    private lateinit var scaleDetector: ScaleGestureDetector
    private var didScaleInGesture = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchSlop = 0

    // Diff keys to avoid unnecessary view churn
    private var renderedAddressesKey = ""
    private var renderedPairedKey = ""

    private val stateListener: (CompanionService.ServiceState) -> Unit = { state ->
        lastState = state
        renderState(state)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? CompanionService.LocalBinder ?: return
            val svc = local.getService()
            service = svc
            bound = true
            flushPendingServiceActions(svc)
            svc.refreshState()
            syncPreviewSurface()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            releaseAttachedSurfaceOnly()
            isComparingOriginal = false
            service = null
            bound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        val action = pendingAction
        pendingAction = PendingAction.NONE
        if (!hasMediaPermissions()) {
            showInlineError(getString(R.string.perm_required))
            return@registerForActivityResult
        }
        when (action) {
            PendingAction.START_SERVER -> startCompanionServer()
            PendingAction.PAIR_QR -> launchQrScanner()
            PendingAction.PAIR_CODE -> requestCodePairing()
            PendingAction.NONE -> Unit
        }
    }

    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_PAYLOAD) ?: return@registerForActivityResult
        val parsed = PairingManager.parseQrPayload(raw) ?: return@registerForActivityResult
        pendingQrPayload = parsed
        startCompanionServer()
        service?.let { flushPendingServiceActions(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        gridEnabled = prefs.getBoolean(PREF_GRID_ENABLED, false)
        localLookParams = loadLookParamsFromPrefs()
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        bindViews()
        setupEdgeToEdgeInsets()
        buildStudioLooksStrip()
        setupNavigationAndTrays()
        setupViewfinderOverlaysAndGestures()
        setupHoldToCompare()
        setupCameraControlsListeners()
        setupLookAdjustListeners()
        setupConnectionListeners()
        setupBackHandling()

        // Restore saved preferences into UI controls
        gridOverlayView.visibility = if (gridEnabled) View.VISIBLE else View.GONE
        btnGrid.isSelected = gridEnabled
        updatePreviewToggleUi()
        renderLookUi(localLookParams)

        val autoListen = prefs.getBoolean(PREF_AUTO_LISTEN, false)
        suppressAutoListenListener = true
        switchAutoListen.isChecked = autoListen
        suppressAutoListenListener = false

        // Smart initial tab: Studio when at least 1 laptop is paired, Connect when 0 are paired.
        if (savedInstanceState != null) {
            activeTab = NavTab.entries.getOrElse(savedInstanceState.getInt(STATE_ACTIVE_TAB, 0)) { NavTab.STUDIO }
            activeTray = StudioTray.entries.getOrElse(savedInstanceState.getInt(STATE_ACTIVE_TRAY, 0)) { StudioTray.CAMERA }
        } else {
            val pairedCount = resolveInitialPairedCount()
            activeTab = if (pairedCount > 0) NavTab.STUDIO else NavTab.CONNECT
            activeTray = StudioTray.CAMERA
            if (autoListen && hasMediaPermissions() && !CompanionService.currentState.running) {
                startCompanionServer()
            }
        }
        applyActiveTab(activeTab, haptic = false)
        applyActiveTray(activeTray, haptic = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_ACTIVE_TAB, activeTab.ordinal)
        outState.putInt(STATE_ACTIVE_TRAY, activeTray.ordinal)
    }

    override fun onStart() {
        super.onStart()
        activityActive = true
        CompanionService.addListener(stateListener)
        val intent = Intent(this, CompanionService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        renderState(CompanionService.currentState)
        syncPreviewSurface()
    }

    override fun onResume() {
        super.onResume()
        activityActive = true
        syncPreviewSurface()
    }

    override fun onPause() {
        activityActive = false
        releaseCompareBypass()
        detachPreviewSurfaceInternal()
        super.onPause()
    }

    override fun onStop() {
        activityActive = false
        releaseCompareBypass()
        detachPreviewSurfaceInternal()
        CompanionService.removeListener(stateListener)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
            service = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        releaseCompareBypass()
        detachPreviewSurfaceInternal()
        super.onDestroy()
    }

    private fun resolveInitialPairedCount(): Int {
        val stateDevices = CompanionService.currentState.pairedDevices
        if (stateDevices.isNotEmpty()) return stateDevices.size
        return try {
            IdentityStore(this).list().size
        } catch (_: Exception) {
            0
        }
    }

    private fun bindViews() {
        topBar = findViewById(R.id.topBar)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        btnDimScreen = findViewById(R.id.btnDimScreen)
        btnToggleServerTop = findViewById(R.id.btnToggleServerTop)
        errorBanner = findViewById(R.id.errorBanner)

        studioTabContainer = findViewById(R.id.studioTabContainer)
        connectTabContainer = findViewById(R.id.connectTabContainer)
        bottomNavBar = findViewById(R.id.bottomNavBar)
        navStudio = findViewById(R.id.navStudio)
        navStudioPill = findViewById(R.id.navStudioPill)
        navStudioIcon = findViewById(R.id.navStudioIcon)
        navStudioLabel = findViewById(R.id.navStudioLabel)
        navConnect = findViewById(R.id.navConnect)
        navConnectPill = findViewById(R.id.navConnectPill)
        navConnectIcon = findViewById(R.id.navConnectIcon)
        navConnectLabel = findViewById(R.id.navConnectLabel)
        navConnectDot = findViewById(R.id.navConnectDot)

        onboardingNudgeBanner = findViewById(R.id.onboardingNudgeBanner)

        viewfinderFrame = findViewById(R.id.viewfinderFrame)
        previewTexture = findViewById(R.id.previewTexture)
        viewfinderOverlayLayer = findViewById(R.id.viewfinderOverlayLayer)
        viewfinderPlaceholder = findViewById(R.id.viewfinderPlaceholder)
        viewfinderPlaceholderText = findViewById(R.id.viewfinderPlaceholderText)
        btnViewfinderCta = findViewById(R.id.btnViewfinderCta)
        viewfinderLiveBadge = findViewById(R.id.viewfinderLiveBadge)
        viewfinderRecDot = findViewById(R.id.viewfinderRecDot)
        viewfinderLiveBadgeText = findViewById(R.id.viewfinderLiveBadgeText)
        btnOverlayLookBadge = findViewById(R.id.btnOverlayLookBadge)
        btnOverlayPreviewToggle = findViewById(R.id.btnOverlayPreviewToggle)
        btnHoldCompare = findViewById(R.id.btnHoldCompare)
        holdCompareText = findViewById(R.id.holdCompareText)

        telemetryContainer = findViewById(R.id.telemetryContainer)
        telResFps = findViewById(R.id.telResFps)
        telBitrate = findViewById(R.id.telBitrate)
        telDrops = findViewById(R.id.telDrops)
        telBattery = findViewById(R.id.telBattery)
        telTemp = findViewById(R.id.telTemp)
        telElapsed = findViewById(R.id.telElapsed)
        telRtt = findViewById(R.id.telRtt)

        activeLookSummaryText = findViewById(R.id.activeLookSummaryText)
        looksStripContainer = findViewById(R.id.looksStripContainer)

        segCameraTab = findViewById(R.id.segCameraTab)
        segAdjustTab = findViewById(R.id.segAdjustTab)
        cameraTrayContent = findViewById(R.id.cameraTrayContent)
        adjustTrayContent = findViewById(R.id.adjustTrayContent)

        controlsStatusBadge = findViewById(R.id.controlsStatusBadge)
        controlsInteractiveGroup = findViewById(R.id.controlsInteractiveGroup)
        btnZoom05 = findViewById(R.id.btnZoom05)
        btnZoom1 = findViewById(R.id.btnZoom1)
        btnZoom2 = findViewById(R.id.btnZoom2)
        zoomValueText = findViewById(R.id.zoomValueText)
        zoomSeekBar = findViewById(R.id.zoomSeekBar)
        exposureValueText = findViewById(R.id.exposureValueText)
        exposureSeekBar = findViewById(R.id.exposureSeekBar)
        btnTorch = findViewById(R.id.btnTorch)
        btnAeAfLock = findViewById(R.id.btnAeAfLock)
        btnGrid = findViewById(R.id.btnGrid)
        btnMirror = findViewById(R.id.btnMirror)
        btnPreviewToggle = findViewById(R.id.btnPreviewToggle)

        adjustLookSwatch = findViewById(R.id.adjustLookSwatch)
        adjustLookTitle = findViewById(R.id.adjustLookTitle)
        btnResetLook = findViewById(R.id.btnResetLook)
        lookIntensitySeekBar = findViewById(R.id.lookIntensitySeekBar)
        lookIntensityValue = findViewById(R.id.lookIntensityValue)
        lookWarmthSeekBar = findViewById(R.id.lookWarmthSeekBar)
        lookWarmthValue = findViewById(R.id.lookWarmthValue)
        lookBrightnessSeekBar = findViewById(R.id.lookBrightnessSeekBar)
        lookBrightnessValue = findViewById(R.id.lookBrightnessValue)
        lookVignetteSeekBar = findViewById(R.id.lookVignetteSeekBar)
        lookVignetteValue = findViewById(R.id.lookVignetteValue)

        connectStatusText = findViewById(R.id.connectStatusText)
        streamInfoText = findViewById(R.id.streamInfoText)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        autoListenRow = findViewById(R.id.autoListenRow)
        switchAutoListen = findViewById(R.id.switchAutoListen)
        addressesEmptyText = findViewById(R.id.addressesEmptyText)
        addressesListContainer = findViewById(R.id.addressesListContainer)
        fingerprintText = findViewById(R.id.fingerprintText)
        btnPairQr = findViewById(R.id.btnPairQr)
        btnPairCode = findViewById(R.id.btnPairCode)
        pairingActiveBox = findViewById(R.id.pairingActiveBox)
        pairingCodeText = findViewById(R.id.pairingCodeText)
        pairingStatusText = findViewById(R.id.pairingStatusText)
        btnCancelPairing = findViewById(R.id.btnCancelPairing)
        pairedCountBadge = findViewById(R.id.pairedCountBadge)
        pairedEmptyText = findViewById(R.id.pairedEmptyText)
        pairedListContainer = findViewById(R.id.pairedListContainer)

        dimOverlay = findViewById(R.id.dimOverlay)
        dimStatusText = findViewById(R.id.dimStatusText)
    }

    private fun setupEdgeToEdgeInsets() {
        val topPadHStart = dp(16)
        val topPadHEnd = dp(14)
        val topPadV = dp(6)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootContainer)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(
                bars.left + topPadHStart,
                bars.top + topPadV,
                bars.right + topPadHEnd,
                topPadV,
            )
            bottomNavBar.setPadding(
                bars.left,
                0,
                bars.right,
                bars.bottom,
            )
            insets
        }
    }

    private fun buildStudioLooksStrip() {
        looksStripContainer.removeAllViews()
        lookChipViews.clear()
        val inflater = LayoutInflater.from(this)
        for (preset in StudioLook.Preset.entries) {
            val chip = inflater.inflate(R.layout.item_studio_look, looksStripContainer, false)
            chip.findViewById<ImageView>(R.id.lookSwatchImage).setImageResource(swatchResFor(preset))
            chip.findViewById<TextView>(R.id.lookLabelText).text = labelResFor(preset)
            chip.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectLookPreset(preset)
            }
            looksStripContainer.addView(chip)
            lookChipViews[preset] = chip
        }
    }

    private fun setupNavigationAndTrays() {
        navStudio.setOnClickListener { applyActiveTab(NavTab.STUDIO, haptic = true) }
        navConnect.setOnClickListener { applyActiveTab(NavTab.CONNECT, haptic = true) }

        onboardingNudgeBanner.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            applyActiveTab(NavTab.CONNECT, haptic = false)
        }

        segCameraTab.setOnClickListener { applyActiveTray(StudioTray.CAMERA, haptic = true) }
        segAdjustTab.setOnClickListener { applyActiveTray(StudioTray.ADJUST, haptic = true) }

        btnOverlayLookBadge.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyActiveTray(StudioTray.ADJUST, haptic = false)
        }
    }

    private fun applyActiveTab(tab: NavTab, haptic: Boolean) {
        if (haptic && tab != activeTab) {
            bottomNavBar.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        activeTab = tab
        val isStudio = tab == NavTab.STUDIO
        studioTabContainer.visibility = if (isStudio) View.VISIBLE else View.GONE
        connectTabContainer.visibility = if (isStudio) View.GONE else View.VISIBLE

        navStudioPill.isSelected = isStudio
        navStudioIcon.isSelected = isStudio
        navStudioLabel.isSelected = isStudio

        navConnectPill.isSelected = !isStudio
        navConnectIcon.isSelected = !isStudio
        navConnectLabel.isSelected = !isStudio

        if (isStudio) {
            syncPreviewSurface()
        } else {
            releaseCompareBypass()
        }
    }

    private fun applyActiveTray(tray: StudioTray, haptic: Boolean) {
        if (haptic && tray != activeTray) {
            segCameraTab.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        activeTray = tray
        val isCamera = tray == StudioTray.CAMERA
        segCameraTab.isSelected = isCamera
        segAdjustTab.isSelected = !isCamera
        cameraTrayContent.visibility = if (isCamera) View.VISIBLE else View.GONE
        adjustTrayContent.visibility = if (isCamera) View.GONE else View.VISIBLE
    }

    private fun setupViewfinderOverlaysAndGestures() {
        gridOverlayView = RuleOfThirdsView(this)
        focusReticleView = FocusReticleView(this)
        val fill = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        viewfinderOverlayLayer.addView(gridOverlayView, fill)
        viewfinderOverlayLayer.addView(
            focusReticleView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        previewTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceReady = true
                surfaceWidth = width
                surfaceHeight = height
                syncPreviewSurface()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceWidth = width
                surfaceHeight = height
                syncPreviewSurface()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                surfaceReady = false
                surfaceWidth = 0
                surfaceHeight = 0
                detachPreviewSurfaceInternal()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    didScaleInGesture = true
                    return isVideoStreaming(lastState) && currentMaxZoom > currentMinZoom
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!isVideoStreaming(lastState) || currentMaxZoom <= currentMinZoom) return false
                    val target = (currentZoomRatio * detector.scaleFactor).coerceIn(currentMinZoom, currentMaxZoom)
                    applyZoomLocalAndRemote(target, forceSend = false)
                    return true
                }
            },
        )

        viewfinderFrame.setOnTouchListener { v, event ->
            if (!isVideoStreaming(lastState) || !previewEnabled) {
                return@setOnTouchListener false
            }
            if (event.pointerCount > 1) {
                v.parent?.requestDisallowInterceptTouchEvent(true)
            }
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    didScaleInGesture = false
                    touchDownX = event.x
                    touchDownY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!didScaleInGesture) {
                        val dx = abs(event.x - touchDownX)
                        val dy = abs(event.y - touchDownY)
                        if (dx < touchSlop && dy < touchSlop && v.width > 0 && v.height > 0) {
                            val nx = (event.x / v.width.toFloat()).coerceIn(0f, 1f)
                            val ny = (event.y / v.height.toFloat()).coerceIn(0f, 1f)
                            focusReticleView.showAt(event.x, event.y)
                            service?.setFocusPoint(nx, ny)
                            v.performClick()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }

        btnOverlayPreviewToggle.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            togglePreview()
        }

        btnViewfinderCta.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (isVideoStreaming(lastState) && !previewEnabled) {
                togglePreview()
            } else if (!CompanionService.currentState.running) {
                ensurePermissionsAndRun(PendingAction.START_SERVER) {
                    startCompanionServer()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupHoldToCompare() {
        btnHoldCompare.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.isPressed = true
                    v.isSelected = true
                    isComparingOriginal = true
                    holdCompareText.setText(R.string.viewfinder_compare_original)
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    service?.setCompareBypass(true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.isPressed = false
                    v.isSelected = false
                    if (isComparingOriginal) {
                        isComparingOriginal = false
                        holdCompareText.setText(R.string.viewfinder_compare_label)
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        service?.setCompareBypass(false)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun releaseCompareBypass() {
        if (!isComparingOriginal) return
        isComparingOriginal = false
        btnHoldCompare.isPressed = false
        btnHoldCompare.isSelected = false
        holdCompareText.setText(R.string.viewfinder_compare_label)
        service?.setCompareBypass(false)
    }

    private fun setupCameraControlsListeners() {
        btnZoom05.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyZoomLocalAndRemote(0.5f.coerceIn(currentMinZoom, currentMaxZoom), forceSend = true)
        }
        btnZoom1.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyZoomLocalAndRemote(1.0f.coerceIn(currentMinZoom, currentMaxZoom), forceSend = true)
        }
        btnZoom2.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyZoomLocalAndRemote(2.0f.coerceIn(currentMinZoom, currentMaxZoom), forceSend = true)
        }

        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressZoomListener) return
                val ratio = progressToZoom(progress, currentMinZoom, currentMaxZoom)
                applyZoomLocalAndRemote(ratio, forceSend = false)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingZoom = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingZoom = false
                val ratio = progressToZoom(seekBar?.progress ?: 0, currentMinZoom, currentMaxZoom)
                applyZoomLocalAndRemote(ratio, forceSend = true)
            }
        })

        exposureSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressEvListener) return
                val ev = (currentEvMin + progress).coerceIn(currentEvMin, currentEvMax)
                exposureValueText.text = formatEv(ev)
                service?.setExposureEv(ev)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingEv = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingEv = false
                val ev = (currentEvMin + (seekBar?.progress ?: 0)).coerceIn(currentEvMin, currentEvMax)
                exposureValueText.text = formatEv(ev)
                service?.setExposureEv(ev)
            }
        })

        btnTorch.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            service?.setTorchEnabled(!lastState.torchEnabled)
        }

        btnAeAfLock.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            service?.setAeAfLocked(!lastState.aeAfLocked)
        }

        btnGrid.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            gridEnabled = !gridEnabled
            prefs.edit().putBoolean(PREF_GRID_ENABLED, gridEnabled).apply()
            btnGrid.isSelected = gridEnabled
            updateOverlayVisibility(lastState)
        }

        btnMirror.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            service?.setMirrorFront(!lastState.mirrorFront)
        }

        btnPreviewToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            togglePreview()
        }
    }

    private fun setupLookAdjustListeners() {
        btnResetLook.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val reset = StudioLook.Params(
                preset = localLookParams.preset,
                intensity = StudioLook.DEFAULT_INTENSITY,
                brightness = 0f,
                warmth = 0f,
                vignette = 0f,
            ).clamped()
            applyLookParams(reset, persist = true, sendToService = true)
        }

        lookIntensitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressLookListeners) return
                val updated = localLookParams.copy(intensity = progress / 100f).clamped()
                applyLookParams(updated, persist = false, sendToService = true)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingIntensity = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingIntensity = false
                val updated = localLookParams.copy(intensity = (seekBar?.progress ?: 75) / 100f).clamped()
                applyLookParams(updated, persist = true, sendToService = true)
            }
        })

        lookWarmthSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressLookListeners) return
                val updated = localLookParams.copy(warmth = (progress - 30) / 100f).clamped()
                applyLookParams(updated, persist = false, sendToService = true)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingWarmth = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingWarmth = false
                val updated = localLookParams.copy(warmth = ((seekBar?.progress ?: 30) - 30) / 100f).clamped()
                applyLookParams(updated, persist = true, sendToService = true)
            }
        })

        lookBrightnessSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressLookListeners) return
                val updated = localLookParams.copy(brightness = (progress - 25) / 100f).clamped()
                applyLookParams(updated, persist = false, sendToService = true)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingBrightness = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingBrightness = false
                val updated = localLookParams.copy(brightness = ((seekBar?.progress ?: 25) - 25) / 100f).clamped()
                applyLookParams(updated, persist = true, sendToService = true)
            }
        })

        lookVignetteSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressLookListeners) return
                val updated = localLookParams.copy(vignette = progress / 100f).clamped()
                applyLookParams(updated, persist = false, sendToService = true)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userDraggingVignette = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userDraggingVignette = false
                val updated = localLookParams.copy(vignette = (seekBar?.progress ?: 0) / 100f).clamped()
                applyLookParams(updated, persist = true, sendToService = true)
            }
        })
    }

    private fun selectLookPreset(preset: StudioLook.Preset) {
        val updated = localLookParams.copy(preset = preset).clamped()
        applyLookParams(updated, persist = true, sendToService = true)
    }

    private fun applyLookParams(params: StudioLook.Params, persist: Boolean, sendToService: Boolean) {
        val clamped = params.clamped()
        localLookParams = clamped
        if (persist) {
            saveLookParamsToPrefs(clamped)
        }
        if (sendToService) {
            service?.setLookParams(clamped)
        }
        renderLookUi(clamped)
        renderViewfinderLookOverlays(lastState)
        renderDimOverlay(lastState)
    }

    private fun loadLookParamsFromPrefs(): StudioLook.Params {
        val preset = StudioLook.Preset.fromId(prefs.getString(KEY_LOOK_PRESET, StudioLook.Preset.NATURAL.id))
        val intensity = prefs.getFloat(KEY_LOOK_INTENSITY, StudioLook.DEFAULT_INTENSITY)
        val brightness = prefs.getFloat(KEY_LOOK_BRIGHTNESS, 0f)
        val warmth = prefs.getFloat(KEY_LOOK_WARMTH, 0f)
        val vignette = prefs.getFloat(KEY_LOOK_VIGNETTE, 0f)
        return StudioLook.Params(
            preset = preset,
            intensity = intensity,
            brightness = brightness,
            warmth = warmth,
            vignette = vignette,
        ).clamped()
    }

    private fun saveLookParamsToPrefs(params: StudioLook.Params) {
        prefs.edit()
            .putString(KEY_LOOK_PRESET, params.preset.id)
            .putFloat(KEY_LOOK_INTENSITY, params.intensity)
            .putFloat(KEY_LOOK_BRIGHTNESS, params.brightness)
            .putFloat(KEY_LOOK_WARMTH, params.warmth)
            .putFloat(KEY_LOOK_VIGNETTE, params.vignette)
            .apply()
    }

    private fun setupConnectionListeners() {
        val serverToggleClick = View.OnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (CompanionService.currentState.running) {
                releaseCompareBypass()
                service?.stopServer()
                stopService(Intent(this, CompanionService::class.java))
            } else {
                ensurePermissionsAndRun(PendingAction.START_SERVER) {
                    startCompanionServer()
                }
            }
        }
        btnToggleServerTop.setOnClickListener(serverToggleClick)
        btnToggleServer.setOnClickListener(serverToggleClick)

        btnDimScreen.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setDimmed(true)
        }
        dimOverlay.setOnClickListener { setDimmed(false) }

        autoListenRow.setOnClickListener {
            switchAutoListen.isChecked = !switchAutoListen.isChecked
        }
        switchAutoListen.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAutoListenListener) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(PREF_AUTO_LISTEN, isChecked).apply()
            if (isChecked && !hasMediaPermissions()) {
                ensurePermissionsAndRun(PendingAction.NONE) {}
            }
        }

        btnPairQr.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ensurePermissionsAndRun(PendingAction.PAIR_QR) {
                launchQrScanner()
            }
        }

        btnPairCode.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ensurePermissionsAndRun(PendingAction.PAIR_CODE) {
                requestCodePairing()
            }
        }

        btnCancelPairing.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            pendingQrPayload = null
            pendingStartCode = false
            service?.cancelPairing()
        }

        errorBanner.setOnClickListener {
            errorBanner.visibility = View.GONE
            service?.clearError()
        }
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isDimmed) {
                    setDimmed(false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun togglePreview() {
        previewEnabled = !previewEnabled
        updatePreviewToggleUi()
        syncPreviewSurface()
        if (previewEnabled && isVideoStreaming(lastState)) {
            service?.requestKeyframe()
        }
        renderViewfinderState(lastState)
    }

    private fun updatePreviewToggleUi() {
        btnPreviewToggle.isSelected = previewEnabled
        btnPreviewToggle.setText(
            if (previewEnabled) R.string.label_preview_show else R.string.label_preview_hide,
        )
        btnOverlayPreviewToggle.setText(
            if (previewEnabled) R.string.action_hide else R.string.action_show,
        )
    }

    private fun syncPreviewSurface() {
        val svc = service
        val videoActive = isVideoStreaming(lastState)
        val shouldAttach = activityActive && activeTab == NavTab.STUDIO &&
            previewEnabled && videoActive && surfaceReady && svc != null

        if (!shouldAttach) {
            detachPreviewSurfaceInternal()
            return
        }

        val st = previewTexture.surfaceTexture
        if (st == null || surfaceWidth <= 0 || surfaceHeight <= 0) {
            detachPreviewSurfaceInternal()
            return
        }

        if (attachedSurface != null && attachedSurface!!.isValid &&
            attachedWidth == surfaceWidth && attachedHeight == surfaceHeight
        ) {
            return
        }

        detachPreviewSurfaceInternal()
        val surface = Surface(st)
        attachedSurface = surface
        attachedWidth = surfaceWidth
        attachedHeight = surfaceHeight
        svc!!.attachPreviewSurface(surface, surfaceWidth, surfaceHeight)
    }

    private fun detachPreviewSurfaceInternal() {
        val existing = attachedSurface
        if (existing != null) {
            try {
                service?.detachPreviewSurface()
            } catch (_: Exception) {
            }
            try {
                existing.release()
            } catch (_: Exception) {
            }
            attachedSurface = null
            attachedWidth = 0
            attachedHeight = 0
        }
    }

    private fun releaseAttachedSurfaceOnly() {
        try {
            attachedSurface?.release()
        } catch (_: Exception) {
        }
        attachedSurface = null
        attachedWidth = 0
        attachedHeight = 0
    }

    private fun ensurePermissionsAndRun(action: PendingAction, onGranted: () -> Unit) {
        if (hasMediaPermissions()) {
            onGranted()
            return
        }
        pendingAction = action
        val req = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            req.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(req.toTypedArray())
    }

    private fun hasMediaPermissions(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startCompanionServer() {
        val intent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
            putExtra(CompanionService.EXTRA_PORT, Protocol.DEFAULT_PORT)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun launchQrScanner() {
        startCompanionServer()
        qrLauncher.launch(Intent(this, QrScanActivity::class.java))
    }

    private fun requestCodePairing() {
        pendingStartCode = true
        startCompanionServer()
        service?.let { flushPendingServiceActions(it) }
    }

    private fun flushPendingServiceActions(svc: CompanionService) {
        val qr = pendingQrPayload
        if (qr != null) {
            pendingQrPayload = null
            svc.startQrPairing(qr)
        }
        if (pendingStartCode) {
            pendingStartCode = false
            svc.startCodePairing()
        }
    }

    private fun isVideoStreaming(state: CompanionService.ServiceState): Boolean {
        if (!state.streaming) return false
        val mode = state.streamMode?.lowercase()
        if (mode == "audio" || mode == "audio_only" || mode == "mic") return false
        return state.streamWidth > 0 && state.streamHeight > 0
    }

    private fun isDraggingAnyLookSlider(): Boolean =
        userDraggingIntensity || userDraggingWarmth || userDraggingBrightness || userDraggingVignette

    private fun renderState(state: CompanionService.ServiceState) {
        // Keep screen awake whenever streaming (including while dimmed).
        if (state.streaming) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Sync Studio Look state from service when bound and not mid-drag
        if (bound && !isDraggingAnyLookSlider()) {
            val remote = state.lookParams.clamped()
            if (remote != localLookParams) {
                localLookParams = remote
            }
        }
        if (!state.compareBypass && isComparingOriginal) {
            isComparingOriginal = false
            btnHoldCompare.isSelected = false
            btnHoldCompare.isPressed = false
            holdCompareText.setText(R.string.viewfinder_compare_label)
        }

        // Top bar compact status pill
        setTextIfChanged(
            statusText,
            when {
                state.streaming -> getString(R.string.status_pill_live)
                state.running -> getString(R.string.status_pill_listening)
                else -> getString(R.string.status_pill_stopped)
            },
        )
        val dotColor = ContextCompat.getColor(
            this,
            when {
                state.streaming -> R.color.status_live
                state.running -> R.color.status_listening
                else -> R.color.status_idle
            },
        )
        statusDot.background?.mutate()?.setTint(dotColor)

        // Top bar + Connect tab Start / Stop buttons
        if (state.running) {
            setTextResIfChanged(btnToggleServerTop, R.string.action_top_stop)
            setBgResIfChanged(btnToggleServerTop, R.drawable.bg_top_pill_stop)
            setTextColorIfChanged(btnToggleServerTop, ContextCompat.getColor(this, R.color.text_primary))

            setTextResIfChanged(btnToggleServer, R.string.action_stop_server)
            setBgResIfChanged(btnToggleServer, R.drawable.bg_button_danger)
            setTextColorIfChanged(btnToggleServer, ContextCompat.getColor(this, R.color.text_primary))
        } else {
            setTextResIfChanged(btnToggleServerTop, R.string.action_top_start)
            setBgResIfChanged(btnToggleServerTop, R.drawable.bg_top_pill_start)
            setTextColorIfChanged(btnToggleServerTop, ContextCompat.getColor(this, R.color.accent_text_dark))

            setTextResIfChanged(btnToggleServer, R.string.action_start_server)
            setBgResIfChanged(btnToggleServer, R.drawable.bg_button_primary)
            setTextColorIfChanged(btnToggleServer, ContextCompat.getColor(this, R.color.accent_text_dark))
        }

        // Inline error banner
        if (!state.lastError.isNullOrBlank()) {
            showInlineError(state.lastError)
        } else {
            setVisibilityIfChanged(errorBanner, View.GONE)
        }

        // Onboarding nudge (Studio tab only when 0 paired devices)
        val hasPaired = state.pairedDevices.isNotEmpty()
        setVisibilityIfChanged(onboardingNudgeBanner, if (hasPaired) View.GONE else View.VISIBLE)

        // Nav dot indicator on Connect when unpaired or actively pairing
        val showConnectDot = !hasPaired || state.pairingMode != PairingManager.Mode.NONE
        setVisibilityIfChanged(navConnectDot, if (showConnectDot) View.VISIBLE else View.GONE)
        if (showConnectDot) {
            navConnectDot.background?.mutate()?.setTint(
                ContextCompat.getColor(this, R.color.accent),
            )
        }

        // Connect tab status text
        setTextIfChanged(
            connectStatusText,
            if (state.running || state.streaming) {
                state.statusText
            } else {
                getString(R.string.status_stopped)
            },
        )
        val detailParts = mutableListOf<String>()
        if (!state.streamInfo.isNullOrBlank()) {
            detailParts.add(state.streamInfo)
        }
        if (state.streaming && state.rttMs > 0) {
            detailParts.add(getString(R.string.telemetry_rtt_fmt, state.rttMs))
        }
        if (detailParts.isNotEmpty()) {
            setTextIfChanged(streamInfoText, detailParts.joinToString(" · "))
            setVisibilityIfChanged(streamInfoText, View.VISIBLE)
        } else {
            setVisibilityIfChanged(streamInfoText, View.GONE)
        }

        renderViewfinderState(state)
        renderTelemetry(state)
        renderLookUi(localLookParams)
        renderCameraControls(state)
        renderAddresses(state.localAddresses, state.port)

        fingerprintText.text = if (state.phoneFingerprintPrefix.isNotEmpty()) {
            getString(R.string.label_fingerprint, state.phoneFingerprintPrefix)
        } else {
            ""
        }
        fingerprintText.visibility = if (state.phoneFingerprintPrefix.isNotEmpty()) View.VISIBLE else View.GONE

        when (state.pairingMode) {
            PairingManager.Mode.CODE -> {
                pairingActiveBox.visibility = View.VISIBLE
                pairingCodeText.visibility = View.VISIBLE
                pairingCodeText.text = state.pairingCode ?: ""
                pairingStatusText.text = getString(R.string.pair_code_waiting, state.pairingSecondsLeft)
            }
            PairingManager.Mode.QR -> {
                pairingActiveBox.visibility = View.VISIBLE
                pairingCodeText.visibility = View.GONE
                pairingStatusText.text = getString(
                    R.string.pair_qr_waiting,
                    state.pairingTargetName ?: "Laptop",
                    state.pairingSecondsLeft,
                )
            }
            PairingManager.Mode.NONE -> {
                pairingActiveBox.visibility = View.GONE
                pairingCodeText.text = ""
            }
        }

        renderPairedDevices(state.pairedDevices)
        renderDimOverlay(state)
        syncPreviewSurface()
    }

    private fun renderViewfinderState(state: CompanionService.ServiceState) {
        val videoActive = isVideoStreaming(state)
        updateViewfinderAspect(state, videoActive)

        if (videoActive && previewEnabled) {
            previewTexture.visibility = View.VISIBLE
            viewfinderPlaceholder.visibility = View.GONE
            viewfinderLiveBadge.visibility = View.VISIBLE
            btnOverlayPreviewToggle.visibility = View.VISIBLE
            viewfinderRecDot.background?.mutate()?.setTint(
                ContextCompat.getColor(this, R.color.status_live),
            )
            viewfinderLiveBadgeText.text = if (state.streamHeight > 0) {
                getString(R.string.viewfinder_badge_live_res, state.streamHeight)
            } else {
                val lensLabel = state.streamLens.ifBlank { "CAM" }.uppercase()
                getString(R.string.viewfinder_badge_live, lensLabel)
            }
        } else {
            previewTexture.visibility = View.INVISIBLE
            viewfinderPlaceholder.visibility = View.VISIBLE
            viewfinderLiveBadge.visibility = View.GONE
            btnOverlayPreviewToggle.visibility = if (videoActive) View.VISIBLE else View.GONE

            when {
                videoActive && !previewEnabled -> {
                    viewfinderPlaceholderText.text = getString(R.string.viewfinder_hidden)
                    btnViewfinderCta.setText(R.string.viewfinder_tap_show)
                    btnViewfinderCta.visibility = View.VISIBLE
                }
                state.streaming -> {
                    viewfinderPlaceholderText.text = getString(R.string.viewfinder_audio_only)
                    btnViewfinderCta.visibility = View.GONE
                }
                state.running -> {
                    viewfinderPlaceholderText.text = getString(R.string.viewfinder_listening)
                    btnViewfinderCta.visibility = View.GONE
                }
                else -> {
                    viewfinderPlaceholderText.text = getString(R.string.viewfinder_idle)
                    btnViewfinderCta.setText(R.string.action_start_server)
                    btnViewfinderCta.visibility = View.VISIBLE
                }
            }
        }

        renderViewfinderLookOverlays(state)
        updateOverlayVisibility(state)
    }

    private fun renderViewfinderLookOverlays(state: CompanionService.ServiceState) {
        val videoActive = isVideoStreaming(state)
        val previewVisible = videoActive && previewEnabled
        val nonNeutral = !localLookParams.isNeutral()

        if (previewVisible && nonNeutral) {
            val pct = (localLookParams.intensity * 100f).roundToInt()
            val label = labelResFor(localLookParams.preset)
            btnOverlayLookBadge.text = if (localLookParams.preset != StudioLook.Preset.NATURAL) {
                getString(R.string.viewfinder_look_badge_fmt, label, pct)
            } else {
                label
            }
            btnOverlayLookBadge.visibility = View.VISIBLE
        } else {
            btnOverlayLookBadge.visibility = View.GONE
        }

        if (previewVisible && nonNeutral) {
            btnHoldCompare.visibility = View.VISIBLE
        } else {
            btnHoldCompare.visibility = View.GONE
            if (isComparingOriginal) {
                releaseCompareBypass()
            }
        }
    }

    private fun renderLookUi(params: StudioLook.Params) {
        for ((preset, chip) in lookChipViews) {
            chip.isSelected = preset == params.preset
        }

        val pct = (params.intensity * 100f).roundToInt()
        val label = labelResFor(params.preset)
        activeLookSummaryText.text = when {
            params.isNeutral() -> label
            params.preset != StudioLook.Preset.NATURAL -> getString(R.string.viewfinder_look_badge_fmt, label, pct)
            else -> getString(R.string.fmt_percent, pct)
        }

        adjustLookSwatch.setImageResource(swatchResFor(params.preset))
        adjustLookTitle.text = label

        suppressLookListeners = true
        if (!userDraggingIntensity) {
            lookIntensitySeekBar.progress = pct.coerceIn(0, 100)
            lookIntensityValue.text = getString(R.string.fmt_percent, pct.coerceIn(0, 100))
        }
        if (!userDraggingWarmth) {
            val warmthInt = (params.warmth * 100f).roundToInt().coerceIn(-30, 30)
            lookWarmthSeekBar.progress = (warmthInt + 30).coerceIn(0, 60)
            lookWarmthValue.text = formatSigned(warmthInt)
        }
        if (!userDraggingBrightness) {
            val brightInt = (params.brightness * 100f).roundToInt().coerceIn(-25, 25)
            lookBrightnessSeekBar.progress = (brightInt + 25).coerceIn(0, 50)
            lookBrightnessValue.text = formatSigned(brightInt)
        }
        if (!userDraggingVignette) {
            val vigPct = (params.vignette * 100f).roundToInt().coerceIn(0, 60)
            lookVignetteSeekBar.progress = vigPct
            lookVignetteValue.text = getString(R.string.fmt_percent, vigPct)
        }
        suppressLookListeners = false
    }

    private fun updateOverlayVisibility(state: CompanionService.ServiceState) {
        val showOverlay = isVideoStreaming(state) && previewEnabled
        gridOverlayView.visibility = if (showOverlay && gridEnabled) View.VISIBLE else View.GONE
        if (!showOverlay) {
            focusReticleView.clear()
        }
    }

    private fun updateViewfinderAspect(state: CompanionService.ServiceState, videoActive: Boolean) {
        val isPortrait = videoActive && state.streamHeight > state.streamWidth
        val key = if (isPortrait) "portrait" else "landscape"
        if (key == lastViewfinderAspectKey) return
        lastViewfinderAspectKey = key

        viewfinderFrame.post {
            val width = viewfinderFrame.width
            if (width <= 0) {
                lastViewfinderAspectKey = ""
                return@post
            }
            val targetHeight = if (isPortrait) {
                val ideal = (width * 16f / 9f).roundToInt()
                val maxH = (resources.displayMetrics.heightPixels * 0.42f).roundToInt().coerceAtMost(dp(340))
                ideal.coerceAtMost(maxH)
            } else {
                (width * 9f / 16f).roundToInt().coerceIn(dp(184), dp(240))
            }
            val lp = viewfinderFrame.layoutParams
            if (lp.height != targetHeight) {
                lp.height = targetHeight
                viewfinderFrame.layoutParams = lp
            }
        }
    }

    private fun setTextIfChanged(view: TextView, value: CharSequence) {
        if (view.text?.toString() != value.toString()) {
            view.text = value
        }
    }

    private fun setTextResIfChanged(view: TextView, resId: Int) {
        setTextIfChanged(view, getString(resId))
    }

    private fun setVisibilityIfChanged(view: View, visibility: Int) {
        if (view.visibility != visibility) {
            view.visibility = visibility
        }
    }

    private fun setTextColorIfChanged(view: TextView, color: Int) {
        if (view.currentTextColor != color) {
            view.setTextColor(color)
        }
    }

    private fun setBgResIfChanged(view: View, resId: Int) {
        val prev = view.tag as? Int
        if (prev != resId) {
            view.tag = resId
            view.setBackgroundResource(resId)
        }
    }

    private fun renderTelemetry(state: CompanionService.ServiceState) {
        val show = state.running || state.streaming
        setVisibilityIfChanged(telemetryContainer, if (show) View.VISIBLE else View.GONE)
        if (!show) return

        val videoActive = isVideoStreaming(state)
        val dash = getString(R.string.telemetry_dash)

        setTextIfChanged(
            telResFps,
            when {
                videoActive -> getString(
                    R.string.telemetry_res_fps_fmt,
                    state.streamHeight,
                    state.actualFps,
                )
                state.streaming -> getString(R.string.controls_badge_audio)
                else -> getString(R.string.status_pill_listening)
            },
        )

        setTextIfChanged(
            telBitrate,
            if (state.streaming && state.bitrateMbps > 0) {
                getString(R.string.telemetry_bitrate_fmt, state.bitrateMbps)
            } else {
                dash
            },
        )

        if (state.streaming) {
            setTextIfChanged(telDrops, getString(R.string.telemetry_drops_fmt, state.droppedFrames))
            setTextColorIfChanged(
                telDrops,
                ContextCompat.getColor(
                    this,
                    if (state.droppedFrames > 0) R.color.status_warn else R.color.text_secondary,
                ),
            )
        } else {
            setTextIfChanged(telDrops, dash)
            setTextColorIfChanged(telDrops, ContextCompat.getColor(this, R.color.text_secondary))
        }

        if (state.batteryPct > 0) {
            setTextIfChanged(telBattery, getString(R.string.telemetry_battery_fmt, state.batteryPct))
            val battColor = when {
                state.batteryPct <= 10 -> R.color.status_hot
                state.batteryPct <= 20 -> R.color.status_warn
                else -> R.color.text_primary
            }
            setTextColorIfChanged(telBattery, ContextCompat.getColor(this, battColor))
        } else {
            setTextIfChanged(telBattery, dash)
            setTextColorIfChanged(telBattery, ContextCompat.getColor(this, R.color.text_secondary))
        }

        if (state.batteryTempC > 0f) {
            val tempC = state.batteryTempC.roundToInt()
            setTextIfChanged(telTemp, getString(R.string.telemetry_temp_fmt, tempC))
            when {
                state.batteryTempC >= 42f -> {
                    setBgResIfChanged(telTemp, R.drawable.bg_telemetry_hot)
                    setTextColorIfChanged(telTemp, ContextCompat.getColor(this, R.color.status_hot))
                }
                state.batteryTempC >= 40f -> {
                    setBgResIfChanged(telTemp, R.drawable.bg_telemetry_warn)
                    setTextColorIfChanged(telTemp, ContextCompat.getColor(this, R.color.status_warn))
                }
                else -> {
                    setBgResIfChanged(telTemp, R.drawable.bg_telemetry_chip)
                    setTextColorIfChanged(telTemp, ContextCompat.getColor(this, R.color.text_primary))
                }
            }
        } else {
            setTextIfChanged(telTemp, dash)
            setBgResIfChanged(telTemp, R.drawable.bg_telemetry_chip)
            setTextColorIfChanged(telTemp, ContextCompat.getColor(this, R.color.text_secondary))
        }

        setTextIfChanged(telElapsed, if (state.streaming) formatElapsed(state.streamElapsedSec) else dash)

        if (state.streaming && state.rttMs > 0) {
            setTextIfChanged(telRtt, getString(R.string.telemetry_rtt_fmt, state.rttMs))
            setVisibilityIfChanged(telRtt, View.VISIBLE)
        } else {
            setVisibilityIfChanged(telRtt, View.GONE)
        }
    }

    private fun renderCameraControls(state: CompanionService.ServiceState) {
        val videoActive = isVideoStreaming(state)
        controlsInteractiveGroup.alpha = if (videoActive) 1.0f else 0.45f

        when {
            videoActive -> {
                controlsStatusBadge.setText(R.string.controls_badge_live)
                controlsStatusBadge.setBackgroundResource(R.drawable.bg_badge_live)
                controlsStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_live))
            }
            state.streaming -> {
                controlsStatusBadge.setText(R.string.controls_badge_audio)
                controlsStatusBadge.setBackgroundResource(R.drawable.bg_badge_muted)
                controlsStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
            else -> {
                controlsStatusBadge.setText(R.string.controls_badge_idle)
                controlsStatusBadge.setBackgroundResource(R.drawable.bg_badge_muted)
                controlsStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        // Zoom
        val minZ = state.minZoom.coerceAtLeast(0.1f)
        val maxZ = state.maxZoom.coerceAtLeast(minZ)
        currentMinZoom = minZ
        currentMaxZoom = maxZ

        val show05 = minZ <= 0.6f
        val show2 = maxZ >= 2.0f
        btnZoom05.visibility = if (show05) View.VISIBLE else View.GONE
        btnZoom2.visibility = if (show2) View.VISIBLE else View.GONE

        val zoomRangeUsable = videoActive && maxZ > minZ + 0.01f
        zoomSeekBar.isEnabled = zoomRangeUsable
        btnZoom05.isEnabled = zoomRangeUsable
        btnZoom1.isEnabled = zoomRangeUsable
        btnZoom2.isEnabled = zoomRangeUsable

        if (!userDraggingZoom) {
            currentZoomRatio = state.zoomRatio.coerceIn(minZ, maxZ)
            zoomValueText.text = getString(R.string.zoom_value_fmt, currentZoomRatio)
            suppressZoomListener = true
            zoomSeekBar.progress = zoomToProgress(currentZoomRatio, minZ, maxZ)
            suppressZoomListener = false
            updateZoomPresetSelection(currentZoomRatio)
        }

        // Exposure (EV)
        val evMin = state.exposureMin
        val evMax = state.exposureMax.coerceAtLeast(evMin)
        currentEvMin = evMin
        currentEvMax = evMax
        val evSteps = (evMax - evMin).coerceAtLeast(0)
        val evUsable = videoActive && evSteps > 0
        exposureSeekBar.isEnabled = evUsable
        if (!userDraggingEv) {
            suppressEvListener = true
            exposureSeekBar.max = evSteps
            val clampedEv = state.exposureEv.coerceIn(evMin, evMax)
            exposureSeekBar.progress = (clampedEv - evMin).coerceIn(0, evSteps)
            exposureValueText.text = formatEv(clampedEv)
            suppressEvListener = false
        }

        // Quick toggles
        btnTorch.isEnabled = videoActive && state.torchSupported
        btnTorch.isSelected = videoActive && state.torchEnabled
        btnAeAfLock.isEnabled = videoActive
        btnAeAfLock.isSelected = videoActive && state.aeAfLocked
        btnMirror.isEnabled = videoActive
        btnMirror.isSelected = state.mirrorFront
        btnGrid.isSelected = gridEnabled
        updatePreviewToggleUi()
    }

    private fun applyZoomLocalAndRemote(ratio: Float, forceSend: Boolean) {
        val clamped = ratio.coerceIn(currentMinZoom, currentMaxZoom)
        currentZoomRatio = clamped
        zoomValueText.text = getString(R.string.zoom_value_fmt, clamped)
        updateZoomPresetSelection(clamped)

        if (!userDraggingZoom) {
            suppressZoomListener = true
            zoomSeekBar.progress = zoomToProgress(clamped, currentMinZoom, currentMaxZoom)
            suppressZoomListener = false
        }

        if (forceSend || abs(clamped - lastSentZoom) >= 0.02f) {
            lastSentZoom = clamped
            service?.setZoomRatio(clamped)
        }
    }

    private fun updateZoomPresetSelection(ratio: Float) {
        btnZoom05.isSelected = abs(ratio - 0.5f) < 0.08f
        btnZoom1.isSelected = abs(ratio - 1.0f) < 0.08f
        btnZoom2.isSelected = abs(ratio - 2.0f) < 0.12f
    }

    private fun renderAddresses(addresses: List<NetworkUtils.LocalAddress>, port: Int) {
        val key = "$port|" + addresses.joinToString(";") { "${it.label}:${it.ip}" }
        if (key == renderedAddressesKey) return
        renderedAddressesKey = key

        addressesListContainer.removeAllViews()
        if (addresses.isEmpty()) {
            addressesEmptyText.visibility = View.VISIBLE
            return
        }
        addressesEmptyText.visibility = View.GONE
        val inflater = LayoutInflater.from(this)
        for (addr in addresses) {
            val endpoint = "${addr.ip}:$port"
            val row = inflater.inflate(R.layout.item_address, addressesListContainer, false)
            row.findViewById<TextView>(R.id.addressLabelText).text = addr.label
            row.findViewById<TextView>(R.id.addressValueText).text = endpoint
            row.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("PhoneCam address", endpoint))
                Toast.makeText(this, getString(R.string.copied_address, endpoint), Toast.LENGTH_SHORT).show()
            }
            addressesListContainer.addView(row)
        }
    }

    private fun renderPairedDevices(devices: List<IdentityStore.PairedDevice>) {
        val key = devices.joinToString("|") { "${it.deviceId}:${it.name}:${it.sha256}" }
        if (key == renderedPairedKey) return
        renderedPairedKey = key

        pairedListContainer.removeAllViews()
        if (devices.isEmpty()) {
            pairedEmptyText.visibility = View.VISIBLE
            pairedCountBadge.visibility = View.GONE
            return
        }
        pairedEmptyText.visibility = View.GONE
        pairedCountBadge.visibility = View.VISIBLE
        pairedCountBadge.text = devices.size.toString()

        val inflater = LayoutInflater.from(this)
        for (device in devices) {
            val row = inflater.inflate(R.layout.item_paired_device, pairedListContainer, false)
            row.findViewById<TextView>(R.id.deviceNameText).text = device.name
            row.findViewById<TextView>(R.id.deviceIdText).text = device.sha256.take(16)
            row.findViewById<Button>(R.id.btnUnpair).setOnClickListener {
                confirmUnpairDevice(device)
            }
            pairedListContainer.addView(row)
        }
    }

    private fun confirmUnpairDevice(device: IdentityStore.PairedDevice) {
        MaterialAlertDialogBuilder(this, R.style.Theme_PhoneCamCompanion_Dialog)
            .setTitle(R.string.unpair_confirm_title)
            .setMessage(getString(R.string.unpair_confirm_message, device.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.action_unpair) { _, _ ->
                service?.unpairDevice(device.deviceId)
            }
            .show()
    }

    private fun renderDimOverlay(state: CompanionService.ServiceState) {
        if (!isDimmed) return
        val batt = if (state.batteryPct > 0) {
            getString(R.string.telemetry_battery_fmt, state.batteryPct)
        } else {
            getString(R.string.telemetry_dash)
        }
        dimStatusText.text = when {
            state.streaming -> {
                val resLabel = if (isVideoStreaming(state)) "${state.streamHeight}p" else "AUDIO"
                val elapsed = formatElapsed(state.streamElapsedSec)
                if (isVideoStreaming(state) && localLookParams.preset != StudioLook.Preset.NATURAL) {
                    getString(R.string.dim_status_rec, elapsed, resLabel, labelResFor(localLookParams.preset), batt)
                } else {
                    getString(R.string.dim_status_rec_nolook, elapsed, resLabel, batt)
                }
            }
            state.running -> getString(R.string.dim_status_listening, batt)
            else -> getString(R.string.dim_status_standby, batt)
        }
    }

    private fun showInlineError(msg: String) {
        errorBanner.text = msg
        errorBanner.visibility = View.VISIBLE
    }

    private fun setDimmed(enable: Boolean) {
        isDimmed = enable
        dimOverlay.visibility = if (enable) View.VISIBLE else View.GONE
        val params = window.attributes
        params.screenBrightness = if (enable) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = params
        if (enable) {
            renderDimOverlay(lastState)
        }
    }

    private fun swatchResFor(preset: StudioLook.Preset): Int = when (preset) {
        StudioLook.Preset.NATURAL -> R.drawable.ic_look_swatch_natural
        StudioLook.Preset.CLEAN, StudioLook.Preset.BALANCED -> R.drawable.ic_look_swatch_clean
        StudioLook.Preset.SOFT_SKIN -> R.drawable.ic_look_swatch_soft_skin
        StudioLook.Preset.WARM -> R.drawable.ic_look_swatch_warm
        StudioLook.Preset.CINEMA -> R.drawable.ic_look_swatch_cinema
        StudioLook.Preset.BW -> R.drawable.ic_look_swatch_bw
    }

    private fun labelResFor(preset: StudioLook.Preset): String = when (preset) {
        StudioLook.Preset.NATURAL -> getString(R.string.look_natural)
        StudioLook.Preset.CLEAN -> getString(R.string.look_clean)
        StudioLook.Preset.SOFT_SKIN -> getString(R.string.look_soft_skin)
        StudioLook.Preset.WARM -> getString(R.string.look_warm)
        StudioLook.Preset.CINEMA -> getString(R.string.look_cinema)
        StudioLook.Preset.BW -> getString(R.string.look_bw)
        StudioLook.Preset.BALANCED -> getString(R.string.look_balanced)
    }

    private fun zoomToProgress(ratio: Float, min: Float, max: Float): Int {
        if (max <= min + 0.001f) return 0
        val clamped = ratio.coerceIn(min, max)
        val norm = ln(clamped / min) / ln(max / min)
        return (norm * ZOOM_SEEK_MAX).roundToInt().coerceIn(0, ZOOM_SEEK_MAX)
    }

    private fun progressToZoom(progress: Int, min: Float, max: Float): Float {
        if (max <= min + 0.001f) return min
        val frac = (progress.toFloat() / ZOOM_SEEK_MAX).coerceIn(0f, 1f)
        return (min * (max / min).toDouble().pow(frac.toDouble())).toFloat().coerceIn(min, max)
    }

    private fun formatEv(ev: Int): String {
        val sign = if (ev >= 0) "+" else ""
        return getString(R.string.ev_value_fmt, "$sign$ev")
    }

    private fun formatSigned(value: Int): String {
        val sign = if (value > 0) "+" else ""
        return getString(R.string.fmt_signed_int, sign, value)
    }

    private fun formatElapsed(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        val hrs = s / 3600
        val mins = (s % 3600) / 60
        val secs = s % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val PREFS_NAME = "phonecam_prefs"
        private const val PREF_AUTO_LISTEN = "auto_listen"
        private const val PREF_GRID_ENABLED = "grid_enabled"
        private const val KEY_LOOK_PRESET = "look_preset"
        private const val KEY_LOOK_INTENSITY = "look_intensity"
        private const val KEY_LOOK_BRIGHTNESS = "look_brightness"
        private const val KEY_LOOK_WARMTH = "look_warmth"
        private const val KEY_LOOK_VIGNETTE = "look_vignette"
        private const val STATE_ACTIVE_TAB = "state_active_tab"
        private const val STATE_ACTIVE_TRAY = "state_active_tray"
        private const val ZOOM_SEEK_MAX = 1000
    }
}

/**
 * Light, crisp rule-of-thirds composition grid drawn over the live viewfinder.
 */
class RuleOfThirdsView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.grid_line)
        strokeWidth = context.resources.displayMetrics.density * 0.85f
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val x1 = w / 3f
        val x2 = w * 2f / 3f
        val y1 = h / 3f
        val y2 = h * 2f / 3f

        canvas.drawLine(x1, 0f, x1, h, linePaint)
        canvas.drawLine(x2, 0f, x2, h, linePaint)
        canvas.drawLine(0f, y1, w, y1, linePaint)
        canvas.drawLine(0f, y2, w, y2, linePaint)

        val cx = w / 2f
        val cy = h / 2f
        val tick = resources.displayMetrics.density * 6f
        canvas.drawLine(cx - tick, cy, cx + tick, cy, linePaint)
        canvas.drawLine(cx, cy - tick, cx, cy + tick, linePaint)
    }
}

/**
 * Animated tap-to-focus reticle overlay.
 */
class FocusReticleView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val baseRadius = density * 28f
    private val cornerRadius = density * 8f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.focus_reticle)
        strokeWidth = density * 1.8f
        style = Paint.Style.STROKE
    }
    private val rect = RectF()

    private var focusX = -1f
    private var focusY = -1f
    private var scale = 1f
    private var ringAlpha = 0f
    private var animator: ValueAnimator? = null

    fun showAt(x: Float, y: Float) {
        animator?.cancel()
        focusX = x
        focusY = y
        scale = 1.38f
        ringAlpha = 1f
        visibility = VISIBLE

        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val t = va.animatedFraction
                scale = if (t < 0.25f) {
                    1.38f - 0.38f * (t / 0.25f)
                } else {
                    1.0f
                }
                ringAlpha = if (t < 0.65f) {
                    1f
                } else {
                    (1f - (t - 0.65f) / 0.35f).coerceIn(0f, 1f)
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    ringAlpha = 0f
                    invalidate()
                }
            })
            start()
        }
        invalidate()
    }

    fun clear() {
        animator?.cancel()
        ringAlpha = 0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (ringAlpha <= 0f || focusX < 0f || focusY < 0f) return
        val r = baseRadius * scale
        paint.alpha = (ringAlpha * 255).toInt().coerceIn(0, 255)
        rect.set(focusX - r, focusY - r, focusX + r, focusY + r)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)

        val dot = density * 2.2f
        canvas.drawCircle(focusX, focusY, dot, paint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
