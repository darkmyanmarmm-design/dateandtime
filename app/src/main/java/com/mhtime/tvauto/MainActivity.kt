package com.mhtime.tvauto

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.database.ContentObserver
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

class MainActivity : Activity(), SyncStatus.Listener {

    private class GuideStep(val titleEn: Int, val bodyEn: Int, val titleMy: Int, val bodyMy: Int)

    private val guideSteps = listOf(
        GuideStep(R.string.g1_title_en, R.string.g1_body_en, R.string.g1_title_my, R.string.g1_body_my),
        GuideStep(R.string.g2_title_en, R.string.g2_body_en, R.string.g2_title_my, R.string.g2_body_my),
        GuideStep(R.string.g3_title_en, R.string.g3_body_en, R.string.g3_title_my, R.string.g3_body_my),
        GuideStep(R.string.g4_title_en, R.string.g4_body_en, R.string.g4_title_my, R.string.g4_body_my),
    )

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvClock: TextView
    private lateinit var tvAmPm: TextView
    private lateinit var tvZone: TextView
    private lateinit var tvDate: TextView
    private lateinit var tvUtc: TextView
    private lateinit var tvAdbStatus: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLast: TextView
    private lateinit var tvKey: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnSync: Button
    private lateinit var btnGuide: Button

    // Guide dialog state (null while the dialog is closed)
    private var guideDialog: Dialog? = null
    private var guideBadge: TextView? = null
    private var guideTitleView: TextView? = null
    private var guideStepsBox: LinearLayout? = null
    private var guideNoteView: TextView? = null
    private var guideInMyanmar = false
    private var wasBusy = false

    // Display only. 12-hour clock; Locale.US keeps "AM"/"PM" and ASCII digits on any firmware locale.
    private val timeFmt = SimpleDateFormat("hh:mm:ss", Locale.US)          // 04:12:33
    private val ampmFmt = SimpleDateFormat("a", Locale.US)                 // PM
    private val dateFmt = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault())
    private val utcFmt = SimpleDateFormat("'UTC' yyyy-MM-dd hh:mm:ss a", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }

    private val ticker = object : Runnable {
        override fun run() {
            val nowMs = System.currentTimeMillis()
            val now = Date(nowMs)
            val tz = TimeZone.getDefault()            // re-read each tick: follows timezone changes
            timeFmt.timeZone = tz; ampmFmt.timeZone = tz; dateFmt.timeZone = tz
            tvClock.text = timeFmt.format(now)
            tvAmPm.text = ampmFmt.format(now)
            tvDate.text = dateFmt.format(now)
            val offMin = tz.getOffset(nowMs) / 60_000
            tvZone.text = String.format(
                Locale.US, "%s  (UTC%s%02d:%02d)", tz.id, if (offMin < 0) "-" else "+", abs(offMin) / 60, abs(offMin) % 60
            )
            tvUtc.text = utcFmt.format(now)
            handler.postDelayed(this, 250)
        }
    }

    /** Fires the moment USB debugging is switched on/off in Developer options. */
    private val adbObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = updateAdbBadge()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvClock = findViewById(R.id.tvClock)
        tvAmPm = findViewById(R.id.tvAmPm)
        tvZone = findViewById(R.id.tvZone)
        tvDate = findViewById(R.id.tvDate)
        tvUtc = findViewById(R.id.tvUtc)
        tvAdbStatus = findViewById(R.id.tvAdbStatus)
        tvStatus = findViewById(R.id.tvStatus)
        tvLast = findViewById(R.id.tvLast)
        tvKey = findViewById(R.id.tvKey)
        tvLog = findViewById(R.id.tvLog)
        btnSync = findViewById(R.id.btnSync)
        btnGuide = findViewById(R.id.btnGuide)

        btnSync.setOnClickListener {
            try {
                // force = true: set the clock even if it already looks right (useful to test the ADB path)
                TimeSyncService.start(this, reason = "manual", force = true, attempts = 2)
            } catch (e: Exception) {
                SyncStatus.log("Could not start sync: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        btnGuide.setOnClickListener { showGuide() }
        btnSync.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        SyncStatus.addListener(this)
        contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, adbObserver)
        render()
        updateAdbBadge()
        handler.post(ticker)
    }

    override fun onResume() {
        super.onResume()
        updateAdbBadge()                              // e.g. returning from the Settings app
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        contentResolver.unregisterContentObserver(adbObserver)
        SyncStatus.removeListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        guideDialog?.dismiss()
        super.onDestroy()
    }

    override fun onSyncStatusChanged() = render()

    private fun render() {
        tvStatus.text = SyncStatus.state
        tvLast.text = SyncStatus.lastResult(this)
        tvKey.text = "ADB key: ${AdbKeyStore(this).peekSummary()}"
        tvLog.text = SyncStatus.lines.takeLast(14).joinToString("\n")
        val busy = SyncStatus.busy
        btnSync.isEnabled = !busy
        // Only pull focus back to "Sync Now" when a sync just finished and nothing else has focus,
        // so the D-pad never gets yanked away from the "ADB Setup Guide" button.
        if (wasBusy && !busy && currentFocus == null) btnSync.requestFocus()
        wasBusy = busy
    }

    /* ------------------------------ USB debugging status badge ------------------------------ */

    private fun isAdbEnabled(): Boolean = try {
        Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    } catch (e: Exception) {
        false
    }

    private fun updateAdbBadge() {
        val on = isAdbEnabled()
        styleBadge(tvAdbStatus, on)
        guideBadge?.let { styleBadge(it, on) }
    }

    private fun styleBadge(tv: TextView, enabled: Boolean) {
        val color = if (enabled) 0xFF66BB6A.toInt() else 0xFFFFB74D.toInt()
        tv.text = getString(if (enabled) R.string.adb_status_on else R.string.adb_status_off)
        tv.setTextColor(color)
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor((color and 0x00FFFFFF) or 0x26000000)      // ~15% tint of the status color
            setStroke(dp(2), color)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /* ------------------------------ ADB Setup Guide dialog ------------------------------ */

    private fun showGuide() {
        if (guideDialog?.isShowing == true) return
        val d = Dialog(this, R.style.Theme_TvAuto_Guide)
        d.setContentView(R.layout.dialog_adb_guide)
        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        guideBadge = d.findViewById(R.id.tvGuideStatus)
        guideTitleView = d.findViewById(R.id.tvGuideTitle)
        guideStepsBox = d.findViewById(R.id.stepsContainer)
        guideNoteView = d.findViewById(R.id.tvGuideNote)

        val btnAbout = d.findViewById<Button>(R.id.btnOpenAbout)
        btnAbout.setOnClickListener { openSettings(Settings.ACTION_DEVICE_INFO_SETTINGS) }
        d.findViewById<Button>(R.id.btnOpenDev).setOnClickListener {
            openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        }
        d.findViewById<Button>(R.id.btnLang).setOnClickListener {
            guideInMyanmar = !guideInMyanmar
            renderGuide()
        }
        d.findViewById<Button>(R.id.btnCloseGuide).setOnClickListener { d.dismiss() }   // Back also closes it

        d.setOnDismissListener {
            guideDialog = null
            guideBadge = null
            guideTitleView = null
            guideStepsBox = null
            guideNoteView = null
        }

        guideDialog = d
        renderGuide()
        updateAdbBadge()
        d.show()
        btnAbout.requestFocus()                       // D-pad starts on the first shortcut button
    }

    /** (Re)builds the title, the four step cards and the tip in the selected language. */
    private fun renderGuide() {
        val my = guideInMyanmar
        guideTitleView?.setText(if (my) R.string.guide_title_my else R.string.guide_title_en)
        guideNoteView?.setText(if (my) R.string.guide_note_my else R.string.guide_note_en)
        val box = guideStepsBox ?: return
        box.removeAllViews()
        guideSteps.forEachIndexed { index, step ->
            val card = layoutInflater.inflate(R.layout.item_guide_step, box, false)
            card.findViewById<TextView>(R.id.tvStepNum).text = (index + 1).toString()
            card.findViewById<TextView>(R.id.tvStepTitle).setText(if (my) step.titleMy else step.titleEn)
            card.findViewById<TextView>(R.id.tvStepBody).setText(if (my) step.bodyMy else step.bodyEn)
            box.addView(card)
        }
    }

    /**
     * Opens a Settings screen. Order: requested screen -> general Settings -> Toast.
     * FLAG_ACTIVITY_NEW_TASK is set on every launch; custom TV firmware (Aconatic/Realtek) often lacks
     * one or both screens, so every failure mode is caught.
     */
    private fun openSettings(action: String) {
        if (tryStart(action)) return
        if (action != Settings.ACTION_SETTINGS && tryStart(Settings.ACTION_SETTINGS)) {
            Toast.makeText(this, R.string.toast_settings_fallback, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.toast_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun tryStart(action: String): Boolean = try {
        startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    } catch (e: RuntimeException) {
        false
    }
}
