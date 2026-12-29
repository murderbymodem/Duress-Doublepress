package app.grapheneos.camera.incident

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import app.grapheneos.camera.R
import app.grapheneos.camera.databinding.ActivityIncidentBinding
import app.grapheneos.camera.ui.activities.InAppGallery

/** Records from the moment it's opened. Only holding the stop button ends it. */
class IncidentActivity : AppCompatActivity() {
    private lateinit var binding: ActivityIncidentBinding
    private var status = RecorderStatus()
    private var previews = emptyMap<Side, Preview>()
    private var shownPreviews = emptyMap<Side, Preview>()
    private var visible = false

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
        if (record && canRecord()) IncidentRecorder.start(this)

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityIncidentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val margin = (16 * resources.displayMetrics.density).toInt()
            binding.controls.updatePadding(top = bars.top + margin, bottom = bars.bottom + margin)
            insets
        }
        setUpStop()
        binding.again.setOnClickListener { begin() }
        binding.view.setOnClickListener {
            unlockThen(
                Intent(this, InAppGallery::class.java).putExtra(InAppGallery.INTENT_KEY_VIDEO_ONLY_MODE, true)
            )
        }
        binding.setup.setOnClickListener { unlockThen(Intent(this, SetupActivity::class.java)) }
        if (record && !canRecord()) begin()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldRecord(intent)) begin()
    }

    private fun shouldRecord(intent: Intent) = !intent.getBooleanExtra(EXTRA_VIEW_ONLY, false)

    private fun canRecord() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun begin() {
        if (canRecord()) {
            IncidentRecorder.start(this)
            return
        }
        val request = {
            showingOther = true
            permissions.launch(
                arrayOf(
                    Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS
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
        IncidentRecorder.addListener(listener)
        tick.run()
    }

    override fun onResume() {
        super.onResume()
        keepAlive()
    }

    /** Android only lets an app that's on screen arrange to use the camera off screen. */
    private fun keepAlive() {
        if (IncidentRecorder.status.active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            IncidentService.start(this)
        }
    }

    override fun onStop() {
        super.onStop()
        visible = false
        showPreviews(emptyMap())
        IncidentRecorder.removeListener(listener)
        binding.root.removeCallbacks(tick)
        if (!IncidentRecorder.status.active && !showingOther && !isChangingConfigurations) {
            // So that the next time it's opened, however that happens, it records
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_STOPPED, !IncidentRecorder.status.active)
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
        showPreviews(if (visible) previews else emptyMap())

        val busy = status.active || status.finishing
        binding.controls.isVisible = busy
        binding.stopped.isVisible = !busy
        binding.stop.isEnabled = status.active
        binding.stop.setText(if (status.finishing) R.string.incident_saving else R.string.incident_hold_to_stop)
        binding.feeds.text = listOfNotNull(
            describe(R.string.incident_rear, status.rear),
            describe(R.string.incident_front, status.front),
            getString(
                if (status.audio) R.string.incident_mic else R.string.incident_feed_failed,
                getString(R.string.incident_mic)
            ),
        ).joinToString("  ·  ")
        binding.message.setText(
            when {
                !canRecord() -> R.string.incident_permission
                status.stopReason == StopReason.STORAGE_FULL -> R.string.incident_stopped_full
                else -> R.string.incident_stopped
            }
        )
        binding.again.setText(
            if (canRecord()) R.string.incident_record_again else R.string.incident_permission_button
        )
        showTimer()
    }

    private fun describe(name: Int, feed: FeedStatus): String? = when (feed.state) {
        FeedState.OFF -> null
        FeedState.STARTING -> getString(R.string.incident_feed_starting, getString(name))
        FeedState.RECORDING -> getString(R.string.incident_feed_recording, getString(name), feed.size?.label)
        FeedState.FAILED -> getString(R.string.incident_feed_failed, getString(name))
    }

    private fun showTimer() {
        val recording = listOf(status.rear, status.front).any { it.state == FeedState.RECORDING }
        // The dot must never claim a recording that isn't happening
        binding.dot.visibility = if (recording) View.VISIBLE else View.INVISIBLE
        binding.timer.text = if (recording) {
            DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - status.since) / 1000)
        } else {
            getString(if (status.finishing) R.string.incident_saving else R.string.incident_starting)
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
        IncidentRecorder.setVisiblePreviews(wanted.values.toSet())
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

    @SuppressLint("ClickableViewAccessibility") // accessibility services use the click listener
    private fun setUpStop() {
        var hold: ValueAnimator? = null
        binding.stop.setOnClickListener { IncidentRecorder.stop() }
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
        IncidentRecorder.stop()
    }

    // endregion

    companion object {
        /** Show what's going on without starting a recording. */
        const val EXTRA_VIEW_ONLY = "view_only"
        private const val KEY_STOPPED = "stopped"
        private const val HOLD_MS = 1000L
    }
}
