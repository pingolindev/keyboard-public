// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Adds a downloaded language file or voice model that the user opened in the
 * browser, a file manager or the file picker. After a voice model it asks for
 * the microphone, so that the next tap on the keyboard's microphone listens,
 * and offers to delete the download: the keyboard has its own copy.
 */
class OpenFileActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri == null || savedInstanceState != null) {
            finish()
            return
        }
        show(AlertDialog.Builder(this).setView(progress()).setCancelable(false))
        io.execute {
            val added = KeyboardFiles.add(this, uri)
            runOnUiThread { if (!isDestroyed) done(added) }
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        io.shutdown()
        super.onDestroy()
    }

    private fun progress(): LinearLayout {
        val pad = (24 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(context))
            addView(
                TextView(context).apply {
                    text = getString(R.string.open_file_adding)
                    setPadding(pad, 0, 0, 0)
                },
            )
        }
    }

    private fun done(added: KeyboardFiles.Added) {
        if (added.voiceModel) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return voiceAdded(microphone = true)
            dialog?.dismiss()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
            return
        }
        Toast.makeText(applicationContext, added.message, Toast.LENGTH_LONG).show()
        startActivity(
            Intent(this, SetupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MICROPHONE) voiceAdded(microphone = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    /** [microphone]: the user allows it. */
    private fun voiceAdded(microphone: Boolean) = show(
        AlertDialog.Builder(this)
            .setTitle(if (microphone) R.string.voice_ready else R.string.voice_title)
            .setMessage(if (microphone) R.string.voice_ready_hint else R.string.voice_no_mic)
            .setNeutralButton(R.string.voice_delete_download) { _, _ -> deleteDownload() }
            .setPositiveButton(android.R.string.ok) { _, _ -> goBack() }
            .setOnCancelListener { finish() },
    )

    /** To the app the user wants to speak in, not the browser. */
    private fun goBack() {
        VoiceSetupActivity.wayBack(this)?.let(::startActivity)
        finish()
    }

    private fun show(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = builder.show()
    }

    /** Browsers and the file picker let the app that opens a file delete it. */
    private fun deleteDownload() {
        val uri = intent.data ?: return goBack()
        val deleted = try {
            if (DocumentsContract.isDocumentUri(this, uri)) {
                DocumentsContract.deleteDocument(contentResolver, uri)
            } else {
                contentResolver.delete(uri, null, null) > 0
            }
        } catch (e: Exception) {
            // Each provider refuses in its own way.
            false
        }
        if (!deleted) Toast.makeText(applicationContext, R.string.voice_failed, Toast.LENGTH_LONG).show()
        goBack()
    }

    companion object {
        private const val REQUEST_MICROPHONE = 1

        /**
         * Adds the file the user [picked]. The right to read and delete it goes
         * along: otherwise it ends with the activity that opened the picker.
         */
        fun add(context: Context, picked: Intent): Intent = Intent(context, OpenFileActivity::class.java)
            .setData(picked.data)
            .addFlags(picked.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))

        /** The file picker, at the downloads. [ours]: only files of no known type, as language files and voice models are. */
        fun picker(ours: Boolean): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (ours) "application/octet-stream" else "*/*")
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
    }
}
