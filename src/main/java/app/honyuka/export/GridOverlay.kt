package app.honyuka.export

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream

/**
 * A copy of a page with a numbered grid on top, for Claude: with it, the boxes it gives for
 * text the OCR missed land within a few pixels (without it they drift by a whole bubble).
 * Dashed magenta lines every [STEP] px; blue numbers = x of the line on their left,
 * orange numbers = y of the line above them.
 */
object GridOverlay {
    const val STEP = 100
    private const val LABEL_EVERY = 4
    private const val JPEG_QUALITY = 85

    fun render(pageBytes: ByteArray): ByteArray? {
        val decoded = BitmapFactory.decodeByteArray(pageBytes, 0, pageBytes.size) ?: return null
        val bitmap = decoded.copy(Bitmap.Config.ARGB_8888, true)
        if (bitmap != decoded) decoded.recycle()
        try {
            val canvas = Canvas(bitmap)
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            val line = Paint().apply {
                color = Color.MAGENTA
                strokeWidth = 1f
                style = Paint.Style.STROKE
                pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
            }
            var x = 0
            while (x < bitmap.width) {
                canvas.drawLine(x.toFloat(), 0f, x.toFloat(), h, line)
                x += STEP
            }
            var y = 0
            while (y < bitmap.height) {
                canvas.drawLine(0f, y.toFloat(), w, y.toFloat(), line)
                y += STEP
            }
            val size = 22f
            fun label(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                textSize = size
                typeface = Typeface.DEFAULT_BOLD
            }
            val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = size
                typeface = Typeface.DEFAULT_BOLD
                style = Paint.Style.STROKE
                strokeWidth = 4f
            }
            val blue = label(Color.rgb(0, 120, 255))
            val orange = label(Color.rgb(255, 96, 0))
            fun draw(text: String, px: Float, py: Float, paint: Paint) {
                canvas.drawText(text, px, py, outline)
                canvas.drawText(text, px, py, paint)
            }
            // x labels along a few rows, y labels along a few columns.
            for (row in STEP until bitmap.height step STEP * LABEL_EVERY) {
                for (col in STEP until bitmap.width step STEP) draw("$col", col + 3f, row + size + 2f, blue)
            }
            for (col in 0 until bitmap.width step STEP * LABEL_EVERY) {
                for (row in STEP until bitmap.height step STEP) {
                    // That corner already has an x label.
                    if (col > 0 && (row - STEP) % (STEP * LABEL_EVERY) == 0) continue
                    draw("$row", col + 3f, row + size + 2f, orange)
                }
            }
            return ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
