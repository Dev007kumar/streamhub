package com.example.util

import android.content.ClipboardManager
import android.content.Context

object ClipboardUtils {

    fun readPlainText(context: Context): String? {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val text = clip.getItemAt(0).coerceToText(context)?.toString()?.trim()
        return text?.takeIf { it.isNotEmpty() }
    }
}
