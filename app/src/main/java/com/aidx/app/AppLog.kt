package com.aidx.app

import android.util.Log

/** Short technical events for Logcat only. Nothing is stored and file names are never written. */
internal object AppLog {
    fun add(tag: String, message: String) {
        Log.d("AIDX-" + tag.take(12), message.replace(Regex("(?i)(content|file|https?)://\\S+"), "[URI]").replace('\n', ' ').take(1000))
    }
}
