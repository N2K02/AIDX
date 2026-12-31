package com.aidx.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Android 17 asks the user before an app may reach devices at home (shares, Cast, local streams). */
internal object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    fun needed(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED
}
