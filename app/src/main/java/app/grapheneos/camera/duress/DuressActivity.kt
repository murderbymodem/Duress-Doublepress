package app.grapheneos.camera.duress

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.format.DateUtils
import android.util.Log
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import app.grapheneos.camera.R
import app.grapheneos.camera.alert.DuressAlert
import app.grapheneos.camera.databinding.ActivityDuressBinding
import app.grapheneos.camera.ui.activities.InAppGallery
import app.grapheneos.camera.ui.seekbar.ZoomBar
import app.grapheneos.camera.util.CameraControl

/**
 * Records from the moment it's opened. Only the phone's owner can end it, by holding the stop button.
 *
 * Opened by the power button, the screen stays black but for the red dot until the button is pressed again.
 */
class DuressActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDuressBinding
    private var shownZoom: Zoom? = null
    private var status = RecorderStatus()
    private var previews = emptyMap<Side, Preview>()
    private var shownPreviews = emptyMap<Side, Preview>()
    private var visible = false

    /** The screen is black. Always changed through [setStealth]. */
    private var stealth = false

    /** Something of ours is on top, so being hidden doesn't mean the user has left. */
    private var showingOther = false

    private val listener = { status: RecorderStatus, previews: Map<Side, Preview> -> show(status, previews) }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        showingOther = false
        if (canRecord()) begin() else show(status, previews)
    }

    private val tick = object : Runnable {
        override fun run() {
            showTimer()
            binding.root.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before inflating anything: this is what the app is for
        val record = shouldRecord(intent) && savedInstanceState?.getBoolean(KEY_STOPPED) != true
        if (record && canRecord()) DuressRecorder.start(this)

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityDuressBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            // Also while the status bar is hidden, so that nothing moves when it returns
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val margin = (16 * resources.displayMetrics.density).toInt()
            binding.controls.updatePadding(top = bars.top + margin, bottom = bars.bottom + margin)
            insets
        }
        binding.root.viewTreeObserver.addOnGlobalLayoutListener(::placeStealthDot)
        setUpStop()
        setUpZoom()
        onBackPressedDispatcher.addCallback(this, stealthBack)
        setStealth(savedInstanceState?.getBoolean(KEY_STEALTH) ?: startsStealthy(intent))
        binding.again.setOnClickListener { begin() }
        binding.view.setOnClickListener {
            unlockThen(
                Intent(this, InAppGallery::class.java).putExtra(InAppGallery.INTENT_KEY_VIDEO_ONLY_MODE, true)
            )
        }
        binding.cancelAlert.setOnClickListener { ifOwner(R.string.duress_cancel_alert) { DuressAlert.disarm(this) } }
        binding.setup.setOnClickListener { unlockThen(Intent(this, SetupActivity::class.java)) }
        if (record && !canRecord()) begin()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        setStealth(startsStealthy(intent))
        if (shouldRecord(intent)) begin()
    }

    private fun shouldRecord(intent: Intent) = !intent.getBooleanExtra(EXTRA_VIEW_ONLY, false)

    private fun canRecord() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun begin() {
        if (canRecord()) {
            DuressRecorder.start(this)
            return
        }
        val request = {
            showingOther = true
            permissions.launch(
                arrayOf(
                    Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS, *LocationTracker.PERMISSIONS
                )
            )
        }
        // Android can't ask for permissions on top of the lock screen
        whenUnlocked(request)
    }

    override fun onStart() {
        super.onStart()
        showingOther = false
        visible = true
        DuressRecorder.addListener(listener)
        tick.run()
    }

    override fun onResume() {
        super.onResume()
        keepAlive()
    }

    /** Android only lets an app that's on screen arrange to use the camera off screen. */
    private fun keepAlive() {
        if (DuressRecorder.status.active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            DuressService.start(this)
        }
    }

    override fun onStop() {
        super.onStop()
        visible = false
        showPreviews(emptyMap())
        DuressRecorder.removeListener(listener)
        binding.root.removeCallbacks(tick)
        if (!DuressRecorder.status.active && !showingOther && !isChangingConfigurations) {
            // So that the next time it's opened, however that happens, it records
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_STOPPED, !DuressRecorder.status.active)
        outState.putBoolean(KEY_STEALTH, stealth)
    }

    private fun whenUnlocked(action: () -> Unit) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) {
            action()
            return
        }
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = action()
        })
    }

    private fun unlockThen(intent: Intent) = whenUnlocked {
        showingOther = true
        startActivity(intent)
    }

    // region Stealth

    /** The power button opens the app as a camera. Its icon doesn't: whoever taps that is looking at it. */
    private fun startsStealthy(intent: Intent) = canRecord() && shouldRecord(intent) && when (intent.action) {
        MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA,
        MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE,
        MediaStore.INTENT_ACTION_VIDEO_CAMERA -> true
        else -> false
    }

    private fun setStealth(value: Boolean) {
        stealth = value
        stealthBack.isEnabled = value
        binding.cover.isVisible = value
        // The navigation bar isn't hidden, as Android explains that with a bright message.
        // Dark on black, it can't be seen either.
        window.isNavigationBarContrastEnforced = !value
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightNavigationBars = value
            if (value) hide(WindowInsetsCompat.Type.statusBars()) else show(WindowInsetsCompat.Type.statusBars())
        }
        showPreviews(if (visible && !value) previews else emptyMap())
    }

    /** Apps aren't told of the power button, but nothing else turns off a screen that's kept on. */
    override fun onPause() {
        super.onPause()
        if (!stealth || getSystemService(PowerManager::class.java).isInteractive) return
        Log.i("DuressActivity", "power button pressed, showing the picture")
        setStealth(false)
        turnScreenOn()
    }

    /** If Android doesn't allow it, the next press of the button does it. */
    @Suppress("DEPRECATION") // the replacement needs an activity launch, which Android blocks by now
    private fun turnScreenOn() {
        try {
            getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "duress:show"
            ).acquire(1000)
        } catch (e: Exception) {
            Log.w("DuressActivity", "unable to turn the screen on", e)
        }
    }

    /** Exactly over the dot that the picture has, wherever the timer's width puts that. */
    private fun placeStealthDot() {
        val place = Rect()
        binding.root.offsetDescendantRectToMyCoords(binding.dot, place)
        binding.stealthDot.translationX = place.left.toFloat()
        binding.stealthDot.translationY = place.top.toFloat()
    }

    private val stealthBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {}
    }

    /** Went to another app, so coming back is on purpose. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (stealth) setStealth(false)
    }

    // endregion

    // region Display

    private fun show(status: RecorderStatus, previews: Map<Side, Preview>) {
        val started = status.since != 0L && this.status.since == 0L
        if (status.active && !this.status.active) keepAlive()
        this.status = status
        this.previews = previews
        if (started) {
            // Felt without looking at the screen
            binding.root.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
        showPreviews(if (visible && !stealth) previews else emptyMap())

        val busy = status.active || status.finishing
        binding.controls.isVisible = busy
        binding.stopped.isVisible = !busy
        binding.stop.isEnabled = status.active
        binding.stop.setText(if (status.finishing) R.string.duress_saving else R.string.duress_hold_to_stop)
        binding.feeds.text = listOfNotNull(
            describe(R.string.duress_rear, status.rear),
            describe(R.string.duress_front, status.front),
            getString(
                if (status.audio) R.string.duress_mic else R.string.duress_feed_failed,
                getString(R.string.duress_mic)
            ),
            getString(
                when (status.location) {
                    LocationState.FOUND -> R.string.duress_gps
                    LocationState.SEARCHING -> R.string.duress_gps_searching
                    LocationState.UNAVAILABLE -> R.string.duress_gps_none
                }
            ),
        ).joinToString("  ·  ")
        binding.message.setText(
            when {
                !canRecord() -> R.string.duress_permission
                status.stopReason == StopReason.STORAGE_FULL -> R.string.duress_stopped_full
                else -> R.string.duress_stopped
            }
        )
        binding.again.setText(
            if (canRecord()) R.string.duress_record_again else R.string.duress_permission_button
        )
        showTimer()
        if (status.zoom != shownZoom) {
            // Not for the 1x that every recording starts at
            binding.zoomBar.updateThumb(shownZoom != null && status.zoom != null)
            shownZoom = status.zoom
        }
    }

    private fun describe(name: Int, feed: FeedStatus): String? = when (feed.state) {
        FeedState.OFF -> null
        FeedState.STARTING -> getString(R.string.duress_feed_starting, getString(name))
        FeedState.RECORDING -> getString(R.string.duress_feed_recording, getString(name), feed.size?.label)
        FeedState.FAILED -> getString(R.string.duress_feed_failed, getString(name))
    }

    private fun showAlert() {
        val alert = DuressAlert.status
        binding.alert.isVisible = alert != null
        // Someone who only sees the recording end mustn't be able to call off the alert
        binding.cancelAlert.isVisible = alert != null && alert.sent < alert.people
        if (alert == null) return
        val seconds = (alert.deadline - System.currentTimeMillis() + 999) / 1000
        binding.alert.text = when {
            seconds > 0 -> resources.getQuantityString(
                R.plurals.duress_alert_in, alert.people, alert.people, DateUtils.formatElapsedTime(seconds)
            )
            alert.sent == alert.people -> resources.getQuantityString(R.plurals.duress_alert_sent, alert.sent, alert.sent)
            else -> getString(R.string.duress_alert_sending, alert.sent, alert.people)
        }
    }

    private fun showTimer() {
        showAlert()
        val recording = listOf(status.rear, status.front).any { it.state == FeedState.RECORDING }
        // The dot must never claim a recording that isn't happening
        binding.dot.visibility = if (recording) View.VISIBLE else View.INVISIBLE
        binding.stealthDot.visibility = if (recording) View.VISIBLE else View.INVISIBLE
        binding.timer.text = if (recording) {
            DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - status.since) / 1000)
        } else {
            getString(if (status.finishing) R.string.duress_saving else R.string.duress_starting)
        }
    }

    private fun showPreviews(wanted: Map<Side, Preview>) {
        if (wanted == shownPreviews) return
        for ((side, container) in mapOf(Side.REAR to binding.rearPreview, Side.FRONT to binding.frontPreview)) {
            val preview = wanted[side]
            if (preview === shownPreviews[side]) continue
            container.removeAllViews()
            // Always a new view: one that has already drawn a texture never attaches another
            if (preview != null) container.addView(createPreview(preview))
        }
        shownPreviews = wanted
        DuressRecorder.setVisiblePreviews(wanted.values.toSet())
    }

    private fun createPreview(preview: Preview) = TextureView(this).apply {
        setSurfaceTexture(preview.texture)
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

            // The camera may still be drawing to it, and it's needed when the user returns
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = false
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
        }
        addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            // Fill the view, cropping what doesn't fit. The image arrives stretched to the view.
            val viewWidth = (right - left).toFloat()
            val viewHeight = (bottom - top).toFloat()
            val sideways = preview.sensorOrientation % 180 != 0
            val width = (if (sideways) preview.size.height else preview.size.width).toFloat()
            val height = (if (sideways) preview.size.width else preview.size.height).toFloat()
            val scale = maxOf(viewWidth / width, viewHeight / height)
            setTransform(Matrix().apply {
                setScale(width * scale / viewWidth, height * scale / viewHeight, viewWidth / 2, viewHeight / 2)
            })
        }
    }

    /** The same slider, pinch and zoom keys as the normal camera has. */
    @SuppressLint("ClickableViewAccessibility") // the slider is what accessibility services use
    private fun setUpZoom() {
        binding.zoomBar.setTarget(object : ZoomBar.Target {
            override val zoomState get() = status.zoom
            override val panel get() = binding.zoomBarPanel
            override fun setLinearZoom(linearZoom: Float) {
                status.zoom?.let { DuressRecorder.setZoom(it.atLinear(linearZoom).zoomRatio) }
            }
        })
        binding.zoomBar.updateThumb(false)

        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var ratio = 1f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                ratio = status.zoom?.zoomRatio ?: return false
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                // Kept here, as the recorder's answer lags behind the fingers
                ratio = status.zoom?.at(ratio * detector.scaleFactor)?.zoomRatio ?: return false
                DuressRecorder.setZoom(ratio)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (status.zoom != null) binding.zoomBar.showPanel()
                return true
            }
        })
        // However long it's held: hands may be slow or unsteady
        tap.setIsLongpressEnabled(false)
        binding.controls.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            tap.onTouchEvent(event)
            true
        }
    }

    private val cameraControl = CameraControl({ status.zoom }, DuressRecorder::setZoom)

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_ZOOM_IN -> cameraControl.zoomIn()
            KeyEvent.KEYCODE_ZOOM_OUT -> cameraControl.zoomOut()
            else -> return super.onKeyUp(keyCode, event)
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility") // accessibility services use the click listener
    private fun setUpStop() {
        var hold: ValueAnimator? = null
        binding.stop.setOnClickListener { ifOwner(R.string.duress_stop_title) { DuressRecorder.stop() } }
        binding.stop.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    binding.holdProgress.isVisible = true
                    // Handler based, as animations can be turned off in the system settings
                    val start = SystemClock.uptimeMillis()
                    hold = ValueAnimator.ofInt(0, 100).setDuration(HOLD_MS).apply {
                        addUpdateListener {
                            val elapsed = SystemClock.uptimeMillis() - start
                            binding.holdProgress.progress = (elapsed * 100 / HOLD_MS).toInt().coerceAtMost(100)
                        }
                        addListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                binding.holdProgress.visibility = View.INVISIBLE
                            }
                        })
                        start()
                    }
                    view.postDelayed(stopAfterHold, HOLD_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    view.removeCallbacks(stopAfterHold)
                    hold?.cancel()
                }
            }
            true
        }
    }

    private val stopAfterHold = Runnable {
        binding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        ifOwner(R.string.duress_stop_title) { DuressRecorder.stop() }
    }

    /**
     * Whoever takes the phone mustn't be able to end the recording. That it's unlocked doesn't make
     * them its owner: opening the app from an unlocked phone leaves it so. Recording goes on meanwhile.
     */
    private fun ifOwner(title: Int, action: () -> Unit) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        when {
            !keyguard.isDeviceSecure -> action()
            // Asks for the same things as below
            keyguard.isDeviceLocked -> whenUnlocked(action)
            else -> whenUnlocked {
                BiometricPrompt.Builder(this)
                    .setTitle(getString(title))
                    .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
                    .build()
                    .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                            action()
                    })
            }
        }
    }

    // endregion

    companion object {
        /** Show what's going on without starting a recording. */
        const val EXTRA_VIEW_ONLY = "view_only"
        private const val KEY_STOPPED = "stopped"
        private const val KEY_STEALTH = "stealth"
        private const val HOLD_MS = 1000L
    }
}
