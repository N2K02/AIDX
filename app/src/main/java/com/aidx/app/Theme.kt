package com.aidx.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import dev.n2k02.theme.N2K02Theme

/** Shared Material 3 Expressive design system used by all N2K02 apps. */
@Composable
internal fun AidxTheme(shade: Shade = Shade.SYSTEM, content: @Composable () -> Unit) {
    N2K02Theme(darkTheme = when (shade) { Shade.SYSTEM -> isSystemInDarkTheme(); Shade.LIGHT -> false; Shade.DARK -> true }, content = content)
}
