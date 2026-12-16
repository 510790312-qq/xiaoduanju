package app.iduanju.ui.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

/**
 * System-audio capture for 原声识别: [AudioPlaybackCaptureConfiguration] over a
 * [MediaProjection] token, so recognition listens to what the device is playing (this app's
 * media audio) without touching the player's audio chain at all — playback can never be
 * dragged down by translation, and the mode can be toggled mid-playback with no re-entry.
 *
 * The projection token is single-use on modern Android. Capture is strictly synced to the
 * translation switch: translation on (原声识别) starts it — requesting authorisation on the
 * spot when there is no live token — and translation off / another mode / leaving the
 * player stops capture and the foreground service together. A token the system revokes
 * invalidates [granted] so the next enable re-requests instead of silently failing.
 */
internal object SystemAudioCapture {
    const val ACTION_START = "app.iduanju.translate.CAPTURE_START"
    const val ACTION_STOP = "app.iduanju.translate.CAPTURE_STOP"
    const val ACTION_RELEASE = "app.iduanju.translate.CAPTURE_RELEASE"
    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_DATA = "data"

    /** 16 kHz mono PCM16 chunks (~100 ms), the format the recogniser expects. */
    @Volatile var listener: ((ByteArray) -> Unit)? = null
    /** Diagnostic events (capture failure, projection stopped); null clears. */
    @Volatile var onEvent: ((String?) -> Unit)? = null
    /** True once a projection token has been handed to the service this session. */
    @Volatile var granted: Boolean = false
        private set
    @Volatile var capturing: Boolean = false
        private set
    /** Last time a non-silent chunk was captured (for the no-sound diagnostic). */
    @Volatile var lastSignalAt: Long = 0L
        private set

    fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** First grant: hand the single-use token to the foreground service and start capturing. */
    fun startWithToken(ctx: Context, resultCode: Int, data: Intent) {
        granted = true
        lastSignalAt = System.currentTimeMillis()
        val intent = Intent(ctx, TranslateCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_DATA, data)
        }
        ContextCompat.startForegroundService(ctx, intent)
    }

    /** Subsequent toggles reuse the live token — no new system prompt. */
    fun resume(ctx: Context) {
        lastSignalAt = System.currentTimeMillis()
        ContextCompat.startForegroundService(
            ctx, Intent(ctx, TranslateCaptureService::class.java).setAction(ACTION_START),
        )
    }

    /** Translation switched off / another mode: capture and foreground service stop together. */
    fun pause(ctx: Context) = release(ctx)

    /** Leaving the player: stop the service and drop the token. */
    fun release(ctx: Context) {
        listener = null
        granted = false
        capturing = false
        runCatching { ctx.startService(Intent(ctx, TranslateCaptureService::class.java).setAction(ACTION_RELEASE)) }
    }

    internal fun setCapturing(on: Boolean) { capturing = on }
    /** Token revoked by the system or capture failed: next enable must re-request authorisation. */
    internal fun markInvalid() { granted = false; capturing = false }
    internal fun noteSignal() { lastSignalAt = System.currentTimeMillis() }
    internal fun event(message: String?) { runCatching { onEvent?.invoke(message) } }
}

/** 48 kHz stereo PCM16 → 16 kHz mono PCM16 (3:1 average), pure for unit tests. */
internal fun convertStereo48kToMono16k(input: ByteArray, length: Int): ByteArray {
    val frames = length / 4
    val outFrames = frames / 3
    val out = ByteArray(outFrames * 2)
    for (i in 0 until outFrames) {
        var sum = 0
        for (k in 0 until 3) {
            val pos = (i * 3 + k) * 4
            val left = (input[pos].toInt() and 0xFF) or (input[pos + 1].toInt() shl 8)
            val right = (input[pos + 2].toInt() and 0xFF) or (input[pos + 3].toInt() shl 8)
            sum += (left.toShort().toInt() + right.toShort().toInt()) / 2
        }
        val v = (sum / 3).coerceIn(-32768, 32767)
        out[i * 2] = (v and 0xFF).toByte()
        out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
    }
    return out
}

/** RMS level 0..1 of a PCM16 chunk, for silence detection. */
internal fun pcm16Rms(chunk: ByteArray): Double {
    if (chunk.size < 2) return 0.0
    var sum = 0.0
    var n = 0
    var i = 0
    while (i + 1 < chunk.size) {
        val v = ((chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)).toShort().toDouble() / 32768.0
        sum += v * v; n++; i += 2
    }
    return if (n == 0) 0.0 else sqrt(sum / n)
}

/**
 * Foreground service (mediaProjection type) owning the projection + AudioRecord.
 * Android requires this service to be running before getMediaProjection on modern versions.
 */
class TranslateCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    @Volatile private var reading = false
    private var thread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            SystemAudioCapture.ACTION_STOP -> {
                // Synced with the translation switch: off means capture, token and
                // foreground service all stop (no resident paused notification).
                stopReading()
                runCatching { projection?.stop() }
                projection = null
                SystemAudioCapture.markInvalid()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            SystemAudioCapture.ACTION_RELEASE -> {
                stopReading()
                runCatching { projection?.stop() }
                projection = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> { // ACTION_START
                startForegroundWithNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { startCapture(intent) }
                        .onFailure {
                            SystemAudioCapture.markInvalid()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                            SystemAudioCapture.event("系统声音捕获启动失败：${it.message ?: "未知错误"}，播放不受影响")
                        }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "原声识别翻译", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, Class.forName("app.iduanju.MainActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("原声识别翻译中")
            .setContentText("正在捕获播放声音用于实时翻译，不保存录音")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startCapture(intent: Intent?) {
        @Suppress("DEPRECATION")
        val freshData = intent?.getParcelableExtra<Intent>(SystemAudioCapture.EXTRA_DATA)
        if (freshData != null && projection != null) {
            // A newly granted token replaces a stale/revoked one still held here.
            stopReading()
            runCatching { projection?.stop() }
            projection = null
        }
        if (projection == null) {
            val code = intent?.getIntExtra(SystemAudioCapture.EXTRA_RESULT_CODE, 0) ?: 0
            val data = freshData ?: error("缺少系统授权数据")
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(code, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopReading()
                    projection = null
                    SystemAudioCapture.markInvalid()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    SystemAudioCapture.event("系统声音捕获已停止（授权被收回），正在重新请求授权")
                }
            }, null)
        }
        if (reading) return
        val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48_000)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuffer, READ_BYTES * 4))
            .setAudioPlaybackCaptureConfig(config)
            .build()
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 初始化失败" }
        record = rec
        rec.startRecording()
        reading = true
        SystemAudioCapture.setCapturing(true)
        SystemAudioCapture.event(null)
        thread = Thread({ readLoop(rec) }, "translate-capture").apply { isDaemon = true; start() }
    }

    private fun readLoop(rec: AudioRecord) {
        val buffer = ByteArray(READ_BYTES)
        var leftover = ByteArray(0)
        try {
            while (reading) {
                val n = rec.read(buffer, 0, buffer.size)
                if (n < 0) {
                    if (reading) {
                        SystemAudioCapture.markInvalid()
                        SystemAudioCapture.event("系统声音捕获中断（错误码 $n），正在重新请求授权")
                    }
                    break
                }
                if (n == 0) continue
                val joined = if (leftover.isEmpty()) buffer.copyOf(n) else leftover + buffer.copyOf(n)
                val usable = joined.size - (joined.size % 12) // whole 3-frame groups only
                leftover = joined.copyOfRange(usable, joined.size)
                if (usable == 0) continue
                val chunk = convertStereo48kToMono16k(joined, usable)
                if (pcm16Rms(chunk) > SILENCE_RMS) SystemAudioCapture.noteSignal()
                runCatching { SystemAudioCapture.listener?.invoke(chunk) }
            }
        } catch (t: Throwable) {
            if (reading) {
                SystemAudioCapture.markInvalid()
                SystemAudioCapture.event("系统声音捕获异常：${t.message ?: "未知错误"}，正在重新请求授权")
            }
        } finally {
            SystemAudioCapture.setCapturing(false)
        }
    }

    private fun stopReading() {
        reading = false
        SystemAudioCapture.setCapturing(false)
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        thread = null
    }

    override fun onDestroy() {
        SystemAudioCapture.markInvalid()
        stopReading()
        runCatching { projection?.stop() }
        projection = null
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL_ID = "translate_capture"
        const val NOTIFICATION_ID = 0x7A11
        const val READ_BYTES = 19_200 // 100 ms of 48 kHz stereo PCM16
        const val SILENCE_RMS = 0.002
    }
}
