package app.offisea.office

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Önbellek klasöründeki geçici PDF kopyası. PdfRenderer iş parçacığı güvenli olmadığından bütün
 * çağrılar tek bir arka plan iş parçacığından (worker) yapılır. Kapatılınca dosya silinir.
 */
class PdfDoc(private val file: File) {
    val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private var descriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    /** Sayfa boyutları (pt): [g0, y0, g1, y1, ...] */
    var sizes = IntArray(0)
        private set
    val pageCount: Int get() = sizes.size / 2

    fun width(page: Int): Float = sizes[page * 2].toFloat()
    fun height(page: Int): Float = sizes[page * 2 + 1].toFloat()

    /** worker üzerinde çağrılır; açılamayan (parolalı, bozuk) dosyada hata fırlatır. */
    fun load() {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        descriptor = fd
        val r = PdfRenderer(fd)
        renderer = r
        require(r.pageCount > 0) { "Boş PDF" }
        val out = IntArray(r.pageCount * 2)
        for (i in 0 until r.pageCount) {
            val page = r.openPage(i)
            out[i * 2] = maxOf(1, page.width)
            out[i * 2 + 1] = maxOf(1, page.height)
            page.close()
        }
        sizes = out
    }

    /** worker üzerinde çağrılır. */
    fun render(index: Int, widthPx: Int): Bitmap? {
        val r = renderer ?: return null
        val heightPx = maxOf(1, (widthPx * height(index) / width(index)).toInt())
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val page = r.openPage(index)
        try {
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            page.close()
        }
        return bitmap
    }

    fun close() {
        if (worker.isShutdown) return
        worker.execute {
            try {
                renderer?.close()
                descriptor?.close()
            } catch (e: Exception) {
                // zaten kapalı
            }
            renderer = null
            file.delete()
        }
        worker.shutdown()
    }
}
