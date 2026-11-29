package uz.camerafx

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Effektlar qo'llangan videoni yozadi:
 *  video: GL -> MediaCodec (Surface kirish, H.264)
 *  audio: AudioRecord -> MediaCodec (AAC)
 *  ikkalasi MediaMuxer orqali MP4 ga.
 */
class VideoRecorder(
    private val file: File,
    val width: Int,
    val height: Int,
    private val withAudio: Boolean
) {
    val outputFile: File get() = file

    lateinit var inputSurface: Surface
        private set

    @Volatile var stopping = false
    var startNs = 0L
        private set

    private val glDone = CountDownLatch(1)
    private val lock = ReentrantLock()
    private val started = lock.newCondition()

    private lateinit var muxer: MediaMuxer
    private lateinit var videoCodec: MediaCodec
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioBufSize = 0
    private val audioRate = 44100

    private var tracksExpected = 1
    private var tracksAdded = 0
    private var muxerStarted = false
    private var aborted = false
    @Volatile private var audioStop = false

    private var videoDrain: Thread? = null
    private var audioDrain: Thread? = null
    private var audioCapture: Thread? = null

    fun start() {
        val vf = MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoCodec = MediaCodec.createEncoderByType("video/avc")
        videoCodec.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = videoCodec.createInputSurface()
        videoCodec.start()

        muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val audioOk = withAudio && setupAudio()
        tracksExpected = if (audioOk) 2 else 1
        startNs = System.nanoTime()

        videoDrain = Thread { drain(videoCodec) }.also { it.start() }
        if (audioOk) {
            val codec = audioCodec!!
            val rec = audioRecord!!
            audioDrain = Thread { drain(codec) }.also { it.start() }
            audioCapture = Thread { audioLoop(rec, codec) }.also { it.start() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio(): Boolean {
        return try {
            val minBuf = AudioRecord.getMinBufferSize(
                audioRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return false
            val bufSize = maxOf(minBuf * 2, 8192)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, audioRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return false
            }
            val af = MediaFormat.createAudioFormat("audio/mp4a-latm", audioRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufSize)
            }
            val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
            codec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            audioRecord = rec
            audioCodec = codec
            audioBufSize = bufSize
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun audioLoop(rec: AudioRecord, codec: MediaCodec) {
        var totalSamples = 0L
        var baseUs = -1L
        var lastPts = 0L
        try {
            rec.startRecording()
            while (true) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx < 0) continue
                val buf = codec.getInputBuffer(idx) ?: continue
                buf.clear()
                if (audioStop) {
                    codec.queueInputBuffer(idx, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                val n = rec.read(buf, minOf(audioBufSize, buf.capacity()))
                if (n > 0) {
                    if (baseUs < 0) {
                        baseUs = maxOf(
                            0L,
                            (System.nanoTime() - startNs) / 1000L - (n / 2L) * 1_000_000L / audioRate
                        )
                    }
                    val pts = baseUs + totalSamples * 1_000_000L / audioRate
                    lastPts = pts
                    codec.queueInputBuffer(idx, 0, n, pts, 0)
                    totalSamples += n / 2
                } else {
                    codec.queueInputBuffer(idx, 0, 0, lastPts, 0)
                }
            }
        } catch (e: Exception) {
            // audio to'xtadi
        } finally {
            try { rec.stop() } catch (e: Exception) {}
            try { rec.release() } catch (e: Exception) {}
        }
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var track = -1
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = addTrack(codec.outputFormat)
                } else if (idx >= 0) {
                    val buf: ByteBuffer? = codec.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0 && track >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        lock.withLock {
                            if (muxerStarted) muxer.writeSampleData(track, buf, info)
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } catch (e: Exception) {
            // yozish to'xtadi
        }
    }

    private fun addTrack(format: MediaFormat): Int {
        lock.withLock {
            val t = muxer.addTrack(format)
            tracksAdded++
            if (tracksAdded >= tracksExpected) {
                muxer.start()
                muxerStarted = true
                started.signalAll()
            } else {
                while (!muxerStarted && !aborted) started.await(100, TimeUnit.MILLISECONDS)
            }
            return t
        }
    }

    /** GL oqimi encoder surface'dan voz kechganda chaqiriladi */
    fun glReleased() {
        glDone.countDown()
    }

    /** To'xtatish: fon oqimida tugatadi va natijani qaytaradi */
    fun requestStop(onFinished: (Boolean) -> Unit) {
        stopping = true
        Thread {
            glDone.await(1000, TimeUnit.MILLISECONDS)
            var ok = true
            try { videoCodec.signalEndOfInputStream() } catch (e: Exception) { ok = false }
            audioStop = true
            videoDrain?.join(4000)
            audioDrain?.join(4000)
            audioCapture?.join(2000)
            try {
                var stopped = false
                lock.withLock {
                    if (muxerStarted) {
                        muxer.stop()
                        stopped = true
                    }
                }
                if (!stopped) ok = false
            } catch (e: Exception) {
                ok = false
            }
            releaseAll()
            onFinished(ok && file.exists() && file.length() > 0)
        }.start()
    }

    /** Boshlashda xato bo'lsa */
    fun abort() {
        aborted = true
        audioStop = true
        releaseAll()
        file.delete()
    }

    private fun releaseAll() {
        try { videoCodec.stop() } catch (e: Exception) {}
        try { videoCodec.release() } catch (e: Exception) {}
        try { audioCodec?.stop() } catch (e: Exception) {}
        try { audioCodec?.release() } catch (e: Exception) {}
        try { muxer.release() } catch (e: Exception) {}
        try { inputSurface.release() } catch (e: Exception) {}
    }
}
