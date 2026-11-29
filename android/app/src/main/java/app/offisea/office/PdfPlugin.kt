package app.offisea.office

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Yerel PDF okuma ve kalem ekranı. WebView'in tam üstüne açılır; belge web tarafında kalır, her
 * değişiklik anında "change" olayıyla bildirilir. Dışarıya veri göndermez, ek izin gerektirmez.
 */
@CapacitorPlugin(name = "OffiseaPdf")
class PdfPlugin : Plugin() {
    private var screen: LinearLayout? = null
    private var pages: PdfPages? = null
    private var doc: PdfDoc? = null
    private var opening = false
    private var layoutListener: View.OnLayoutChangeListener? = null

    @PluginMethod
    fun open(call: PluginCall) {
        val name = call.getString("name") ?: ""
        if (!NAME.matches(name)) {
            call.reject("Geçersiz dosya adı.")
            return
        }
        activity.runOnUiThread {
            if (opening || screen != null) {
                call.reject("Ekran zaten açık.")
                return@runOnUiThread
            }
            opening = true
            val next = PdfDoc(File(context.cacheDir, name))
            next.worker.execute {
                // Uygulama kapatılınca geride kalmış eski kopyalar
                context.cacheDir.listFiles()?.forEach { if (it.name != name && NAME.matches(it.name)) it.delete() }
                try {
                    next.load()
                    val data = call.data
                    val notes = readNotes(data.optJSONArray("items"), next.pageCount)
                    val overlays = readOverlays(data.optJSONArray("overlays"), next.pageCount)
                    activity.runOnUiThread {
                        opening = false
                        try {
                            show(next, data, notes, overlays)
                            val page = data.optInt("page").coerceIn(0, next.pageCount - 1)
                            val res = JSObject()
                            res.put("page", page)
                            res.put("pageWidth", next.width(page).toDouble())
                            res.put("pageHeight", next.height(page).toDouble())
                            res.put("pageCount", next.pageCount)
                            call.resolve(res)
                        } catch (e: Throwable) {
                            next.close()
                            call.reject("PDF ekranı açılamadı.")
                        }
                    }
                } catch (e: Throwable) {
                    activity.runOnUiThread { opening = false }
                    next.close()
                    call.reject("Bu PDF yerel ekranda açılamıyor.")
                }
            }
        }
    }

    @PluginMethod
    fun close(call: PluginCall) {
        activity.runOnUiThread {
            dismiss()
            call.resolve()
        }
    }

    override fun handleOnDestroy() {
        dismiss()
    }

    private fun readNotes(list: JSONArray?, pageCount: Int): MutableList<Note> {
        val out = ArrayList<Note>()
        if (list == null) return out
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val page = o.optInt("p", -1)
            if (page < 0 || page >= pageCount) continue
            val colorText = o.optString("c", "#111111")
            val color = parseColor(colorText)
            val id = o.optString("id")
            if (o.optString("t") == "ink") {
                val pts = o.optJSONArray("pts") ?: continue
                if (pts.length() < 2) continue
                val points = FloatArray(pts.length() / 2 * 2) { k -> pts.optDouble(k, 0.0).toFloat() }
                out.add(InkNote(id, page, points, color, colorText, o.optDouble("w", 2.0).toFloat()))
            } else if (o.optString("t") == "hl") {
                val x = o.optDouble("x").toFloat()
                val y = o.optDouble("y").toFloat()
                out.add(MarkNote(id, page, RectF(x, y, x + o.optDouble("w").toFloat(), y + o.optDouble("h").toFloat()), color))
            }
        }
        return out
    }

    private fun readOverlays(list: JSONArray?, pageCount: Int): Map<Int, Bitmap> {
        val out = HashMap<Int, Bitmap>()
        if (list == null) return out
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val page = o.optInt("p", -1)
            if (page < 0 || page >= pageCount) continue
            val png = Base64.decode(o.optString("png"), Base64.DEFAULT)
            // Bellek için yarı çözünürlükte
            val options = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeByteArray(png, 0, png.size, options)?.let { out[page] = it }
        }
        return out
    }

    private fun readGrid(points: JSONArray?): FloatArray? {
        if (points == null || points.length() != 9) return null
        return FloatArray(18) { k ->
            (points.optJSONObject(k / 2)?.optDouble(if (k % 2 == 0) "x" else "y", 0.0) ?: 0.0).toFloat()
        }
    }

    private fun parseColor(text: String): Int = try {
        Color.parseColor(text)
    } catch (e: IllegalArgumentException) {
        Color.BLACK
    }

    private fun emit(key: String, value: JSArray) {
        val event = JSObject()
        event.put(key, value)
        notifyListeners("change", event)
    }

    @SuppressLint("SetTextI18n")
    private fun show(next: PdfDoc, data: JSONObject, notes: MutableList<Note>, overlays: Map<Int, Bitmap>) {
        val webView = bridge.webView
        val parent = webView.parent as ViewGroup
        val viewWidth = data.optDouble("viewWidth", 0.0).toFloat()
        val density = if (viewWidth > 0f) webView.width / viewWidth else context.resources.displayMetrics.density
        val grids = data.optJSONObject("grids")
        val view = PdfPages(
            context, next, data.optInt("page"), notes, overlays,
            readGrid(grids?.optJSONArray("yatay")), readGrid(grids?.optJSONArray("dikey")), density,
        )

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val padding = (8 * density).toInt()
        fun button(label: String, textColor: Int = Color.WHITE, action: (Button) -> Unit): Button {
            val b = Button(context)
            b.text = label
            b.isAllCaps = false
            b.setTextColor(textColor)
            b.setBackgroundColor(Color.TRANSPARENT)
            b.minWidth = 0
            b.minimumWidth = 0
            b.setPadding(padding, padding, padding, padding)
            b.setOnClickListener { action(b) }
            bar.addView(b)
            return b
        }

        button("✕ Kapat") { dismiss() }
        val tools = ArrayList<Pair<Tool, Button>>()
        fun select(tool: Tool) {
            view.tool = tool
            for ((t, b) in tools) b.setBackgroundColor(if (t == tool) SELECTED else Color.TRANSPARENT)
        }
        tools.add(Tool.PEN to button("Kalem") { select(Tool.PEN) })
        tools.add(Tool.ERASER to button("Silgi") { select(Tool.ERASER) })
        tools.add(Tool.HAND to button("Kaydır") { select(Tool.HAND) })
        val undo = button("↶ Geri al") { view.undo() }
        undo.isEnabled = false
        undo.alpha = 0.4f

        val swatches = ArrayList<Button>()
        for ((text, shown) in COLORS) {
            val b = button("●", parseColor(shown)) { me ->
                view.penColor = parseColor(text)
                view.penColorText = text
                for (s in swatches) s.setBackgroundColor(if (s === me) SELECTED else Color.TRANSPARENT)
                select(Tool.PEN)
            }
            b.textSize = 22f
            swatches.add(b)
        }
        swatches[0].setBackgroundColor(SELECTED)
        var widthIndex = 1
        button("Orta uç") { me ->
            widthIndex = (widthIndex + 1) % WIDTHS.size
            view.penWidth = WIDTHS[widthIndex].first
            me.text = WIDTHS[widthIndex].second
        }
        val label = TextView(context)
        label.setTextColor(Color.LTGRAY)
        label.setPadding(padding, 0, padding, 0)
        bar.addView(label)
        select(Tool.PEN)

        view.onPage = { label.text = "${it + 1} / ${next.pageCount}" }
        view.onUndoState = {
            undo.isEnabled = it
            undo.alpha = if (it) 1f else 0.4f
        }
        view.onAdded = { note ->
            val o = JSObject()
            o.put("id", note.id)
            o.put("p", note.page)
            val pts = JSArray()
            for (v in note.points) pts.put(Math.round(v * 10) / 10.0)
            o.put("pts", pts)
            o.put("c", note.colorText)
            o.put("w", Math.round(note.width * 10) / 10.0)
            o.put("pw", next.width(note.page).toDouble())
            o.put("ph", next.height(note.page).toDouble())
            val list = JSArray()
            list.put(o)
            emit("added", list)
        }
        view.onRemoved = { ids -> emit("removed", JSArray().also { list -> for (id in ids) list.put(id) }) }
        view.onRestored = { ids -> emit("restored", JSArray().also { list -> for (id in ids) list.put(id) }) }

        val root = LinearLayout(context)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.rgb(24, 24, 30))
        root.isClickable = true // dokunuşlar alttaki WebView'e geçmesin
        val scroll = HorizontalScrollView(context)
        scroll.isHorizontalScrollBarEnabled = false
        scroll.addView(bar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        parent.addView(root, ViewGroup.LayoutParams(webView.width, webView.height))
        root.x = webView.x
        root.y = webView.y
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            root.post {
                val lp = root.layoutParams ?: return@post
                if (lp.width != webView.width || lp.height != webView.height) {
                    lp.width = webView.width
                    lp.height = webView.height
                    root.layoutParams = lp
                }
                root.x = webView.x
                root.y = webView.y
            }
        }
        webView.addOnLayoutChangeListener(listener)
        layoutListener = listener
        screen = root
        pages = view
        doc = next
    }

    private fun dismiss() {
        val root = screen ?: return
        val view = pages
        val page = view?.page() ?: 0
        layoutListener?.let { bridge.webView.removeOnLayoutChangeListener(it) }
        layoutListener = null
        (root.parent as? ViewGroup)?.removeView(root)
        view?.release()
        doc?.close()
        screen = null
        pages = null
        doc = null
        val event = JSObject()
        event.put("page", page)
        notifyListeners("closed", event)
    }

    private companion object {
        val NAME = Regex("kalem-[a-z0-9]+\\.pdf")
        val SELECTED = Color.rgb(70, 62, 110)
        // Kaydedilen renk (web ile aynı) ve koyu çubukta görünen karşılığı
        val COLORS = listOf("#111111" to "#f2f2f2", "#1a3fa8" to "#6f8dff", "#b3261e" to "#ff6b60", "#1e7a3a" to "#55c977")
        val WIDTHS = listOf(1.2f to "İnce uç", 2.4f to "Orta uç", 4.5f to "Kalın uç")
    }
}
