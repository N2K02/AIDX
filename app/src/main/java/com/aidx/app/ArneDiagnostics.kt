package com.aidx.app

import android.util.Log

/** Fixed, bounded technical metrics for Logcat; never persist them in application files. */
internal object ArneDiagnostics {
    val log = ArneTelemetry({ System.nanoTime() / 1_000_000 }, { !Incognito.on }) { Log.d("AIDX-ARNE",it) }
}
