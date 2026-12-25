package dev.bypass.hyper

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 没有 Shizuku 时界面也必须能打开，并且不允许开启旁路。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
class ScreenTest {

    @Test fun opensWithoutShizuku() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.accessCard).visibility)
        assertFalse(a.findViewById<Button>(R.id.toggle).isEnabled)
        assertEquals("正常充电", a.findViewById<TextView>(R.id.phase).text.toString())
        shoot(a.window.decorView, "home")
    }

    @Test fun statusBarIconsContrastInLightTheme() = assertEquals(true, lightStatusBar())

    @Test @Config(qualifiers = "+night")
    fun statusBarIconsContrastInDarkTheme() = assertEquals(false, lightStatusBar())

    private fun lightStatusBar(): Boolean {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val v = TypedValue()
        check(a.theme.resolveAttribute(android.R.attr.windowLightStatusBar, v, true))
        return v.data != 0
    }

    @Test fun recordSurvivesRestart() {
        val ctx = RuntimeEnvironment.getApplication()
        val key = CustomKey("system", "bypass_x", "1", null)
        for (r in listOf(
            Record(Attempt(Channel.HAL, SmartMode.ALWAYS), "2", null),
            Record(Attempt(Channel.CUSTOM), null, key),
            Record(Attempt(Channel.SIDE_ROAD), "2", null, "1"),
            null,
        )) {
            Store(ctx).record = r
            assertEquals(r, Store(ctx).record)
        }
    }

    /** 设置 -Dshots=目录 时输出截图，便于检查布局。 */
    private fun shoot(v: View, name: String) {
        val dir = System.getProperty("shots") ?: return
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }
}
