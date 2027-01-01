package com.aidx.app

import android.app.Activity
import android.content.Context
import android.os.Build
import dev.n2k02.updater.UpdateConfig
import dev.n2k02.updater.UpdateInstallGuard
import dev.n2k02.updater.UpdaterController
import kotlinx.coroutines.flow.MutableStateFlow

/** Live shared updater for AIDX's stable and experimental channels. */
internal object LiveUpdater {
    private lateinit var app: Context
    private var instance: UpdaterController? = null
    val experimentalEnabled = MutableStateFlow(false)
    // Manual installation only: external PlayerActivity and Android Auto service
    // starts, downloads, exports and remote/cast work are not one atomic
    // Application-owned admission boundary. Do not register an automatic lease.
    val installGuard = UpdateInstallGuard { true }

    fun init(context: Context) {
        app = context.applicationContext
        if (instance != null) return
        experimentalEnabled.value = prefs().getBoolean("experimentalEnabled", false)
        instance = create()
    }

    private fun prefs() = app.getSharedPreferences("app_updater", Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    private fun versionCode(): Long {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    val installedVersionName: String
        @Suppress("DEPRECATION")
        get() = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "unknown"

    private fun create() = UpdaterController(
        context = app,
        config = UpdateConfig(
            repository = "N2K02/AIDX",
            packageName = app.packageName,
            installedVersionCode = versionCode(),
            experimentalEnabled = experimentalEnabled.value,
        ),
        offerPreferences = prefs(),
    )

    val controller: UpdaterController
        get() = requireNotNull(instance) { "LiveUpdater.init must be called first" }

    fun setExperimentalEnabled(enabled: Boolean) {
        if (experimentalEnabled.value == enabled) return
        controller.cancel()
        prefs().edit().putBoolean("experimentalEnabled", enabled).apply()
        experimentalEnabled.value = enabled
        instance = create()
        controller.check(manual = true)
    }

    fun onResume(activity: Activity) {
        controller.onHostResume(activity, installGuard)
    }
}
