package com.crossclip.app.receiver

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.crossclip.app.service.SyncForegroundService

class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val selectedText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            if (!selectedText.isNullOrEmpty()
                && selectedText.length <= 256 * 1024
                && !selectedText.trim().startsWith("crossclip://pair?", ignoreCase = true)
            ) {
                SyncForegroundService.instance?.sendTextManual(selectedText)
            }
        }
        finish()
    }
}
