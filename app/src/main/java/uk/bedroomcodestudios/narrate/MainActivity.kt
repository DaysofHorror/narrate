package uk.bedroomcodestudios.narrate

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        private const val REQ_MIC = 1
        private const val REQ_CAPTURE = 2
        private const val REQ_DELETE = 3
        private const val REQ_STARTUP = 4

        private val BG = Color.parseColor("#0E0F13")
        private val CARD = Color.parseColor("#1A1C23")
        private val LINE = Color.parseColor("#2A2D36")
        private val ACCENT = Color.parseColor("#FF3B4E")
        private val TEXT = Color.parseColor("#F2F3F5")
        private val MUTED = Color.parseColor("#9AA0AC")
    }

    private data class Rec(val uri: Uri, val added: Long, val durationMs: Long, val size: Long)

    private lateinit var prefs: SharedPreferences
    private lateinit var column: LinearLayout
    private lateinit var recordButton: TextView
    private lateinit var statusText: TextView
    private lateinit var listContainer: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var pendingDelete: Uri? = null

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("narrate", MODE_PRIVATE)
        setContentView(buildUi())
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            ui.post { startOrStop() }
        } else {
            askStartupPermissions()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) startOrStop()
    }

    override fun onResume() {
        super.onResume()
        RecorderService.listener = { ui.post { refreshState(); loadRecordings() } }
        refreshState()
        loadRecordings()
    }

    override fun onPause() {
        RecorderService.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ permissions + start

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun askStartupPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!granted(Manifest.permission.POST_NOTIFICATIONS)) want += Manifest.permission.POST_NOTIFICATIONS
            if (!granted(Manifest.permission.READ_MEDIA_VIDEO)) want += Manifest.permission.READ_MEDIA_VIDEO
        } else if (!granted(Manifest.permission.READ_EXTERNAL_STORAGE)) {
            want += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (prefs.getBoolean("mic", true) && !granted(Manifest.permission.RECORD_AUDIO)) {
            want += Manifest.permission.RECORD_AUDIO
        }
        if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), REQ_STARTUP)
    }

    private fun startOrStop() {
        if (RecorderService.isRecording) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
            return
        }
        if (prefs.getBoolean("mic", true) && !granted(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_MIC -> {
                if (!granted(Manifest.permission.RECORD_AUDIO)) {
                    toast("Microphone not allowed — recording without voice-over")
                }
                requestCapture()
            }
            REQ_STARTUP -> loadRecordings()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_CAPTURE -> {
                if (resultCode != RESULT_OK || data == null) {
                    toast("Screen recording wasn't started")
                    return
                }
                val svc = Intent(this, RecorderService::class.java)
                    .setAction(RecorderService.ACTION_START)
                    .putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(RecorderService.EXTRA_DATA, data)
                    .putExtra(RecorderService.EXTRA_MIC, prefs.getBoolean("mic", true))
                    .putExtra(RecorderService.EXTRA_QUALITY, prefs.getInt("quality", 1))
                    .putExtra(RecorderService.EXTRA_FPS, prefs.getInt("fps", 30))
                    .putExtra(RecorderService.EXTRA_COUNTDOWN, if (prefs.getBoolean("countdown", true)) 3 else 0)
                startForegroundService(svc)
                // Get out of the way so you can go to whatever you're recording
                moveTaskToBack(true)
            }
            REQ_DELETE -> {
                if (resultCode == RESULT_OK) {
                    pendingDelete?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                }
                pendingDelete = null
                loadRecordings()
            }
        }
    }

    // ------------------------------------------------------------ UI

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(s: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun card(title: String): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 18)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        c.addView(text(title, 13f, MUTED, true).apply { letterSpacing = 0.12f; isAllCaps = true })
        column.addView(c, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        return c
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true }
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(column)

        scroll.setOnApplyWindowInsetsListener { _, insets ->
            val pad = dp(20)
            val (top, bottom) = barInsets(insets)
            column.setPadding(pad, top + pad, pad, bottom + pad)
            insets
        }

        // Header
        column.addView(text("Narrate", 34f, TEXT, true))
        column.addView(text("Screen recorder with voice-over", 15f, MUTED))

        // Big record button
        recordButton = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.1f
            setOnClickListener { startOrStop() }
        }
        val btnWrap = LinearLayout(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        btnWrap.addView(recordButton, LinearLayout.LayoutParams(dp(156), dp(156)))
        column.addView(btnWrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })

        statusText = text("", 14f, MUTED).apply { gravity = Gravity.CENTER }
        column.addView(statusText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        // Settings
        val s = card("Settings")
        s.addView(switchRow("Voice-over", "Record your voice through the mic while the screen records", "mic", true))
        s.addView(chipRow("Quality", "quality", 1, listOf("Full" to 0, "1080p" to 1, "720p" to 2)))
        s.addView(chipRow("Frame rate", "fps", 30, listOf("30 fps" to 30, "60 fps" to 60)))
        s.addView(switchRow("Countdown", "3 seconds to get ready before recording starts", "countdown", true))
        s.addView(text(
            "Tip: a USB-C mic receiver (like the DJI Mic) is usually picked up automatically when it's plugged in. " +
            "You can also add Narrate to Quick Settings: swipe down, tap the pencil and drag the Narrate tile in.",
            13f, MUTED
        ).apply { setPadding(0, dp(14), 0, 0) })

        // Recordings
        val r = card("Recordings")
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        r.addView(listContainer)

        return scroll
    }

    @Suppress("DEPRECATION")
    private fun barInsets(insets: WindowInsets): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val i = insets.getInsets(WindowInsets.Type.systemBars())
            i.top to i.bottom
        } else {
            insets.systemWindowInsetTop to insets.systemWindowInsetBottom
        }

    private fun switchRow(title: String, sub: String, key: String, def: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(title, 16f, TEXT, true))
        texts.addView(text(sub, 13f, MUTED))
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply() }
        }
        row.addView(sw)
        return row
    }

    private fun chipRow(title: String, key: String, def: Int, options: List<Pair<String, Int>>): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        wrap.addView(text(title, 16f, TEXT, true))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val chips = mutableListOf<Pair<TextView, Int>>()
        fun paint() {
            val current = prefs.getInt(key, def)
            for ((chip, value) in chips) {
                val on = value == current
                chip.background = if (on) rounded(ACCENT, 20) else rounded(CARD, 20, LINE)
                chip.setTextColor(if (on) Color.WHITE else MUTED)
            }
        }
        for ((label, value) in options) {
            val chip = text(label, 14f, MUTED, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(9), dp(16), dp(9))
                setOnClickListener { prefs.edit().putInt(key, value).apply(); paint() }
            }
            chips += chip to value
            row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        paint()
        wrap.addView(row)
        return wrap
    }

    private fun refreshState() {
        val recording = RecorderService.isRecording
        recordButton.text = if (recording) "■  STOP" else "●  REC"
        recordButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (recording) Color.parseColor("#2A2D36") else ACCENT)
            setStroke(dp(6), if (recording) ACCENT else Color.parseColor("#55FF3B4E"))
        }
        statusText.text = when {
            recording && RecorderService.isPaused -> "Paused — resume or stop from the notification"
            recording -> "Recording — stop here, from the notification, or the Quick Settings tile"
            else -> "Tap to record. Videos save to Movies/${RecorderService.FOLDER}."
        }
    }

    // ------------------------------------------------------------ recordings list

    private fun loadRecordings() {
        io.execute {
            val list = mutableListOf<Rec>()
            try {
                val cols = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE
                )
                contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols,
                    "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("Movies/${RecorderService.FOLDER}%"),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        list += Rec(
                            ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                            c.getLong(1), c.getLong(2), c.getLong(3)
                        )
                    }
                }
            } catch (_: Exception) { }
            ui.post { if (!isFinishing && !isDestroyed) renderList(list) }
        }
    }

    private fun renderList(list: List<Rec>) {
        listContainer.removeAllViews()
        if (list.isEmpty()) {
            listContainer.addView(text("Nothing yet — your recordings will show here.", 14f, MUTED)
                .apply { setPadding(0, dp(12), 0, dp(4)) })
            return
        }
        val dateFmt = SimpleDateFormat("dd/MM/yy · HH:mm", Locale.UK)
        for (rec in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                setOnClickListener { play(rec.uri) }
            }
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(Color.parseColor("#000000"), 10)
                clipToOutline = true
            }
            row.addView(thumb, LinearLayout.LayoutParams(dp(58), dp(100)))

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, 0, 0)
            }
            info.addView(text(dateFmt.format(Date(rec.added * 1000)), 16f, TEXT, true))
            info.addView(text("${formatTime(rec.durationMs)}  ·  ${formatSize(rec.size)}", 13f, MUTED))
            val actions = LinearLayout(this).apply { setPadding(0, dp(10), 0, 0) }
            actions.addView(action("Play") { play(rec.uri) })
            actions.addView(action("Share") { share(rec.uri) })
            actions.addView(action("Delete") { confirmDelete(rec.uri) })
            info.addView(actions)
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

            if (listContainer.childCount > 0) {
                listContainer.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(-1, dp(1)))
            }
            listContainer.addView(row)

            io.execute {
                val bmp = try { contentResolver.loadThumbnail(rec.uri, Size(240, 420), null) } catch (_: Exception) { null }
                if (bmp != null) ui.post { thumb.setImageBitmap(bmp) }
            }
        }
    }

    private fun action(label: String, onClick: () -> Unit) = text(label, 13f, TEXT, true).apply {
        background = rounded(CARD, 14, LINE)
        setPadding(dp(14), dp(7), dp(14), dp(7))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }
    }

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000) String.format(Locale.UK, "%.2f GB", bytes / 1e9)
        else String.format(Locale.UK, "%.1f MB", bytes / 1e6)

    private fun play(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            toast("No video player found")
        }
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private fun confirmDelete(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Delete this recording?")
            .setMessage("It will be removed from your phone.")
            .setPositiveButton("Delete") { _, _ -> delete(uri) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun delete(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
            loadRecordings()
        } catch (e: SecurityException) {
            // Files made before a reinstall belong to the "old" app, so Android asks you to confirm.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pendingDelete = null
                    val pi = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                    startIntentSenderForResult(pi.intentSender, REQ_DELETE, null, 0, 0, 0)
                } else if (e is RecoverableSecurityException) {
                    pendingDelete = uri
                    startIntentSenderForResult(e.userAction.actionIntent.intentSender, REQ_DELETE, null, 0, 0, 0)
                } else {
                    toast("Couldn't delete that recording")
                }
            } catch (_: Exception) {
                toast("Couldn't delete that recording")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
