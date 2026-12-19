package zeppbridge.app

import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Android 15 and later draw apps edge to edge, so the status bar and the gesture bar cover the
 * top and bottom of the screen. This pads [view] by the size of those bars so nothing hides under them.
 */
fun View.padForSystemBars() {
    val left = paddingLeft
    val top = paddingTop
    val right = paddingRight
    val bottom = paddingBottom
    setOnApplyWindowInsetsListener { v, insets ->
        val (l, t, r, b) = if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            listOf(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            @Suppress("DEPRECATION")
            listOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        v.setPadding(left + l, top + t, right + r, bottom + b)
        insets
    }
    requestApplyInsets()
}
