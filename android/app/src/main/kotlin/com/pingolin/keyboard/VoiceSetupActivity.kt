// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.widget.SimpleAdapter
import android.widget.Toast
import java.io.File

/**
 * What voice typing needs before its first use, asked for over the app the user
 * is in: a voice model, chosen here and downloaded by the browser, and the
 * microphone. Android lets no app read another app's downloads, so the user
 * opens the finished file in the browser ([OpenFileActivity]), or comes back
 * here and picks it: from Android 11 on the keyboard sees that it is there.
 */
class VoiceSetupActivity : Activity() {
    private var dialog: AlertDialog? = null

    /** The system's question or the file picker is open. */
    private var waiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // Android closed this screen meanwhile: only an answer still to come is of use.
            waiting = savedInstanceState.getBoolean(WAITING)
            if (!waiting) finish()
            return
        }
        if (intent.getBooleanExtra(ASK_MICROPHONE, false)) {
            waiting = true
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
        }
        val language = intent.getStringExtra(LANGUAGE)
        val download = arrived(this) ?: language?.let(::downloaded)
        if (download != null) return pick(download)
        showModels()
        if (language != null) sayNotYet()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(WAITING, waiting)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    /** A model for [language] that the browser has downloaded, other than the one in use. */
    private fun downloaded(language: String): String? {
        val models = VoiceModels.get(this)
        val inUse = models.installed()?.first
        return VoiceDownloads.find(models.official.filter { it.live && it != inUse && it.knows(language) }, downloads())?.name
    }

    /** The user is back before the browser is done: without a word, the choice of models would look like a failure. */
    private fun sayNotYet() {
        val model = expected(this) ?: return
        Toast.makeText(applicationContext, getString(R.string.voice_not_yet, model.file), Toast.LENGTH_LONG).show()
    }

    private fun showModels() {
        val memory = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val languages = KeyboardSettings(this).languages
        val models = VoiceModels.offer(
            VoiceModels.get(this).official,
            languages,
            fast = EngineLibrary.isFast,
            // A 32-bit app has no room for a large model, whatever the phone has.
            memory = if (Process.is64Bit()) memory.totalMem else 0,
        )
        val rows = models.mapIndexed { i, model ->
            val size = Formatter.formatShortFileSize(this, model.bytes)
            mapOf(NAME to nameOf(model, languages), NOTE to if (i == 0) getString(R.string.voice_recommended, size) else size)
        }
        val list = SimpleAdapter(
            this,
            rows,
            android.R.layout.simple_list_item_2,
            arrayOf(NAME, NOTE),
            intArrayOf(android.R.id.text1, android.R.id.text2),
        )
        show(
            AlertDialog.Builder(this)
                .setTitle(R.string.voice_choose)
                .setAdapter(list) { _, which -> download(models[which]) }
                .setNeutralButton(R.string.voice_open_download) { _, _ -> pick() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() },
        )
    }

    /** A model of many languages goes by the user's: "Deutsch and 24 more". */
    private fun nameOf(model: VoiceModelFile, tags: List<String>): String {
        val more = model.othersThan(tags)
        if (more == 0) return model.name
        val official = Languages.get(this).official
        val names = tags.filter(model::knows).mapNotNull { official[it]?.name }
        return getString(R.string.voice_languages, names.joinToString(", "), more)
    }

    private fun download(model: VoiceModelFile) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(VoiceModels.downloadUrl(model))))
            chosen = model to SystemClock.elapsedRealtime()
            // Shows over the browser.
            val hint = if (SEES_DOWNLOADS) R.string.voice_download_hint else R.string.voice_download_hint_open
            Toast.makeText(applicationContext, hint, Toast.LENGTH_LONG).show()
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(applicationContext, R.string.no_browser, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun show(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = builder.setOnCancelListener { finish() }.show()
    }

    /** The file picker. [download]: the file to pick, if it is known. */
    private fun pick(download: String? = null) {
        waiting = true
        startActivityForResult(OpenFileActivity.picker(ours = true), REQUEST_FILE)
        // Shows over the picker.
        if (download != null) Toast.makeText(applicationContext, getString(R.string.voice_pick_hint, download), Toast.LENGTH_LONG).show()
    }

    @Deprecated("The replacement needs a library this app does without.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE) return
        waiting = false
        if (resultCode != RESULT_OK || data?.data == null) {
            // The microphone listens again with the model in use, if there is one.
            chosen = null
            return showModels()
        }
        startActivity(OpenFileActivity.add(this, data))
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MICROPHONE) return
        waiting = false
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (granted || shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) return finish()
        // Refused for good: only Android's settings can change that.
        show(
            AlertDialog.Builder(this)
                .setMessage(R.string.voice_no_mic)
                .setPositiveButton(R.string.tool_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                    finish()
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() },
        )
    }

    companion object {
        private const val ASK_MICROPHONE = "microphone"
        private const val LANGUAGE = "language"
        private const val WAITING = "waiting"
        private const val NAME = "name"
        private const val NOTE = "note"
        private const val REQUEST_MICROPHONE = 1
        private const val REQUEST_FILE = 2

        /** The app the user was writing in, and when: after the download they want to go back there. */
        private var cameFrom: Pair<String, Long>? = null
        private const val STILL_WANTED_MS = 15 * 60_000L

        /** The model the browser was asked for, and when. */
        private var chosen: Pair<VoiceModelFile, Long>? = null
        private const val DOWNLOADING_MS = 60 * 60_000L

        /** Before Android 11 the keyboard cannot see a download. */
        private val SEES_DOWNLOADS = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        private fun downloads(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        /** The model the browser was asked for not long ago, while another one or none is in use. */
        private fun expected(context: Context): VoiceModelFile? {
            val (model, since) = chosen ?: return null
            if (!SEES_DOWNLOADS || SystemClock.elapsedRealtime() - since > DOWNLOADING_MS) return null
            return model.takeIf { it != VoiceModels.get(context).installed()?.first }
        }

        /**
         * The file of the model the user chose, once the browser has
         * downloaded it. The next tap on the microphone opens the file picker
         * at it, also with another model in use.
         */
        fun arrived(context: Context): String? = expected(context)?.let { VoiceDownloads.find(listOf(it), downloads())?.name }

        /**
         * Opens the choice of models. [app]: the package the user is in.
         * [language]: the keyboard language they want to speak. If a model for
         * it is among the downloads, the file picker opens instead.
         */
        fun chooseModel(context: Context, app: String?, language: String?): Intent {
            cameFrom = app?.let { it to SystemClock.elapsedRealtime() }
            return intent(context).putExtra(LANGUAGE, language)
        }

        /** Asks for the microphone. */
        fun askMicrophone(context: Context): Intent = intent(context).putExtra(ASK_MICROPHONE, true)

        private fun intent(context: Context) =
            Intent(context, VoiceSetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        /**
         * The app the user chose the model in, as they left it, or null if that
         * was long ago. Android lets a keyboard see the apps it types in.
         */
        fun wayBack(context: Context): Intent? {
            val (app, since) = cameFrom ?: return null
            cameFrom = null
            if (SystemClock.elapsedRealtime() - since > STILL_WANTED_MS) return null
            return context.packageManager.getLaunchIntentForPackage(app)
        }
    }
}
