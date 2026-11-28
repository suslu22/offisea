package app.offisea.office

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer

/** Web tarafının bir çizgi için verdiği ayarlar (CSS pikseli). */
class InkStroke(
    val id: Int,
    val clip: RectF,
    val color: Int,
    val width: Float,
    /** Web görünümünün CSS boyutu (innerWidth / innerHeight). */
    val viewWidth: Float,
    val viewHeight: Float,
    /** Kalem kayması düzeltmesi: 9 nokta, [x0, y0, x1, y1, ...]; yoksa null. */
    val grid: FloatArray?,
)

/** Tek seferde çizilen parça (bir dokunuş olayında biriken noktalar). */
private class Segment(val path: Path, val color: Int, val width: Float, val clip: RectF)

/**
 * Süren kalem çizgisini WebView'in üstündeki saydam bir katmana "ön tampon" ile çizer; ekran
 * kuyruğunu beklemediği için çizgi kalemin daha yakınından gelir. Yalnızca görüntüdür: dokunuşları
 * tüketmez, noktaları web tarafı toplayıp kaydeder ve çizgi bitince bu katmanı sildirir.
 * Tüm yöntemler ana (UI) iş parçacığında çağrılır.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class InkOverlay(private val webView: WebView) {
    private val parent = webView.parent as ViewGroup
    private val surface = SurfaceView(webView.context)
    private val renderer: CanvasFrontBufferedRenderer<Segment>

    // Süren dokunuşun noktaları (WebView pikseli): x, y, x, y, ...
    private var points = FloatArray(512)
    private var size = 0
    private var drawn = 0
    private var pointerId = -1
    private var downTime = 0L
    private var down = false
    private var stroke: InkStroke? = null
    private var hasInk = false // ön tamponda silinecek iz var mı

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> surface.post { fit() } }

    init {
        surface.setZOrderOnTop(true)
        surface.holder.setFormat(PixelFormat.TRANSLUCENT)
        parent.addView(surface, ViewGroup.LayoutParams(webView.width, webView.height))
        renderer = try {
            CanvasFrontBufferedRenderer(surface, object : CanvasFrontBufferedRenderer.Callback<Segment> {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }

                private fun draw(canvas: Canvas, s: Segment) {
                    paint.color = s.color
                    paint.strokeWidth = s.width
                    canvas.save()
                    canvas.clipRect(s.clip)
                    canvas.drawPath(s.path, paint)
                    canvas.restore()
                }

                override fun onDrawFrontBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, param: Segment) {
                    draw(canvas, param)
                }

                override fun onDrawMultiBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, params: Collection<Segment>) {
                    for (s in params) draw(canvas, s)
                }
            })
        } catch (e: Throwable) {
            parent.removeView(surface)
            throw e
        }
        surface.post { fit() }
        webView.addOnLayoutChangeListener(layoutListener)
        listen()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun listen() {
        // false: olay her zaman WebView'e de gider
        webView.setOnTouchListener { _, e -> onTouch(e); false }
    }

    private fun fit() {
        val lp = surface.layoutParams ?: return
        if (lp.width != webView.width || lp.height != webView.height) {
            lp.width = webView.width
            lp.height = webView.height
            surface.layoutParams = lp
        }
        surface.x = webView.x
        surface.y = webView.y
    }

    private fun add(x: Float, y: Float) {
        if (size + 2 > points.size) points = points.copyOf(points.size * 2)
        points[size++] = x
        points[size++] = y
    }

    private fun onTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = e.getPointerId(0)
                downTime = e.eventTime
                down = true
                // Önceki çizginin silme isteği henüz gelmediyse şimdi sil (ekranda takılı kalmasın)
                stroke = null
                erase()
                size = 0
                drawn = 0
                add(e.x, e.y)
                webView.requestUnbufferedDispatch(e) // hareketler ekran yenilemesini beklemeden gelsin
            }
            // Hemen ardından gelen ikinci parmak yakınlaştırmadır (web tarafındaki kuralla aynı)
            MotionEvent.ACTION_POINTER_DOWN -> if (down && e.eventTime - downTime < 180) abort()
            MotionEvent.ACTION_MOVE -> {
                if (!down) return
                val i = e.findPointerIndex(pointerId)
                if (i < 0) return
                for (h in 0 until e.historySize) add(e.getHistoricalX(i, h), e.getHistoricalY(i, h))
                add(e.getX(i), e.getY(i))
                flush()
            }
            MotionEvent.ACTION_UP -> down = false
            MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == pointerId) down = false
            MotionEvent.ACTION_CANCEL -> abort()
        }
    }

    private fun abort() {
        down = false
        stroke = null
        erase()
    }

    private fun erase() {
        if (!hasInk) return
        hasInk = false
        renderer.cancel()
    }

    /** Web tarafı bu dokunuşun bir kalem çizgisi olduğunu bildirdi: birikmiş noktalar da çizilir. */
    fun begin(s: InkStroke) {
        erase() // önceki çizgi artık web katmanında
        if (!down || size < 2 || webView.width == 0 || s.viewWidth <= 0f || s.viewHeight <= 0f) return
        stroke = s
        drawn = 0
        flush()
    }

    /** Çizgi web katmanında göründü (ya da iptal edildi): yerel izi sil. */
    fun end(id: Int) {
        if (stroke?.id != id) return // yeni çizgi başlamış
        stroke = null
        erase()
    }

    private fun flush() {
        val s = stroke ?: return
        if (!renderer.isValid()) return
        val density = webView.width / s.viewWidth
        if (drawn >= size) return
        val clip = RectF(s.clip.left * density, s.clip.top * density, s.clip.right * density, s.clip.bottom * density)
        val path = Path()
        // Önceki parçanın son noktasından devam et; ilk parçada nokta (kısacık çizgi) ile başla
        val from = if (drawn == 0) 0 else drawn - 2
        val first = correct(s, points[from] / density, points[from + 1] / density)
        path.moveTo(first[0] * density, first[1] * density)
        if (drawn == 0) path.lineTo(first[0] * density + 0.01f, first[1] * density)
        var k = from + 2
        while (k + 1 < size) {
            val p = correct(s, points[k] / density, points[k + 1] / density)
            path.lineTo(p[0] * density, p[1] * density)
            k += 2
        }
        drawn = size
        hasInk = true
        renderer.renderFrontBufferedLayer(Segment(path, s.color, s.width * density, clip))
    }

    /** src/core/pencal.js içindeki correct() ile aynı hesap (CSS pikseli). */
    private fun correct(s: InkStroke, x: Float, y: Float): FloatArray {
        val g = s.grid ?: return floatArrayOf(x, y)
        val fx = x / s.viewWidth
        val fy = y / s.viewHeight
        val i = if (fx < 0.5f) 0 else 1
        val j = if (fy < 0.5f) 0 else 1
        val u = ((fx - (0.1f + 0.4f * i)) / 0.4f).coerceIn(-0.25f, 1.25f)
        val v = ((fy - (0.1f + 0.4f * j)) / 0.4f).coerceIn(-0.25f, 1.25f)
        fun mix(k: Int): Float {
            fun q(c: Int, r: Int) = g[(r * 3 + c) * 2 + k]
            return (q(i, j) * (1 - u) + q(i + 1, j) * u) * (1 - v) + (q(i, j + 1) * (1 - u) + q(i + 1, j + 1) * u) * v
        }
        return floatArrayOf(x + mix(0), y + mix(1))
    }

    fun release() {
        webView.setOnTouchListener(null)
        webView.removeOnLayoutChangeListener(layoutListener)
        down = false
        stroke = null
        renderer.release(true)
        parent.removeView(surface)
    }
}
