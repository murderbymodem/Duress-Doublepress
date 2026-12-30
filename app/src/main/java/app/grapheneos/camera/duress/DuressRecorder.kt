package app.grapheneos.camera.duress

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import app.grapheneos.camera.alert.DuressAlert
import app.grapheneos.camera.backup.BackupQueue
import app.grapheneos.camera.backup.Piece
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

enum class Side { REAR, FRONT }

enum class FeedState { OFF, STARTING, RECORDING, FAILED }

enum class StopReason { USER, STORAGE_FULL }

enum class LocationState { UNAVAILABLE, SEARCHING, FOUND }

data class FeedStatus(val state: FeedState = FeedState.OFF, val size: VideoSize? = null)

data class RecorderStatus(
    /** Whether a recording is under way, including while cameras are (re)starting. */
    val active: Boolean = false,
    /** [SystemClock.elapsedRealtime] of the first recorded frame, 0 before it. */
    val since: Long = 0,
    val rear: FeedStatus = FeedStatus(),
    val front: FeedStatus = FeedStatus(),
    val audio: Boolean = false,
    val location: LocationState = LocationState.UNAVAILABLE,
    /** Of the rear camera, null until it's running. */
    val zoom: Zoom? = null,
    /** Still completing the files after a stop. */
    val finishing: Boolean = false,
    val stopReason: StopReason? = null,
) {
    fun feed(side: Side) = if (side == Side.REAR) rear else front
}

class Preview(val texture: SurfaceTexture, val size: Size, val sensorOrientation: Int)

/**
 * Records both cameras until told to stop.
 *
 * It belongs to the process rather than to an activity: covering the screen, locking the phone or
 * leaving the app must not interrupt a recording. [DuressService] keeps the process alive.
 *
 * Everything below runs on [handler]'s thread, apart from [status], which is published on the main
 * thread.
 */
@SuppressLint("StaticFieldLeak") // holds the application context
object DuressRecorder {
    private const val TAG = "DuressRecorder"
    private const val OPEN_TIMEOUT = 3000L
    private const val FIRST_FRAME_TIMEOUT = 4000L
    /** Once there's nothing left to step down to, restarting too eagerly only loses footage. */
    private const val LAST_RESORT_TIMEOUT = 20_000L
    private const val STALL_TIMEOUT = 5000L
    private const val STORAGE_TIMEOUT = 15_000L
    private const val WRITE_FAILURE_LIMIT = 20
    private const val RETRY_DELAY = 1500L

    private val thread = HandlerThread("duress").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val main = Handler(Looper.getMainLooper())

    private lateinit var context: Context
    private val cameras by lazy { context.getSystemService(CameraManager::class.java)!! }
    private val power by lazy { context.getSystemService(PowerManager::class.java)!! }

    private class Feed(val side: Side, val id: String, val info: CameraCharacteristics) {
        var device: CameraDevice? = null
        var opening = true
        var session: CameraCaptureSession? = null
        var encoder: VideoEncoder? = null
        var writer: ClipWriter? = null
        var preview: Preview? = null
        var previewSurface: Surface? = null
        var startedAt = 0L
        /** When a picture last came out of the encoder, and when one last reached the file. */
        @Volatile var encodedAt = 0L
        @Volatile var writtenAt = 0L
        val sensorOrientation get() = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    }

    private var feeds = emptyList<Feed>()
    private var audio: AudioCapture? = null
    // Read by the clip writers
    @Volatile private var location: LocationTracker? = null
    @Volatile private var wantedZoom = 1f
    private val zoomPending = AtomicBoolean()
    private var wakeLock: PowerManager.WakeLock? = null
    private var level = 0
    /** Names the cloud folder of this recording. */
    private var sessionName = ""
    private var video = VideoFormat.H264
    /** In a row, without both cameras recording in between. */
    private var writeFailures = 0
    private var configured = false
    private var plan: Pair<List<Feed>, CapturePlan?> = emptyList<Feed>() to null
    private var startingAt = 0L
    /** How long the cameras took to open, as a measure of how patient to be with this phone. */
    private var startupTime = 0L
    private var visiblePreviews = emptySet<Preview>()
    /** Identifies one attempt at running the cameras, so that late callbacks can be ignored. */
    private var generation = 0

    @Volatile private var deviceRotation = 0
    private var orientationListener: OrientationEventListener? = null

    private var working = RecorderStatus()

    /** Main thread only. */
    var status = RecorderStatus()
        private set
    private var previews = emptyMap<Side, Preview>()
    private val listeners = LinkedHashSet<(RecorderStatus, Map<Side, Preview>) -> Unit>()

    fun addListener(listener: (RecorderStatus, Map<Side, Preview>) -> Unit) {
        listeners.add(listener)
        listener(status, previews)
    }

    fun removeListener(listener: (RecorderStatus, Map<Side, Preview>) -> Unit) {
        listeners.remove(listener)
    }

    private fun update(newPreviews: Map<Side, Preview>? = null, change: (RecorderStatus) -> RecorderStatus) {
        working = change(working)
        val snapshot = working
        main.post {
            status = snapshot
            if (newPreviews != null) previews = newPreviews
            listeners.toList().forEach { it(status, previews) }
        }
    }

    private fun updateFeed(side: Side, feed: FeedStatus) = update {
        if (side == Side.REAR) it.copy(rear = feed) else it.copy(front = feed)
    }

    // region Control

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!status.active) {
            // Visible to the caller at once, so that it doesn't take the recorder for idle
            status = RecorderStatus(active = true)
        }
        handler.post {
            context = app
            if (working.active) return@post
            level = 0
            sessionName = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            video = preferredVideoFormat
            writeFailures = 0
            wantedZoom = 1f
            update { RecorderStatus(active = true) }
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "duress:recording").apply {
                setReferenceCounted(false)
                @SuppressLint("WakelockTimeout") // a recording has no maximum length
                acquire()
            }
            orientationListener = object : OrientationEventListener(app) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation != ORIENTATION_UNKNOWN) {
                        deviceRotation = (orientation + 45) / 90 * 90 % 360
                    }
                }
            }.apply { enable() }
            power.addThermalStatusListener(executor, thermalListener)

            startAudio.run()
            startCameras()
            handler.postDelayed(watchdog, 1000)
            // Last, as the cameras are already opening by now
            startLocation()
            DuressAlert.arm(context)
        }
    }

    fun stop(reason: StopReason = StopReason.USER) {
        handler.post {
            if (!working.active) return@post
            Log.i(TAG, "stopping: $reason")
            // Anything else than the owner ending the recording is no sign that they're safe
            if (reason == StopReason.USER) DuressAlert.disarm(context)
            update { it.copy(active = false, finishing = true, stopReason = reason) }
            handler.removeCallbacks(watchdog)
            handler.removeCallbacks(retry)
            handler.removeCallbacks(startAudio)
            power.removeThermalStatusListener(thermalListener)
            closeCameras()
            audio?.close()
            audio = null
            location?.stop()
            location = null
            orientationListener?.disable()
            orientationListener = null
            update(emptyMap()) {
                it.copy(finishing = false, audio = false, rear = FeedStatus(), front = FeedStatus())
            }
            wakeLock?.release()
            wakeLock = null
        }
    }

    /**
     * Call with the previews that are on screen and attached to a view, each time that changes.
     * Frames sent to a viewfinder that nobody draws pile up, which would hold up the camera.
     */
    fun setVisiblePreviews(visible: Set<Preview>) {
        handler.post {
            if (visiblePreviews == visible) return@post
            val before = visiblePreviews
            visiblePreviews = visible
            feeds.forEach { feed ->
                val preview = feed.preview
                if (feed.session != null && preview != null && (preview in before) != (preview in visible)) {
                    try {
                        repeat(feed)
                    } catch (e: Exception) {
                        onFeedFailed(feed, "unable to change the viewfinder", e)
                    }
                }
            }
        }
    }

    /** Zooms the rear camera, and what it records. */
    fun setZoom(ratio: Float) {
        wantedZoom = ratio
        // A pinch asks far more often than the camera can follow
        if (zoomPending.getAndSet(true)) return
        handler.post {
            zoomPending.set(false)
            val zoom = working.zoom ?: return@post
            val applied = zoom.at(wantedZoom)
            wantedZoom = applied.zoomRatio
            if (applied == zoom) return@post
            update { it.copy(zoom = applied) }
            feeds.find { it.side == Side.REAR }?.let { feed ->
                try {
                    repeat(feed)
                } catch (e: Exception) {
                    // Not worth losing the camera over. If it's in trouble, it says so itself.
                    Log.w(TAG, "unable to zoom", e)
                }
            }
        }
    }

    private fun startLocation() {
        try {
            val tracker = LocationTracker(context, executor) {
                if (working.active && working.location != LocationState.FOUND) {
                    update { it.copy(location = LocationState.FOUND) }
                }
            }
            location = tracker
            val searching = tracker.start()
            update {
                it.copy(location = if (searching) LocationState.SEARCHING else LocationState.UNAVAILABLE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "unable to follow the location", e)
        }
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private val startAudio = object : Runnable {
        override fun run() {
            if (!working.active || audio != null || !granted(Manifest.permission.RECORD_AUDIO)) return
            lateinit var capture: AudioCapture
            capture = AudioCapture(
                onStarted = { handler.post { if (audio === capture) update { it.copy(audio = true) } } },
                onError = { handler.post { if (audio === capture) onAudioFailed() } }
            )
            audio = capture
            feeds.forEach { feed -> feed.writer?.let(capture::addWriter) }
            capture.start()
        }
    }

    private fun onAudioFailed() {
        audio?.close()
        audio = null
        update { it.copy(audio = false) }
        // Another app or a call may only be holding the microphone for now
        handler.postDelayed(startAudio, RETRY_DELAY)
    }

    // endregion
    // region Starting

    private val retry = Runnable { startCameras() }

    private fun startCameras() {
        val attempt = ++generation
        configured = false
        feeds = try {
            chooseCameras()
        } catch (e: Exception) {
            Log.e(TAG, "unable to list cameras", e)
            emptyList()
        }
        if (feeds.isEmpty()) {
            update { it.copy(rear = FeedStatus(FeedState.FAILED), front = FeedStatus(FeedState.FAILED)) }
            handler.postDelayed(retry, RETRY_DELAY)
            return
        }
        Side.entries.forEach { side ->
            val present = feeds.any { it.side == side }
            updateFeed(side, FeedStatus(if (present) FeedState.STARTING else FeedState.FAILED))
        }
        startingAt = SystemClock.elapsedRealtime()
        // Android wants every camera that will run concurrently open before any is configured. Choose
        // the resolutions while waiting for that.
        feeds.toList().forEach { open(it, attempt) }
        plan = feeds.toList() to choosePlan()
        handler.postDelayed({
            if (attempt == generation && !configured) {
                feeds.filter { it.opening }.forEach { onFeedFailed(it, "timed out opening", null) }
            }
        }, OPEN_TIMEOUT)
    }

    private fun chooseCameras(): List<Feed> {
        val all = cameras.cameraIdList.map { it to cameras.getCameraCharacteristics(it) }
        fun facing(value: Int) = all.filter { it.second.get(CameraCharacteristics.LENS_FACING) == value }
        val rears = facing(CameraCharacteristics.LENS_FACING_BACK)
        val fronts = facing(CameraCharacteristics.LENS_FACING_FRONT)
        val concurrent = cameras.concurrentCameraIds

        // The first camera facing each way is the main one. Prefer it, if it can run concurrently.
        val pair = rears.firstNotNullOfOrNull { rear ->
            fronts.firstOrNull { front -> concurrent.any { rear.first in it && front.first in it } }
                ?.let { rear to it }
        }
        Log.i(TAG, "concurrent cameras: $concurrent, using ${pair?.first?.first} + ${pair?.second?.first}")
        // Without a declared pair try both regardless: the worst case is that one refuses to open
        val rear = pair?.first ?: rears.firstOrNull()
        val front = pair?.second ?: fronts.firstOrNull()
        return listOfNotNull(
            rear?.let { Feed(Side.REAR, it.first, it.second) },
            front?.let { Feed(Side.FRONT, it.first, it.second) },
        )
    }

    @SuppressLint("MissingPermission") // the activity doesn't start a recording without it
    private fun open(feed: Feed, attempt: Int) {
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (attempt != generation || feed !in feeds) {
                    device.close()
                    return
                }
                feed.device = device
                feed.opening = false
                configureWhenOpen()
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (attempt == generation) onFeedFailed(feed, "disconnected", null)
            }

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                if (attempt == generation) onFeedFailed(feed, "camera error $error", null)
            }
        }
        try {
            cameras.openCamera(feed.id, executor, callback)
        } catch (e: Exception) {
            handler.post { if (attempt == generation) onFeedFailed(feed, "unable to open", e) }
        }
    }

    private fun configureWhenOpen() {
        if (configured || feeds.isEmpty() || feeds.any { it.opening }) return
        configured = true
        val attempt = generation
        // Unless a camera refused to open, in which case the other may be able to do better
        val plan = plan.let { (cameras, plan) -> if (cameras == feeds) plan else choosePlan() }
        startupTime = SystemClock.elapsedRealtime() - startingAt
        Log.i(TAG, "plan at level $level: $plan")
        if (plan == null) {
            if (!giveUpHevc()) stepDownOrRetry("no usable plan")
            return
        }
        val previews = HashMap<Side, Preview>()
        for (feed in feeds.toList()) {
            val size = (if (feed.side == Side.REAR) plan.rear else plan.front) ?: continue
            try {
                configure(feed, size, plan.preview, attempt)
                feed.preview?.let { previews[feed.side] = it }
                updateFeed(feed.side, FeedStatus(FeedState.STARTING, size))
            } catch (e: Exception) {
                Log.e(TAG, "unable to configure ${feed.side}", e)
                if (!giveUpHevc()) stepDownOrRetry("configuration failed")
                return
            }
        }
        update(previews) { it }
    }

    @SuppressLint("MissingPermission") // as above, and a refusal is caught
    private fun choosePlan(): CapturePlan? {
        val rear = feeds.find { it.side == Side.REAR }
        val front = feeds.find { it.side == Side.FRONT }
        val candidates = CapturePlans.candidates(rear?.let(::sizes), front?.let(::sizes), level)

        fun supported(plan: CapturePlan): Boolean {
            if (plan.preview && feeds.any { previewSize(it, sizeIn(plan, it)) == null }) return false
            if (feeds.size < 2) return true
            return try {
                cameras.isConcurrentSessionConfigurationSupported(feeds.associate { feed ->
                    val size = sizeIn(plan, feed)
                    val outputs = mutableListOf(
                        OutputConfiguration(Size(size.width, size.height), MediaCodec::class.java)
                    )
                    if (plan.preview) {
                        outputs.add(OutputConfiguration(previewSize(feed, size)!!, SurfaceTexture::class.java))
                    }
                    feed.id to SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR, outputs, executor, ignoredSessionCallback
                    )
                })
            } catch (e: Exception) {
                Log.w(TAG, "unable to query $plan", e)
                CapturePlans.isGuaranteed(plan)
            }
        }
        return candidates.firstOrNull(::supported)
            // The phone may answer no to everything when it doesn't declare concurrent cameras, yet
            // manage it anyway
            ?: candidates.firstOrNull { CapturePlans.isGuaranteed(it) }
    }

    private fun sizeIn(plan: CapturePlan, feed: Feed) = (if (feed.side == Side.REAR) plan.rear else plan.front)!!

    private fun sizes(feed: Feed): List<VideoSize> {
        val map = feed.info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val outputs = map?.getOutputSizes(MediaCodec::class.java).orEmpty().toSet()
        return CapturePlans.SIZES.filter { Size(it.width, it.height) in outputs && encoderSupports(it, video) }
    }

    private fun previewSize(feed: Feed, video: VideoSize): Size? =
        feed.info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            .filter {
                // 720p is what's guaranteed alongside a recording
                it.width <= 1280 && it.height <= 720 && it.width * video.height == it.height * video.width
            }
            .maxByOrNull { it.width * it.height }

    private fun configure(feed: Feed, size: VideoSize, withPreview: Boolean, attempt: Int) {
        val writer = ClipWriter(
            context, feed.side.name, sessionName, expectAudio = working.audio,
            orientation = {
                if (feed.side == Side.REAR) (feed.sensorOrientation + deviceRotation) % 360
                else (feed.sensorOrientation - deviceRotation + 360) % 360
            },
            location = { this.location?.latest },
            callback = object : ClipWriter.Callback {
                override fun onPieceOpened(piece: Piece) = BackupQueue.onPieceOpened(context, piece)

                // Not when it's encoded: if storage hangs, this mustn't pass for a recording
                override fun onFrameWritten() {
                    val first = feed.writtenAt == 0L
                    feed.writtenAt = SystemClock.elapsedRealtime()
                    if (first) handler.post { if (attempt == generation) onRecording(feed, size) }
                }

                override fun onPieceFinished(piece: Piece) = BackupQueue.onPieceFinished(context, piece)

                override fun onStorageFull() = stop(StopReason.STORAGE_FULL)

                override fun onWriteFailed(e: Exception) {
                    handler.post { if (attempt == generation) onWriteFailed(feed, e) }
                }
            })
        feed.writer = writer
        val encoder = VideoEncoder(
            size, video, writer,
            onFrame = { feed.encodedAt = SystemClock.elapsedRealtime() },
            onError = { e -> handler.post { if (attempt == generation) onEncoderFailed(feed, e) } }
        )
        feed.encoder = encoder
        audio?.addWriter(writer)

        val outputs = mutableListOf(OutputConfiguration(encoder.surface).apply {
            // Keeps picture and sound on one clock
            timestampBase = OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
        })
        if (withPreview) {
            val previewSize = previewSize(feed, size)!!
            val texture = SurfaceTexture(false)
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            feed.preview = Preview(texture, previewSize, feed.sensorOrientation)
            feed.previewSurface = Surface(texture).also { outputs.add(OutputConfiguration(it)) }
        }
        if (feed.side == Side.REAR) {
            // Kept when the cameras restart
            val zoom = feed.info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.let { Zoom(1f, it.lower, it.upper).at(wantedZoom) }
            update { it.copy(zoom = zoom) }
        }
        feed.startedAt = SystemClock.elapsedRealtime()
        feed.device!!.createCaptureSession(
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (attempt != generation || feed !in feeds) return
                        feed.session = session
                        try {
                            repeat(feed)
                        } catch (e: Exception) {
                            onFeedFailed(feed, "unable to start", e)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (attempt == generation) stepDownOrRetry("${feed.side} session refused")
                    }
                })
        )
    }

    private fun repeat(feed: Feed) {
        val session = feed.session ?: return
        val request = session.device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(feed.encoder!!.surface)
            if (feed.preview in visiblePreviews) feed.previewSurface?.let(::addTarget)
            if (feed.side == Side.REAR) working.zoom?.let { set(CaptureRequest.CONTROL_ZOOM_RATIO, it.zoomRatio) }
            val fps = Range(FRAME_RATE, FRAME_RATE)
            if (feed.info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.contains(fps) == true) {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            }
            val af = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            if (feed.info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(af) == true) {
                set(CaptureRequest.CONTROL_AF_MODE, af)
            }
        }
        session.setSingleRepeatingRequest(request.build(), executor, object : CameraCaptureSession.CaptureCallback() {})
    }

    private val ignoredSessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {}
        override fun onConfigureFailed(session: CameraCaptureSession) {}
    }

    private fun onRecording(feed: Feed, size: VideoSize) {
        Log.i(TAG, "${feed.side} is recording ${size.label} $video")
        if (feeds.all { it.writtenAt != 0L }) writeFailures = 0
        updateFeed(feed.side, FeedStatus(FeedState.RECORDING, size))
        update { if (it.since == 0L) it.copy(since = SystemClock.elapsedRealtime()) else it }
    }

    // endregion
    // region Staying alive

    /** One camera failing must not take the other one's recording with it. */
    private fun onFeedFailed(feed: Feed, what: String, e: Exception?) {
        if (feed !in feeds) return
        Log.e(TAG, "${feed.side}: $what", e)
        feeds = feeds - feed
        release(feed)
        updateFeed(feed.side, FeedStatus(FeedState.FAILED))
        if (feeds.isEmpty()) {
            generation++
            handler.removeCallbacks(retry)
            handler.postDelayed(retry, RETRY_DELAY)
        } else {
            configureWhenOpen()
        }
    }

    /** The format goes before any resolution does. */
    private fun giveUpHevc(): Boolean {
        if (video == VideoFormat.H264) return false
        video = VideoFormat.H264
        restartWithNewFiles(0)
        return true
    }

    /** The phone may not manage two encoders at this size, so try smaller before giving up on one. */
    private fun onEncoderFailed(feed: Feed, e: Exception) {
        if (giveUpHevc()) {
            Log.e(TAG, "${feed.side}: HEVC failed, trying H.264", e)
        } else if (level < CapturePlans.LEVEL_LIMITS.lastIndex) {
            Log.e(TAG, "${feed.side}: encoder failed", e)
            stepDownOrRetry("encoder failed")
        } else {
            onFeedFailed(feed, "encoder failed", e)
        }
    }

    /** Storage can go away for a moment, which says nothing about the camera, so don't give up on it. */
    private fun onWriteFailed(feed: Feed, e: Exception) {
        if (++writeFailures > WRITE_FAILURE_LIMIT) {
            onFeedFailed(feed, "write failed", e)
            return
        }
        Log.e(TAG, "${feed.side}: write failed, trying new files", e)
        restartWithNewFiles(RETRY_DELAY)
    }

    private fun restartWithNewFiles(delay: Long) {
        // Nothing is being recorded until then, and the screen mustn't say so
        feeds.forEach { updateFeed(it.side, FeedStatus(FeedState.STARTING)) }
        closeCameras()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, delay)
    }

    private fun stepDownOrRetry(why: String) {
        val canStepDown = level < CapturePlans.LEVEL_LIMITS.lastIndex
        Log.w(TAG, "$why at level $level")
        if (canStepDown) level++
        closeCameras()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, if (canStepDown) 0 else RETRY_DELAY)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!working.active) return
            handler.postDelayed(this, 1000)
            DuressAlert.tick(context, location?.latest)
            val now = SystemClock.elapsedRealtime()
            val lastResort = level == CapturePlans.LEVEL_LIMITS.lastIndex
            val stalled = feeds.filter {
                if (it.startedAt == 0L) return@filter false
                val started = it.encodedAt != 0L
                val limit = maxOf(
                    startupTime * 4,
                    if (lastResort) LAST_RESORT_TIMEOUT else if (started) STALL_TIMEOUT else FIRST_FRAME_TIMEOUT
                )
                now - (if (started) it.encodedAt else it.startedAt) > limit
            }
            if (stalled.isNotEmpty()) {
                // It may just as well be the encoder that hangs
                video = VideoFormat.H264
                stepDownOrRetry("no frames from ${stalled.map { it.side }}")
                return
            }
            // Pictures wait in memory while storage is slow, and recording smaller ones wouldn't help it
            // More patient every time, or storage that only got slow would never be given long enough
            val patience = maxOf(startupTime * 4, STORAGE_TIMEOUT * (1 + writeFailures))
            val unwritten = feeds.filter {
                it.encodedAt != 0L &&
                    now - (if (it.writtenAt != 0L) it.writtenAt else it.startedAt) > patience
            }
            if (unwritten.isNotEmpty()) {
                Log.w(TAG, "storage isn't taking ${unwritten.map { it.side }}, trying new files")
                writeFailures++
                restartWithNewFiles(0)
            }
        }
    }

    // Android shuts cameras down when the phone overheats. 1440p beats nothing.
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { thermal ->
        val above1440 = listOfNotNull(working.rear.size, working.front.size).any { it.pixels > CapturePlans.LEVEL_LIMITS[1] }
        if (working.active && thermal >= PowerManager.THERMAL_STATUS_SEVERE && level == 0 && above1440) {
            stepDownOrRetry("overheating")
        }
    }

    private fun closeCameras() {
        generation++
        val closing = feeds
        feeds = emptyList()
        closing.forEach(::release)
    }

    private fun release(feed: Feed) {
        // Stop the frames first, then let the encoder drain, then finish the file
        runCatching { feed.session?.stopRepeating() }
        feed.device?.close()
        feed.writer?.let { audio?.removeWriter(it) }
        feed.encoder?.close()
        feed.writer?.close()
        feed.previewSurface?.release()
        feed.session = null
        feed.device = null
    }

    // endregion
}
