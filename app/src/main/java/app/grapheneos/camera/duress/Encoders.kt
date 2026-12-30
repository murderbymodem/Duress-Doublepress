package app.grapheneos.camera.duress

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val TAG = "DuressEncoders"

private val VideoFormat.mime
    get() = when (this) {
        VideoFormat.HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
        VideoFormat.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
    }

const val FRAME_RATE = 30

fun encoderSupports(size: VideoSize, video: VideoFormat): Boolean {
    val format = MediaFormat.createVideoFormat(video.mime, size.width, size.height)
    return encoders.findEncoderForFormat(format) != null
}

/** HEVC if the phone has a chip for it, in every size it does H.264: smaller files, not a smaller picture. */
val preferredVideoFormat by lazy {
    val hardware = encoders.codecInfos.filter { it.isEncoder && it.isHardwareAccelerated }.map { it.name }.toSet()
    val capable = CapturePlans.SIZES.filter { encoderSupports(it, VideoFormat.H264) }.all {
        val format = MediaFormat.createVideoFormat(VideoFormat.HEVC.mime, it.width, it.height)
        encoders.findEncoderForFormat(format) in hardware
    }
    (if (capable) VideoFormat.HEVC else VideoFormat.H264).also { Log.i(TAG, "recording in $it") }
}

private val encoders by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

/** Encodes whatever is drawn to [surface]. */
class VideoEncoder(
    size: VideoSize,
    private val video: VideoFormat,
    private val writer: ClipWriter,
    private val onFrame: () -> Unit,
    private val onError: (Exception) -> Unit,
) {
    private val thread = HandlerThread("video-encoder").apply { start() }
    private val ended = CountDownLatch(1)
    /** Counts calls to [configure], because errors from before a reset can still arrive after it. */
    @Volatile private var configuration = 0
    private val codec = MediaCodec.createEncoderByType(video.mime)
    val surface: Surface

    init {
        try {
            surface = try {
                configure(size, withProfile = true)
            } catch (e: Exception) {
                Log.w(TAG, "encoder refused the profile", e)
                codec.reset()
                configure(size, withProfile = false)
            }
            codec.start()
        } catch (e: Exception) {
            codec.release()
            thread.quitSafely()
            throw e
        }
    }

    private fun configure(size: VideoSize, withProfile: Boolean): Surface {
        codec.setCallback(Callback(++configuration), Handler(thread.looper))
        val format = MediaFormat.createVideoFormat(video.mime, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, video.bitRate(size))
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            val large = size.pixels > 1920 * 1440
            if (withProfile && video == VideoFormat.HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain)
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    if (large) CodecProfileLevel.HEVCMainTierLevel51 else CodecProfileLevel.HEVCMainTierLevel5
                )
            } else if (withProfile) {
                setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    if (large) CodecProfileLevel.AVCLevel51 else CodecProfileLevel.AVCLevel5
                )
            }
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return codec.createInputSurface()
    }

    private inner class Callback(private val mine: Int) : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (info.size > 0 && !config) {
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset).limit(info.offset + info.size)
                    writer.writeVideo(
                        buffer, info.presentationTimeUs,
                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    )
                    onFrame()
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "output after the encoder stopped", e)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                ended.countDown()
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            writer.setVideoFormat(format)
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "video encoder failed", e)
            if (mine != configuration) return
            ended.countDown()
            onError(e)
        }
    }

    /** Drains the frames still being encoded, then releases everything. */
    fun close() {
        try {
            codec.signalEndOfInputStream()
            ended.await(1500, TimeUnit.MILLISECONDS)
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "encoder was already dead", e)
        }
        codec.release()
        surface.release()
        thread.quitSafely()
    }
}

/** Records the microphone once and gives the same encoded sound to every writer. */
class AudioCapture(private val onStarted: () -> Unit, private val onError: (Exception) -> Unit) {
    private val lock = Any()
    private val writers = ArrayList<ClipWriter>()
    private var format: MediaFormat? = null
    @Volatile private var running = true
    private val worker = thread(name = "audio", start = false) { run() }

    fun start() = worker.start()

    fun addWriter(writer: ClipWriter) = synchronized(lock) {
        format?.let(writer::setAudioFormat)
        writers.add(writer)
    }

    fun removeWriter(writer: ClipWriter) = synchronized(lock) { writers.remove(writer) }

    fun close() {
        running = false
        worker.join(1500)
    }

    private fun run() {
        var record: AudioRecord? = null
        var codec: MediaCodec? = null
        try {
            record = openMicrophone()
            val channels = record.channelCount
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 96_000 * channels)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            codec.start()
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone didn't start" }
            onStarted()
            loop(record, codec, channels)
        } catch (e: Exception) {
            Log.e(TAG, "audio failed", e)
            if (running) onError(e)
        } finally {
            runCatching { record?.stop() }
            record?.release()
            runCatching { codec?.stop() }
            codec?.release()
        }
    }

    @SuppressLint("MissingPermission") // checked by DuressRecorder
    private fun openMicrophone(): AudioRecord {
        for (mask in intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, mask,
                    AudioFormat.ENCODING_PCM_16BIT, min * 8
                )
            } catch (e: IllegalArgumentException) {
                continue
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) return record
            record.release()
        }
        error("no usable microphone")
    }

    private fun loop(record: AudioRecord, codec: MediaCodec, channels: Int) {
        val pcm = ByteBuffer.allocateDirect(1024 * 2 * channels)
        val info = MediaCodec.BufferInfo()
        val stamp = AudioTimestamp()
        var framesRead = 0L
        val maxAgeUs = record.bufferSizeInFrames * 1_000_000L / SAMPLE_RATE + 100_000
        var lastPtsUs = Long.MIN_VALUE

        while (running) {
            pcm.clear()
            val bytes = record.read(pcm, pcm.capacity())
            if (bytes < 0) error("microphone read failed: $bytes")
            if (bytes > 0) {
                val frames = bytes / (2 * channels)
                // CLOCK_MONOTONIC, the same clock the cameras are told to stamp frames with
                val nowUs = System.nanoTime() / 1000
                var ptsUs = if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    (stamp.nanoTime + (framesRead - stamp.framePosition) * 1_000_000_000L / SAMPLE_RATE) / 1000
                } else {
                    nowUs - frames * 1_000_000L / SAMPLE_RATE
                }
                // Sound can't be older than the buffer it waited in. If it seems to be, the buffer
                // overflowed and lost some, which would leave all that follows out of sync.
                val oldestUs = nowUs - maxAgeUs
                if (ptsUs < oldestUs) {
                    framesRead += (oldestUs - ptsUs) * SAMPLE_RATE / 1_000_000L
                    ptsUs = oldestUs
                }
                framesRead += frames
                val index = codec.dequeueInputBuffer(100_000)
                if (index >= 0) {
                    pcm.position(0).limit(bytes)
                    codec.getInputBuffer(index)!!.apply { clear() }.put(pcm)
                    codec.queueInputBuffer(index, 0, bytes, ptsUs, 0)
                }
            }
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) {
                        format = codec.outputFormat
                        writers.forEach { it.setAudioFormat(codec.outputFormat) }
                    }
                } else if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        // Timestamps jitter slightly but a track's must never go backwards
                        lastPtsUs = maxOf(info.presentationTimeUs, lastPtsUs + 1)
                        val buffer = codec.getOutputBuffer(index)!!
                        synchronized(lock) {
                            writers.forEach {
                                buffer.position(info.offset).limit(info.offset + info.size)
                                it.writeAudio(buffer, lastPtsUs)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } else {
                    break
                }
            }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
    }
}
