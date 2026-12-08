package com.tailremote.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.tailremote.android.host.HostSettings
import com.tailremote.android.input.InputService
import com.tailremote.android.net.DirectNetwork

/** The on-device control panel: start/stop sharing, connection links, and permissions. */
class MainActivity : Activity() {

    private lateinit var settings: HostSettings
    private lateinit var status: TextView
    private lateinit var viewers: TextView
    private lateinit var toggle: Button
    private lateinit var connectHint: TextView
    private lateinit var links: LinearLayout
    private lateinit var passcode: TextView
    private lateinit var controlStatus: TextView
    private lateinit var audioStatus: TextView
    private lateinit var audioButton: Button
    private var shownLinks: List<String>? = null

    private val refresher = object : Runnable {
        override fun run() {
            render()
            status.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = HostSettings(this)
        status = findViewById(R.id.status)
        viewers = findViewById(R.id.viewers)
        toggle = findViewById(R.id.toggle)
        connectHint = findViewById(R.id.connectHint)
        links = findViewById(R.id.links)
        passcode = findViewById(R.id.passcode)
        controlStatus = findViewById(R.id.controlStatus)
        audioStatus = findViewById(R.id.audioStatus)
        audioButton = findViewById(R.id.audio)

        toggle.setOnClickListener {
            if (HostService.state.running) HostService.stop(this) else requestCapture()
        }
        findViewById<Button>(R.id.rotate).setOnClickListener {
            settings.rotateToken()
            shownLinks = null
            Toast.makeText(this, R.string.rotated, Toast.LENGTH_LONG).show()
            render()
        }
        findViewById<Button>(R.id.accessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        audioButton.setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        }
        findViewById<CheckBox>(R.id.showCursor).apply {
            isChecked = settings.showCursor
            setOnCheckedChangeListener { _, checked -> settings.showCursor = checked }
        }
        setUpQuality()
    }

    override fun onResume() {
        super.onResume()
        HostService.onStateChanged = ::render
        refresher.run()
    }

    override fun onPause() {
        HostService.onStateChanged = null
        status.removeCallbacks(refresher)
        super.onPause()
    }

    private fun requestCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // The sharing notification carries the Stop action; ask once, then continue either way.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            // Needed to save received files into Downloads on Android 8-9; sharing works without it.
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_NOTIFICATIONS)
            return
        }
        launchCapturePrompt()
    }

    private fun launchCapturePrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Remote control needs the whole screen, so skip the "single app" option on Android 14+.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            HostService.start(this, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            launchCapturePrompt()
        } else {
            render()
        }
    }

    private fun render() {
        val state = HostService.state
        status.setText(if (state.running) R.string.status_running else R.string.status_stopped)
        viewers.visibility = if (state.running || state.error.isNotEmpty()) View.VISIBLE else View.GONE
        viewers.text = when {
            state.running -> resources.getQuantityString(R.plurals.status_viewers, state.connections, state.connections)
            else -> getString(R.string.start_failed, state.error)
        }
        toggle.setText(if (state.running) R.string.action_stop else R.string.action_start)

        val token = settings.token
        passcode.text = getString(R.string.passcode, token)
        val urls = if (state.running) {
            DirectNetwork.interfaces().map { "${it.label}\n${DirectNetwork.shareUrl(it.address, settings.port, token)}" }
        } else {
            emptyList()
        }
        connectHint.setText(
            when {
                !state.running -> R.string.connect_hint_stopped
                urls.isEmpty() -> R.string.no_network
                else -> R.string.connect_hint
            },
        )
        if (urls != shownLinks) {
            shownLinks = urls
            links.removeAllViews()
            for (entry in urls) links.addView(linkRow(entry))
        }

        controlStatus.setText(if (InputService.isEnabled(this)) R.string.control_on else R.string.control_off)

        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        audioStatus.setText(
            when {
                Build.VERSION.SDK_INT < 29 -> R.string.audio_unsupported
                audioGranted -> R.string.audio_on
                else -> R.string.audio_off
            },
        )
        audioButton.visibility = if (Build.VERSION.SDK_INT >= 29 && !audioGranted) View.VISIBLE else View.GONE
    }

    private fun linkRow(entry: String): View {
        val url = entry.substringAfter('\n')
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        row.addView(
            TextView(this).apply {
                text = entry
                setTextIsSelectable(true)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.action_copy)
                setOnClickListener {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("TailRemote", url))
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                }
            },
        )
        row.addView(
            Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.action_share)
                setOnClickListener {
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null,
                        ),
                    )
                }
            },
        )
        return row
    }

    private fun setUpQuality() {
        val sides = intArrayOf(1280, 1920, 2560, 4096)
        val labels = sides.map { if (it == 4096) getString(R.string.quality_native) else "$it px" }
        val spinner = findViewById<Spinner>(R.id.quality)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(sides.indexOfFirst { it >= settings.maxLongSide }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (settings.maxLongSide != sides[position]) settings.maxLongSide = sides[position]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQUEST_CAPTURE = 1
        const val REQUEST_NOTIFICATIONS = 2
        const val REQUEST_AUDIO = 3
    }
}
