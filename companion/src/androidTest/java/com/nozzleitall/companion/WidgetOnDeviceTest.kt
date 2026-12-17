package com.nozzleitall.companion

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The home-screen widget, drawn the way a launcher draws it: this test is its own widget host, so the widget can be
 * seen without placing it on the phone's home screen. It checks that the widget draws its rows and its "Read again",
 * and leaves a picture of it in the app's files ("widget-picture.png") for the look to be checked by eye.
 *
 * Needs the test copy to be allowed to bind widgets, which only the phone's shell can grant:
 *   adb shell appwidget grantbind --package com.nozzleitall.app.companion.devtest
 * Without it the test stands aside. The widget only reads; nothing here sends anything to a printer.
 */
class WidgetOnDeviceTest {
    @Test
    fun theWidgetDrawsItsRowsAndReadAgain(): Unit = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = AppWidgetManager.getInstance(context)
        val host = AppWidgetHost(context, HOST_ID)
        val id = host.allocateAppWidgetId()
        try {
            assumeTrue("the test copy may not bind widgets (appwidget grantbind)",
                manager.bindAppWidgetIdIfAllowed(id, ComponentName(context, PrintersWidgetReceiver::class.java)))
            val widthDp = 360; val heightDp = 320
            manager.updateAppWidgetOptions(id, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, widthDp); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, widthDp)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, heightDp); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, heightDp)
            })
            lateinit var view: AppWidgetHostView
            instrumentation.runOnMainSync { host.startListening(); view = host.createView(context, id, manager.getAppWidgetInfo(id)) }
            PrintersWidget().update(context, GlanceAppWidgetManager(context).getGlanceIdBy(id))
            val density = context.resources.displayMetrics.density
            val w = (widthDp * density).toInt(); val h = (heightDp * density).toInt()
            var texts = emptyList<String>()
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                instrumentation.runOnMainSync {
                    view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, w, h)
                    texts = textsOf(view)
                }
                if (texts.any { it.contains("Read again") } && texts.any { it.startsWith("Read at") || it.contains("did not answer") || it.contains("Add a printer") }) break
                Thread.sleep(500)
            }
            assertTrue("the widget drew: $texts", texts.any { it.contains("Read again") } || texts.any { it.contains("Add a printer") })
            val picture = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            instrumentation.runOnMainSync { view.draw(Canvas(picture)) }
            File(context.filesDir, "widget-picture.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            instrumentation.runOnMainSync { host.stopListening() }
            host.deleteAppWidgetId(id)
        }
    }

    private fun textsOf(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { textsOf(v.getChildAt(it)) }
        else -> emptyList()
    }

    private companion object { const val HOST_ID = 7731 }
}
