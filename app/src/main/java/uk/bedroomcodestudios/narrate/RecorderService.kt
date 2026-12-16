package uk.bedroomcodestudios.narrate

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.view.Display
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "uk.bedroomcodestudios.narrate.START"
        const val ACTION_STOP = "uk.bedroomcodestudios.narrate.STOP"
        const val ACTION_PAUSE = "uk.bedroomcodestudios.narrate.PAUSE"
        const val ACTION_RESUME = "uk.bedroomcodestudios.narrate.RESUME"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_MIC = "mic"
        const val EXTRA_QUALITY = "quality"   // 0 = full, 1 = 1080p, 2 = 720p
        const val EXTRA_FPS = "fps"
        const val EXTRA_COUNTDOWN = "countdown"

        const val FOLDER = "Narrate"

        private const val CHANNEL_REC = "recording"
        private const val CHANNEL_DONE = "saved"
        private const val NOTIF_REC = 1
        private const val NOTIF_DONE = 2

        @Volatile var isRecording = false
            private set
        @Volatile var isPaused = false
            private set
        @Volatile var isCapturing = false
            private set

        /** The screen sets this so it can refresh when recording starts/stops. */
        @Volatile var listener: (() -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var pfd: ParcelFileDescriptor? = null
    private var itemUri: Uri? = null
    private var toast: Toast? = null
    private var micOn = false
    private var finishing = false

    // Elapsed time, ignoring paused stretches
    private var segmentStart = 0L
    private var elapsedBefore = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // User stopped sharing from the system (status bar chip etc.)
            handler.post { finish() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(intent)
            ACTION_STOP -> finish()
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            else -> if (!isRecording) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (isRecording) finish()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- start

    private fun begin(intent: Intent) {
        if (isRecording) return
        createChannels()

        val micWanted = intent.getBooleanExtra(EXTRA_MIC, true)
        val micAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val mic = micWanted && micAllowed

        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (mic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            startForeground(NOTIF_REC, recordingNotification("Getting ready…", false), type)
        } catch (e: Exception) {
            failAndStop("Couldn't start recording: ${e.message}")
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            failAndStop("Screen recording permission was missing.")
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = try { mpm.getMediaProjection(resultCode, data) } catch (e: Exception) { null }
        if (proj == null) {
            failAndStop("Android didn't allow screen recording.")
            return
        }
        projection = proj
        proj.registerCallback(projectionCallback, handler)

        isRecording = true
        isPaused = false
        finishing = false
        if (micWanted && !micAllowed) {
            Toast.makeText(this, "Mic not allowed — recording without voice-over", Toast.LENGTH_LONG).show()
        }
        notifyChanged()

        val quality = intent.getIntExtra(EXTRA_QUALITY, 1)
        val fps = intent.getIntExtra(EXTRA_FPS, 30)
        val countdown = intent.getIntExtra(EXTRA_COUNTDOWN, 3)
        countdownThen(countdown) { startCapture(mic, quality, fps) }
    }

    private fun countdownThen(n: Int, done: () -> Unit) {
        if (!isRecording) return
        if (n <= 0) {
            toast?.cancel()
            toast = null
            // short gap so the toast has gone before the first frame
            handler.postDelayed({ if (isRecording) done() }, 450)
            return
        }
        toast?.cancel()
        toast = Toast.makeText(this, "Recording in $n…", Toast.LENGTH_SHORT).also { it.show() }
        updateRecordingNotification("Starting in $n…")
        handler.postDelayed({ countdownThen(n - 1, done) }, 1000)
    }

    private fun startCapture(mic: Boolean, quality: Int, fps: Int) {
        val proj = projection ?: return
        val (screenW, screenH, dpi) = screenSize()
        val (w, h) = pickSize(screenW, screenH, quality, fps)
        val bitrate = (w.toLong() * h * fps * 0.12).toLong().coerceIn(4_000_000L, 24_000_000L).toInt()

        val name = "Narrate_" +
            SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.UK).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = try {
            contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) { null }
        if (uri == null) {
            failAndStop("Couldn't create the video file.")
            return
        }
        itemUri = uri

        val fd = try { contentResolver.openFileDescriptor(uri, "rw") } catch (e: Exception) { null }
        if (fd == null) {
            failAndStop("Couldn't open the video file.")
            return
        }
        pfd = fd

        val rec = newRecorder()
        try {
            if (mic) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(fd.fileDescriptor)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(w, h)
            rec.setVideoFrameRate(fps)
            rec.setVideoEncodingBitRate(bitrate)
            if (mic) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioChannels(1)
                rec.setAudioSamplingRate(48_000)
                rec.setAudioEncodingBitRate(160_000)
            }
            rec.setOnErrorListener { _, _, _ -> handler.post { finish() } }
            rec.prepare()
        } catch (e: Exception) {
            rec.release()
            failAndStop("Recorder setup failed: ${e.message}")
            return
        }
        recorder = rec

        try {
            virtualDisplay = proj.createVirtualDisplay(
                "Narrate", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rec.surface, null, handler
            )
            rec.start()
        } catch (e: Exception) {
            failAndStop("Couldn't start capturing: ${e.message}")
            return
        }

        micOn = mic
        isCapturing = true
        elapsedBefore = 0L
        segmentStart = System.currentTimeMillis()
        updateRecordingNotification(null)
        notifyChanged()
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()

    // ---------------------------------------------------------------- pause

    private fun pause() {
        val rec = recorder ?: return
        if (!isCapturing || isPaused) return
        try {
            rec.pause()
            elapsedBefore += System.currentTimeMillis() - segmentStart
            isPaused = true
            updateRecordingNotification(null)
            notifyChanged()
        } catch (_: Exception) { }
    }

    private fun resume() {
        val rec = recorder ?: return
        if (!isPaused) return
        try {
            rec.resume()
            segmentStart = System.currentTimeMillis()
            isPaused = false
            updateRecordingNotification(null)
            notifyChanged()
        } catch (_: Exception) { }
    }

    // ---------------------------------------------------------------- stop

    private fun finish() {
        if (finishing) return
        finishing = true
        handler.removeCallbacksAndMessages(null)
        toast?.cancel()
        toast = null

        var saved = false
        recorder?.let { r ->
            try {
                if (isCapturing) {
                    if (isPaused) r.resume()
                    r.stop()
                    saved = true
                }
            } catch (_: RuntimeException) {
                saved = false // happens if the clip was too short to hold any frames
            }
            try { r.reset() } catch (_: Exception) { }
            r.release()
        }
        recorder = null

        virtualDisplay?.release()
        virtualDisplay = null

        projection?.let { p ->
            projection = null
            try { p.unregisterCallback(projectionCallback) } catch (_: Exception) { }
            try { p.stop() } catch (_: Exception) { }
        }

        try { pfd?.close() } catch (_: Exception) { }
        pfd = null

        val uri = itemUri
        itemUri = null
        if (uri != null) {
            if (saved) {
                try {
                    contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }, null, null)
                    savedNotification(uri)
                } catch (_: Exception) { }
            } else {
                try { contentResolver.delete(uri, null, null) } catch (_: Exception) { }
            }
        }

        isRecording = false
        isPaused = false
        isCapturing = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        notifyChanged()
    }

    private fun failAndStop(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        isRecording = true // so finish() runs its full clean-up
        finish()
    }

    private fun notifyChanged() {
        listener?.invoke()
        try {
            TileService.requestListeningState(this, ComponentName(this, RecordTile::class.java))
        } catch (_: Exception) { }
    }

    // ---------------------------------------------------------------- size

    private fun screenSize(): Triple<Int, Int, Int> {
        val dm = getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") display.getRealMetrics(m)
        return Triple(m.widthPixels, m.heightPixels, m.densityDpi)
    }

    /** Scale the screen to the chosen quality, then shrink until the phone's encoder accepts it. */
    private fun pickSize(sw: Int, sh: Int, quality: Int, fps: Int): Pair<Int, Int> {
        val shortSide = min(sw, sh)
        val target = when (quality) {
            0 -> shortSide
            1 -> min(1080, shortSide)
            else -> min(720, shortSide)
        }
        var scale = target.toDouble() / shortSide
        repeat(25) {
            val w = align(sw * scale)
            val h = align(sh * scale)
            if (encoderSupports(w, h, fps)) return w to h
            scale *= 0.9
        }
        val fallback = 720.0 / shortSide
        return align(sw * fallback) to align(sh * fallback)
    }

    private fun align(v: Double): Int = ((v.roundToInt() / 16) * 16).coerceAtLeast(16)

    private fun encoderSupports(w: Int, h: Int, fps: Int): Boolean {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in infos) {
            if (!info.isEncoder || !info.isHardwareAccelerated) continue
            if (info.supportedTypes.none { it.equals("video/avc", ignoreCase = true) }) continue
            val caps = try { info.getCapabilitiesForType("video/avc").videoCapabilities } catch (_: Exception) { null }
                ?: continue
            if (caps.areSizeAndRateSupported(w, h, fps.toDouble())) return true
        }
        return false
    }

    // ---------------------------------------------------------------- notifications

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_REC, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Narrate is recording"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "Saved recordings", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun serviceIntent(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code,
            Intent(this, RecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun recordingNotification(textOverride: String?, showActions: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CHANNEL_REC)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        val elapsed = elapsedBefore + if (isPaused || !isCapturing) 0L else System.currentTimeMillis() - segmentStart
        when {
            textOverride != null -> b.setContentTitle("Narrate").setContentText(textOverride)
            isPaused -> b.setContentTitle("Paused at ${formatTime(elapsed)}")
                .setContentText(if (micOn) "Screen + voice-over" else "Screen only")
            else -> b.setContentTitle(if (micOn) "Recording screen + voice-over" else "Recording screen")
                .setUsesChronometer(true)
                .setWhen(System.currentTimeMillis() - elapsed)
                .setShowWhen(true)
        }

        if (showActions) {
            if (isPaused) {
                b.addAction(Notification.Action.Builder(null, "Resume", serviceIntent(ACTION_RESUME, 3)).build())
            } else {
                b.addAction(Notification.Action.Builder(null, "Pause", serviceIntent(ACTION_PAUSE, 2)).build())
            }
        }
        b.addAction(Notification.Action.Builder(null, "Stop", serviceIntent(ACTION_STOP, 1)).build())
        return b.build()
    }

    private fun updateRecordingNotification(textOverride: String?) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_REC, recordingNotification(textOverride, isCapturing))
    }

    private fun savedNotification(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val share = Intent.createChooser(
            Intent(Intent.ACTION_SEND)
                .setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            "Share recording"
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val n = Notification.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle("Recording saved")
            .setContentText("Movies/$FOLDER · tap to watch")
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 10, view,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(Notification.Action.Builder(null, "Share",
                PendingIntent.getActivity(this, 11, share,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_DONE, n)
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.UK, "%d:%02d:%02d", h, m, sec)
           else String.format(Locale.UK, "%d:%02d", m, sec)
}
