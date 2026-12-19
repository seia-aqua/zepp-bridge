package zeppbridge.app

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView

/** Explains to Health Connect (and the person) what the app reads and why. */
class PermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            setPadding(32, 32, 32, 32)
            textSize = 16f
            text = """
                Zepp Bridge は Health Connect から次のデータを読み取るだけで、書き込みはしません。
                ・歩数、距離、活動カロリー
                ・心拍数、安静時心拍数
                ・睡眠

                読み取ったデータは、あなたの Zepp Life アカウントへ送るためだけに使い、
                このスマホとZeppのサーバー以外には送りません。
            """.trimIndent()
        }
        val scroll = ScrollView(this).apply { addView(text) }
        scroll.padForSystemBars()
        setContentView(scroll)
    }
}
