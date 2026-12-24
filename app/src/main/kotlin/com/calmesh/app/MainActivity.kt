package com.calmesh.app

import android.Manifest.permission.READ_CALENDAR
import android.Manifest.permission.WRITE_CALENDAR
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.text.format.DateUtils
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var page: LinearLayout
    private val settings by lazy { Settings(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(24)) }
        setContentView(ScrollView(this).apply {
            addView(page)
            setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom); i
            }
        })
        if (!Sync.permitted(this)) requestPermissions(arrayOf(READ_CALENDAR, WRITE_CALENDAR), 1)
    }

    override fun onResume() { super.onResume(); draw() }
    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) = draw()

    private fun draw() {
        page.removeAllViews()
        text("CalMesh", 28f)
        if (!Sync.permitted(this)) {
            text("CalMesh needs calendar access to copy events between your calendars. Nothing leaves the phone except through your own calendar accounts.")
            button("Allow calendar access") {
                if (shouldShowRequestPermissionRationale(READ_CALENDAR)) requestPermissions(arrayOf(READ_CALENDAR, WRITE_CALENDAR), 1)
                else openAppSettings()
            }
            return
        }

        val calendars = CalendarStore(contentResolver).calendars
        if (settings.chosen == null) settings.chosen = defaults(calendars)
        val chosen = settings.chosen!!

        text(when {
            !settings.on -> "Sync is off."
            settings.lastRun == 0L -> "Sync is on."
            else -> "Sync is on. Last ran ${DateUtils.getRelativeTimeSpanString(settings.lastRun)}.\n${settings.result}"
        })
        if (settings.on && settings.held > 0) {
            text("${settings.held} events disappeared at once, so their copies were kept. Delete them only if you removed those events yourself.")
            button("Delete those ${settings.held} events everywhere") { work({ Sync.run(this, allowMassDelete = true) }) { draw() } }
        }

        text("Calendars", 20f)
        if (calendars.isEmpty()) text("No calendars found. Add your Google accounts in the phone's settings, under Accounts.")
        for (cal in calendars) {
            val config = chosen.firstOrNull { it.key == cal.key }
            page.addView(CheckBox(this).apply {
                text = if (cal.name == cal.account) cal.name else "${cal.name}\n${cal.account}"
                textSize = 16f; isChecked = config != null; minHeight = dp(48)
                setOnClickListener { change(chosen.filter { it.key != cal.key } + if (isChecked) listOf(CalendarConfig(cal.key, isWork(cal))) else emptyList()) }
            })
            if (config != null) page.addView(Switch(this).apply {
                text = "Show copies here as \"Busy\""
                isChecked = config.hideDetails; minHeight = dp(48); setPadding(dp(36), 0, 0, 0)
                setOnClickListener { change(chosen.map { if (it.key == cal.key) it.copy(hideDetails = isChecked) else it }) }
            })
        }

        if (settings.on) {
            button("Sync now") { work({ Sync.run(this) }) { draw() } }
            button("Turn off") { settings.on = false; SyncJob.cancel(this); draw() }
        } else {
            button("Preview and start") { preview() }.isEnabled = chosen.count { c -> calendars.any { it.key == c.key } } > 1
        }
        button("Remove all copies") {
            AlertDialog.Builder(this).setTitle("Remove all copies?")
                .setMessage("Deletes every copy CalMesh made and turns sync off. Your original events stay.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ -> work({ Sync.removeCopies(this) }) { toast("$it copies removed"); draw() } }.show()
        }
        text("If sync stops when the phone is idle, open app settings and set Battery to Unrestricted.")
        button("App settings") { openAppSettings() }
    }

    /** Changing what syncs turns sync off, so the next start shows a fresh preview. */
    private fun change(to: List<CalendarConfig>) {
        settings.chosen = to
        if (settings.on) { settings.on = false; SyncJob.cancel(this); toast("Sync is off until you start it again") }
        draw()
    }

    private fun preview() = work({ Sync.preview(this) }) { plan ->
        val names = CalendarStore(contentResolver).calendars.associate { it.key to if (it.google) it.account else it.name }
        val lines = plan.creates.groupBy { it.calendar }.map { (cal, w) -> "${names[cal]}: ${w.size} added" }
        val other = listOfNotNull(
            plan.updates.size.takeIf { it > 0 }?.let { "$it updated" },
            plan.deletes.size.takeIf { it > 0 }?.let { "$it removed" },
        )
        AlertDialog.Builder(this).setTitle("Start syncing?")
            .setMessage((lines + other).ifEmpty { listOf("Your calendars already match.") }.joinToString("\n"))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Start") { _, _ ->
                settings.on = true; SyncJob.start(this)
                work({ Sync.run(this) }) { draw() }
            }.show()
    }

    private fun defaults(all: List<PhoneCalendar>) =
        all.filter { it.primary || !it.google }.map { CalendarConfig(it.key, isWork(it)) }

    /** School and work accounts can be read by their admins, so copies there start out hidden. */
    private fun isWork(c: PhoneCalendar) = c.google && !c.account.endsWith("@gmail.com") && !c.account.endsWith("@googlemail.com")

    private fun <T> work(job: () -> T, done: (T) -> Unit) {
        toast("Working…")
        Sync.worker.execute {
            val r = runCatching(job)
            runOnUiThread { if (!isDestroyed) r.onSuccess(done).onFailure { toast("Failed: ${it.message}"); draw() } }
        }
    }

    private fun openAppSettings() = startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float = 15f) = page.addView(TextView(this).apply { text = s; textSize = size; setPadding(0, dp(8), 0, dp(8)) })
    private fun button(s: String, click: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; setOnClickListener { click() } }.also(page::addView)
}
