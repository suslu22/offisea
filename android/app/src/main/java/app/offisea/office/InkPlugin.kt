package app.offisea.office

import android.graphics.Color
import android.graphics.RectF
import android.os.Build
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin

/**
 * Düşük gecikmeli kalem izi (Android 10+). Web tarafı (src/core/ink.js) eklenti yoksa ya da
 * desteklenmiyorsa kendi tuval çizimini kullanır. Dışarıya veri göndermez, ek izin gerektirmez.
 */
@CapacitorPlugin(name = "OffiseaInk")
class InkPlugin : Plugin() {
    private var overlay: InkOverlay? = null

    @PluginMethod
    fun status(call: PluginCall) {
        val res = JSObject()
        res.put("supported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        call.resolve(res)
    }

    @PluginMethod
    fun attach(call: PluginCall) {
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    if (overlay == null) overlay = InkOverlay(bridge.webView)
                    call.resolve()
                } catch (e: Throwable) {
                    call.reject("Kalem katmanı açılamadı.")
                }
            } else {
                call.reject("Desteklenmiyor.")
            }
        }
    }

    @PluginMethod
    fun detach(call: PluginCall) {
        activity.runOnUiThread {
            release()
            call.resolve()
        }
    }

    @PluginMethod
    fun begin(call: PluginCall) {
        val d = call.data
        val color = try {
            Color.parseColor(d.optString("color", "#111111"))
        } catch (e: IllegalArgumentException) {
            Color.BLACK
        }
        val points = d.optJSONArray("grid")
        val grid = if (points != null && points.length() == 9) {
            FloatArray(18) { k ->
                (points.optJSONObject(k / 2)?.optDouble(if (k % 2 == 0) "x" else "y", 0.0) ?: 0.0).toFloat()
            }
        } else {
            null
        }
        val stroke = InkStroke(
            id = d.optInt("id"),
            clip = RectF(
                d.optDouble("left").toFloat(), d.optDouble("top").toFloat(),
                d.optDouble("right").toFloat(), d.optDouble("bottom").toFloat(),
            ),
            color = color,
            width = d.optDouble("width", 2.0).toFloat(),
            viewWidth = d.optDouble("viewWidth", 0.0).toFloat(),
            viewHeight = d.optDouble("viewHeight", 0.0).toFloat(),
            grid = grid,
        )
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) overlay?.begin(stroke)
            call.resolve()
        }
    }

    @PluginMethod
    fun end(call: PluginCall) {
        val id = call.data.optInt("id")
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) overlay?.end(id)
            call.resolve()
        }
    }

    override fun handleOnDestroy() {
        release()
    }

    private fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) overlay?.release()
        overlay = null
    }
}
