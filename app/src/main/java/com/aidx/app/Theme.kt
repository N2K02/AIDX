package com.aidx.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import dev.n2k02.theme.N2K02Theme
import dev.n2k02.theme.N2K02DashboardTheme

/** App-owned surfaces always follow Android, including live uiMode changes. */
@Composable
internal fun AidxTheme(content: @Composable () -> Unit) {
    N2K02Theme(darkTheme = isSystemInDarkTheme()) { N2K02DashboardTheme(content = content) }
}
