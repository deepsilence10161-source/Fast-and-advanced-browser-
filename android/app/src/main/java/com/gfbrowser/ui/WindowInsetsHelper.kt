package com.gfbrowser.ui

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.max

/** Keep tappable content clear of Android 15 system bars, cutouts and the keyboard. */
fun Activity.applyGfWindowInsets(root: View, onKeyboardChanged: ((Boolean) -> Unit)? = null) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = false
        isAppearanceLightNavigationBars = false
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, max(bars.bottom, ime.bottom))
        onKeyboardChanged?.invoke(insets.isVisible(WindowInsetsCompat.Type.ime()))
        insets
    }
    ViewCompat.requestApplyInsets(root)
}
