package lab.cal.mobile

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.junit4.ComposeTestRule
import java.io.File

/**
 * Capturas da interface real (Robolectric com gráficos nativos) quando CAL_SCREENSHOTS_DIR está
 * definido. Desenha a hierarquia de views da Activity num Bitmap (o captureToImage do Compose
 * espera um redesenho que o looper pausado do Robolectric não entrega).
 */
object Shots {
    private val dir = System.getProperty("cal.screenshots.dir").orEmpty()

    fun save(rule: ComposeTestRule, activity: Activity, name: String) {
        if (dir.isBlank()) return
        rule.waitForIdle()
        val view = activity.window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("captura: $name.png ${bmp.width}x${bmp.height}")
    }
}
