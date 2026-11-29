package app.offisea.office

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Sayfa üzerindeki bir not. Koordinatlar sayfanın pt birimindedir (sol üst köşe 0,0). */
sealed class Note(val id: String, val page: Int)

class InkNote(id: String, page: Int, val points: FloatArray, val color: Int, val colorText: String, val width: Float) : Note(id, page) {
    val path: Path by lazy { Path().also { buildPath(it, points, points.size) } }
}

class MarkNote(id: String, page: Int, val rect: RectF, val color: Int) : Note(id, page)

private fun buildPath(path: Path, p: FloatArray, size: Int) {
    path.rewind()
    if (size < 2) return
    path.moveTo(p[0], p[1])
    if (size == 2) path.lineTo(p[0] + 0.01f, p[1])
    var i = 2
    while (i + 1 < size) {
        path.lineTo(p[i], p[i + 1])
        i += 2
    }
}

enum class Tool { PEN, ERASER, HAND }

/**
 * Sayfaları alt alta gösterir; tek parmak / kalem seçili aracı kullanır, iki parmak kaydırır ve
 * yakınlaştırır. Bütün yöntemler ana (UI) iş parçacığında çağrılır.
 */
@SuppressLint("ViewConstructor")
class PdfPages(
    context: Context,
    private val doc: PdfDoc,
    startPage: Int,
    private val notes: MutableList<Note>,
    /** Metin ve imza gibi burada düzenlenmeyen notların sayfa başına saydam resmi. */
    private val overlays: Map<Int, Bitmap>,
    /** Kalem kayması düzeltmesi: yatay ve dikey tutuş için 9'ar nokta [x0, y0, ...] (CSS pikseli). */
    private val gridWide: FloatArray?,
    private val gridTall: FloatArray?,
    /** Bir CSS pikseli kaç ekran pikseli. */
    private val density: Float,
) : View(context) {
    /** Yeni çizgi eklendi. */
    var onAdded: (InkNote) -> Unit = {}
    var onRemoved: (List<String>) -> Unit = {}
    var onRestored: (List<String>) -> Unit = {}
    var onPage: (Int) -> Unit = {}
    var onUndoState: (Boolean) -> Unit = {}

    var tool = Tool.PEN
    var penColor = Color.parseColor("#111111")
    var penColorText = "#111111"
    var penWidth = 2.4f

    private class Step(val added: List<Note>, val removed: List<Note>)

    private val undoSteps = ArrayList<Step>()
    private var idCounter = 0
    private val idBase = "n" + java.lang.Long.toString(System.currentTimeMillis(), 36)

    // Yerleşim: yakınlaştırma 1 iken sayfa genişliği görünüm genişliğine eşittir
    private val gap = 10f * density
    private var tops = FloatArray(0)
    private var total = 0f
    private var zoom = 1f
    private var scrollPosX = 0f
    private var scrollPosY = 0f
    private var currentPage = startPage.coerceIn(0, doc.pageCount - 1)
    private var reportedPage = -1

    // Sayfa görüntüleri
    private val bitmaps = HashMap<Int, Bitmap>()
    private val pending = HashSet<Int>()
    private val failed = HashSet<Int>()
    @Volatile private var firstVisible = 0
    @Volatile private var lastVisible = 0
    private var closed = false

    // Dokunuş
    private enum class Mode { IDLE, DRAW, ERASE, PAN, PINCH, IGNORE }
    private var mode = Mode.IDLE
    private var pointerId = -1
    private var downTime = 0L
    private var strokePage = -1
    private var stroke = FloatArray(512)
    private var strokeSize = 0
    private val strokePath = Path()
    private val erased = ArrayList<Note>()
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpread = 0f
    private val fling = OverScroller(context)
    private var velocity: VelocityTracker? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val markPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) }
    private val dst = RectF()

    fun page(): Int = currentPage

    fun release() {
        closed = true
        fling.forceFinished(true)
        velocity?.recycle()
        velocity = null
        bitmaps.clear()
    }

    // ---- Yerleşim -------------------------------------------------------------------------------
    private fun pageHeight(i: Int): Float = width * doc.height(i) / doc.width(i)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w <= 0 || h <= 0) return
        val keep = currentPage
        tops = FloatArray(doc.pageCount)
        var y = gap
        for (i in 0 until doc.pageCount) {
            tops[i] = y
            y += pageHeight(i) + gap
        }
        total = y
        if (w != oldw) {
            zoom = 1f
            scrollPosX = 0f
            scrollPosY = tops[keep] - gap
        }
        clampScroll()
    }

    private fun clampScroll() {
        scrollPosX = scrollPosX.coerceIn(0f, maxOf(0f, width * zoom - width))
        scrollPosY = scrollPosY.coerceIn(0f, maxOf(0f, total * zoom - height))
    }

    /** İçerik koordinatı y'yi (yakınlaştırma 1) içeren ya da ona en yakın sayfa. */
    private fun pageAt(y: Float): Int {
        var lo = 0
        var hi = tops.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[mid] <= y) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun place(i: Int, out: RectF) {
        out.set(-scrollPosX, tops[i] * zoom - scrollPosY, width * zoom - scrollPosX, (tops[i] + pageHeight(i)) * zoom - scrollPosY)
    }

    /** 1 pt kaç ekran pikseli. */
    private fun scaleOf(page: Int): Float = width * zoom / doc.width(page)

    // ---- Çizim ----------------------------------------------------------------------------------
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(38, 38, 44))
        if (tops.isEmpty()) return
        val first = pageAt(scrollPosY / zoom)
        val last = pageAt((scrollPosY + height) / zoom)
        firstVisible = first
        lastVisible = last
        currentPage = pageAt((scrollPosY + height * 0.3f) / zoom)
        if (currentPage != reportedPage) {
            reportedPage = currentPage
            val shown = currentPage
            post { onPage(shown) }
        }
        for (i in first..last) {
            place(i, dst)
            val bitmap = bitmaps[i]
            if (bitmap != null) canvas.drawBitmap(bitmap, null, dst, bitmapPaint) else canvas.drawRect(dst, pagePaint)
            // Yakınlaştırma sürerken yeniden çizim istenmez
            if (mode != Mode.PINCH) request(i)
            val k = scaleOf(i)
            canvas.save()
            canvas.clipRect(dst)
            val overlay = overlays[i]
            if (overlay != null) canvas.drawBitmap(overlay, null, dst, bitmapPaint)
            canvas.translate(dst.left, dst.top)
            canvas.scale(k, k)
            for (note in notes) {
                if (note.page != i) continue
                when (note) {
                    is InkNote -> {
                        inkPaint.color = note.color
                        inkPaint.strokeWidth = note.width
                        canvas.drawPath(note.path, inkPaint)
                    }
                    is MarkNote -> {
                        markPaint.color = note.color
                        markPaint.alpha = 115
                        canvas.drawRect(note.rect, markPaint)
                    }
                }
            }
            if (mode == Mode.DRAW && strokePage == i) {
                inkPaint.color = penColor
                inkPaint.strokeWidth = penWidth
                canvas.drawPath(strokePath, inkPaint)
            }
            canvas.restore()
        }
    }

    private fun targetWidth(i: Int): Int {
        val aspect = doc.width(i) / doc.height(i)
        val limit = Math.sqrt((MAX_PIXELS * aspect).toDouble()).toFloat()
        return maxOf(1, minOf(width * zoom, limit).roundToInt())
    }

    private fun request(i: Int) {
        val wanted = targetWidth(i)
        val have = bitmaps[i]
        if (have != null && Math.abs(have.width - wanted) <= wanted * 0.15f) return
        if (closed || i in pending || i in failed || doc.worker.isShutdown) return
        pending.add(i)
        doc.worker.execute {
            var result: Bitmap? = null
            var error = false
            // Hızlı kaydırmada geride kalan sayfalar çizilmez
            if (i >= firstVisible && i <= lastVisible) {
                try {
                    result = doc.render(i, wanted)
                } catch (e: Throwable) {
                    error = true
                }
            }
            post {
                pending.remove(i)
                if (closed) return@post
                if (error) failed.add(i)
                val bitmap = result
                if (bitmap != null) {
                    bitmaps[i] = bitmap
                    trim()
                }
                invalidate()
            }
        }
    }

    /** Bellekte yalnızca görünen ve en yakın birkaç sayfa kalır. */
    private fun trim() {
        val keep = maxOf(KEEP_BITMAPS, lastVisible - firstVisible + 1)
        while (bitmaps.size > keep) {
            val far = bitmaps.keys.maxByOrNull { Math.abs(it - currentPage) } ?: return
            bitmaps.remove(far)
        }
    }

    // ---- Dokunuş --------------------------------------------------------------------------------
    /** src/core/pencal.js içindeki correct() ile aynı hesap; sonuç bu görünümün pikselidir. */
    private fun correct(x: Float, y: Float, mouse: Boolean): FloatArray {
        val box = parent as? View ?: return floatArrayOf(x, y)
        val grid = (if (box.width > box.height) gridWide else gridTall)
        if (grid == null || mouse) return floatArrayOf(x, y)
        // Kalibrasyon bütün uygulama alanına göre ölçüldü (araç çubuğu dahil)
        val fx = (x + left) / box.width
        val fy = (y + top) / box.height
        val i = if (fx < 0.5f) 0 else 1
        val j = if (fy < 0.5f) 0 else 1
        val u = ((fx - (0.1f + 0.4f * i)) / 0.4f).coerceIn(-0.25f, 1.25f)
        val v = ((fy - (0.1f + 0.4f * j)) / 0.4f).coerceIn(-0.25f, 1.25f)
        fun mix(k: Int): Float {
            fun q(c: Int, r: Int) = grid[(r * 3 + c) * 2 + k]
            return (q(i, j) * (1 - u) + q(i + 1, j) * u) * (1 - v) + (q(i, j + 1) * (1 - u) + q(i + 1, j + 1) * u) * v
        }
        return floatArrayOf(x + mix(0) * density, y + mix(1) * density)
    }

    private fun addPoint(x: Float, y: Float, mouse: Boolean) {
        val p = correct(x, y, mouse)
        place(strokePage, dst)
        val k = scaleOf(strokePage)
        val px = (((p[0] - dst.left) / k).coerceIn(0f, doc.width(strokePage)) * 10).roundToInt() / 10f
        val py = (((p[1] - dst.top) / k).coerceIn(0f, doc.height(strokePage)) * 10).roundToInt() / 10f
        if (strokeSize >= 2 && hypot(px - stroke[strokeSize - 2], py - stroke[strokeSize - 1]) < 0.35f) return
        if (strokeSize >= MAX_POINTS) return
        if (strokeSize + 2 > stroke.size) stroke = stroke.copyOf(stroke.size * 2)
        stroke[strokeSize++] = px
        stroke[strokeSize++] = py
        if (strokeSize == 2) {
            buildPath(strokePath, stroke, strokeSize)
        } else {
            strokePath.lineTo(px, py)
        }
    }

    private fun segmentDistance(x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val length = dx * dx + dy * dy
        val t = (((x - ax) * dx + (y - ay) * dy) / (if (length == 0f) 1f else length)).coerceIn(0f, 1f)
        return hypot(x - ax - t * dx, y - ay - t * dy)
    }

    private fun touches(note: Note, x: Float, y: Float, radius: Float): Boolean = when (note) {
        is MarkNote -> x >= note.rect.left - radius && x <= note.rect.right + radius &&
            y >= note.rect.top - radius && y <= note.rect.bottom + radius
        is InkNote -> {
            val q = note.points
            val reach = radius + note.width / 2
            if (q.size == 2) {
                hypot(x - q[0], y - q[1]) <= reach
            } else {
                var hit = false
                var i = 2
                while (!hit && i + 1 < q.size) {
                    hit = segmentDistance(x, y, q[i - 2], q[i - 1], q[i], q[i + 1]) <= reach
                    i += 2
                }
                hit
            }
        }
    }

    private fun eraseAt(sx: Float, sy: Float, mouse: Boolean) {
        val p = correct(sx, sy, mouse)
        val page = pageAt((p[1] + scrollPosY) / zoom)
        place(page, dst)
        if (!dst.contains(p[0], p[1])) return
        val k = scaleOf(page)
        val x = (p[0] - dst.left) / k
        val y = (p[1] - dst.top) / k
        val radius = 9f * density / k // ekranda 9 CSS pikseli
        val iterator = notes.iterator()
        while (iterator.hasNext()) {
            val note = iterator.next()
            if (note.page == page && touches(note, x, y, radius)) {
                erased.add(note)
                iterator.remove()
            }
        }
    }

    private fun push(step: Step) {
        undoSteps.add(step)
        if (undoSteps.size > 60) undoSteps.removeAt(0)
        onUndoState(true)
    }

    fun undo() {
        if (mode != Mode.IDLE) return
        val step = undoSteps.removeLastOrNull() ?: return
        if (step.added.isNotEmpty()) {
            notes.removeAll(step.added.toSet())
            onRemoved(step.added.map { it.id })
        }
        if (step.removed.isNotEmpty()) {
            notes.addAll(step.removed)
            onRestored(step.removed.map { it.id })
        }
        onUndoState(undoSteps.isNotEmpty())
        invalidate()
    }

    private fun finish() {
        if (mode == Mode.DRAW && strokeSize >= 2) {
            val note = InkNote("$idBase-${idCounter++}", strokePage, stroke.copyOf(strokeSize), penColor, penColorText, penWidth)
            notes.add(note)
            push(Step(listOf(note), emptyList()))
            onAdded(note)
        } else if (mode == Mode.ERASE && erased.isNotEmpty()) {
            val gone = ArrayList(erased)
            erased.clear()
            push(Step(emptyList(), gone))
            onRemoved(gone.map { it.id })
        }
        strokeSize = 0
        strokePath.rewind()
    }

    private fun abandon() {
        if (mode == Mode.ERASE && erased.isNotEmpty()) {
            notes.addAll(erased)
            erased.clear()
        }
        strokeSize = 0
        strokePath.rewind()
    }

    /** İki parmağın orta noktası ve aralığı; kaldırılmakta olan parmak sayılmaz. */
    private fun measurePinch(e: MotionEvent, skip: Int): FloatArray? {
        var a = -1
        var b = -1
        for (i in 0 until e.pointerCount) {
            if (i == skip) continue
            if (a < 0) {
                a = i
            } else {
                b = i
                break
            }
        }
        if (b < 0) return null
        return floatArrayOf((e.getX(a) + e.getX(b)) / 2, (e.getY(a) + e.getY(b)) / 2, hypot(e.getX(a) - e.getX(b), e.getY(a) - e.getY(b)))
    }

    private fun startPinch(e: MotionEvent, skip: Int) {
        val m = measurePinch(e, skip) ?: return
        mode = Mode.PINCH
        lastX = m[0]
        lastY = m[1]
        lastSpread = m[2]
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (tops.isEmpty()) return true
        val mouse = e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fling.forceFinished(true)
                requestUnbufferedDispatch(e)
                pointerId = e.getPointerId(0)
                downTime = e.eventTime
                strokeSize = 0
                erased.clear()
                lastX = e.x
                lastY = e.y
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                mode = when (tool) {
                    Tool.PEN -> {
                        val p = correct(e.x, e.y, mouse)
                        strokePage = pageAt((p[1] + scrollPosY) / zoom)
                        place(strokePage, dst)
                        if (dst.contains(p[0], p[1])) {
                            addPoint(e.x, e.y, mouse)
                            Mode.DRAW
                        } else {
                            Mode.PAN
                        }
                    }
                    Tool.ERASER -> Mode.ERASE
                    Tool.HAND -> Mode.PAN
                }
                if (mode == Mode.ERASE) eraseAt(e.x, e.y, mouse)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Hemen ardından gelen ikinci parmak yakınlaştırmadır; yazı sürerken değen el ayası yok sayılır
                val early = e.eventTime - downTime < 180
                if (mode == Mode.PAN || mode == Mode.PINCH || mode == Mode.IGNORE || early) {
                    abandon()
                    startPinch(e, -1)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (mode == Mode.PINCH) {
                    val m = measurePinch(e, -1)
                    if (m != null && lastSpread > 0f) {
                        val next = (zoom * m[2] / lastSpread).coerceIn(1f, 5f)
                        val cx = (lastX + scrollPosX) / zoom
                        val cy = (lastY + scrollPosY) / zoom
                        zoom = next
                        scrollPosX = cx * zoom - m[0]
                        scrollPosY = cy * zoom - m[1]
                        clampScroll()
                        lastX = m[0]
                        lastY = m[1]
                        lastSpread = m[2]
                    }
                } else {
                    val i = e.findPointerIndex(pointerId)
                    if (i < 0) return true
                    when (mode) {
                        Mode.DRAW -> {
                            for (h in 0 until e.historySize) addPoint(e.getHistoricalX(i, h), e.getHistoricalY(i, h), mouse)
                            addPoint(e.getX(i), e.getY(i), mouse)
                        }
                        Mode.ERASE -> {
                            for (h in 0 until e.historySize) eraseAt(e.getHistoricalX(i, h), e.getHistoricalY(i, h), mouse)
                            eraseAt(e.getX(i), e.getY(i), mouse)
                        }
                        Mode.PAN -> {
                            scrollPosX -= e.getX(i) - lastX
                            scrollPosY -= e.getY(i) - lastY
                            lastX = e.getX(i)
                            lastY = e.getY(i)
                            clampScroll()
                        }
                        else -> {}
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.PINCH) {
                    if (e.pointerCount > 2) startPinch(e, e.actionIndex) else mode = Mode.IGNORE
                } else if (e.getPointerId(e.actionIndex) == pointerId) {
                    finish()
                    mode = Mode.IGNORE
                }
            }
            MotionEvent.ACTION_UP -> {
                val tracker = velocity
                if (mode == Mode.PAN && tracker != null) {
                    tracker.computeCurrentVelocity(1000)
                    fling.fling(
                        scrollPosX.toInt(), scrollPosY.toInt(), -tracker.xVelocity.toInt(), -tracker.yVelocity.toInt(),
                        0, maxOf(0f, width * zoom - width).toInt(), 0, maxOf(0f, total * zoom - height).toInt(),
                    )
                }
                finish()
                mode = Mode.IDLE
            }
            MotionEvent.ACTION_CANCEL -> {
                abandon()
                mode = Mode.IDLE
            }
        }
        invalidate()
        return true
    }

    override fun computeScroll() {
        if (fling.computeScrollOffset()) {
            scrollPosX = fling.currX.toFloat()
            scrollPosY = fling.currY.toFloat()
            postInvalidateOnAnimation()
        }
    }

    private companion object {
        const val MAX_PIXELS = 4_000_000f
        const val KEEP_BITMAPS = 3
        const val MAX_POINTS = 20000 // web tarafı daha uzun çizgiyi keser
    }
}
