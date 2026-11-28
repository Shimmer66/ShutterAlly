package dev.aicamera.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import androidx.exifinterface.media.ExifInterface
import dev.aicamera.core.PhotoColorKernel
import dev.aicamera.core.PhotoEdit
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** One decoded source + at most one geometric output; grading uses a bounded row buffer. */
object PhotoImagePipeline {
    fun decode(source: File, maxEdge: Int? = null): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = true
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        decoder.setOnPartialImageListener { false }
        require(info.size.width.toLong() * info.size.height <= 40_000_000) { "Photo too large" }
        if (maxEdge != null && maxOf(info.size.width, info.size.height) > maxEdge) {
            val scale = maxEdge.toDouble() / maxOf(info.size.width, info.size.height)
            decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                (info.size.height * scale).roundToInt().coerceAtLeast(1))
        }
    }
    fun render(source: File, edit: PhotoEdit, maxEdge: Int? = null): Bitmap {
        var bitmap = decode(source, maxEdge)
        try {
            if (!edit.crop.full || edit.quarterTurns != 0) {
                val left = (bitmap.width * edit.crop.left).roundToInt().coerceIn(0, bitmap.width - 1)
                val top = (bitmap.height * edit.crop.top).roundToInt().coerceIn(0, bitmap.height - 1)
                val right = (bitmap.width * edit.crop.right).roundToInt().coerceIn(left + 1, bitmap.width)
                val bottom = (bitmap.height * edit.crop.bottom).roundToInt().coerceIn(top + 1, bitmap.height)
                val transformed = Bitmap.createBitmap(bitmap, left, top, right-left, bottom-top,
                    Matrix().apply { postRotate(edit.quarterTurns * 90f) }, true)
                if (transformed !== bitmap) { bitmap.recycle(); bitmap = transformed }
            }
            val hasOverlays = edit.styleId != "none" || edit.stickers.isNotEmpty() || edit.texts.isNotEmpty()
            if ((!edit.color.neutral || hasOverlays) && !bitmap.isMutable) {
                val writable = checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true))
                bitmap.recycle(); bitmap = writable
            }
            if (!edit.color.neutral) {
                val rows = minOf(64, bitmap.height)
                val pixels = IntArray(bitmap.width * rows)
                val kernel = PhotoColorKernel(edit.color)
                var y = 0
                while (y < bitmap.height) {
                    val height = minOf(rows, bitmap.height-y)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, height)
                    kernel.apply(pixels, 0, bitmap.width * height)
                    bitmap.setPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, height)
                    y += height
                }
            }
            if (hasOverlays) drawOverlays(bitmap, edit, source.lastModified())
            return bitmap
        } catch (error: Throwable) { bitmap.recycle(); throw error }
    }

    private fun drawOverlays(bitmap: Bitmap, edit: PhotoEdit, timestampMs: Long) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width.toFloat(); val height = bitmap.height.toFloat()
        val minEdge = minOf(width, height)
        when (edit.styleId) {
            "film" -> {
                val band = minEdge * .045f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xcc08090b.toInt(); style = Paint.Style.FILL }
                canvas.drawRect(0f, 0f, width, band, paint)
                canvas.drawRect(0f, height - band, width, height, paint)
                paint.color = Color.WHITE; paint.textSize = minEdge * .035f; paint.typeface = Typeface.DEFAULT_BOLD
                canvas.drawText("AI CAMERA  ·  FILM", minEdge * .035f, height - band * .35f, paint)
            }
            "date" -> {
                val band = minEdge * .13f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xb8000000.toInt(); style = Paint.Style.FILL }
                canvas.drawRect(0f, height - band, width, height, paint)
                paint.color = Color.WHITE; paint.textSize = minEdge * .045f; paint.typeface = Typeface.DEFAULT_BOLD
                canvas.drawText(SimpleDateFormat("yyyy.MM.dd", Locale.getDefault()).format(Date(timestampMs)), minEdge * .04f,
                    height - band * .52f, paint)
                paint.textSize = minEdge * .025f; paint.typeface = Typeface.DEFAULT
                canvas.drawText("AI CAMERA", minEdge * .04f, height - band * .18f, paint)
            }
            "postcard" -> {
                val border = minEdge * .035f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = border }
                canvas.drawRect(border / 2f, border / 2f, width - border / 2f, height - border / 2f, paint)
                paint.style = Paint.Style.FILL; paint.color = 0xccffffff.toInt(); paint.textSize = minEdge * .035f
                paint.typeface = Typeface.DEFAULT_BOLD; paint.textAlign = Paint.Align.RIGHT
                canvas.drawText("KEEP THIS MOMENT", width - border * 1.5f, height - border * 1.35f, paint)
                paint.textAlign = Paint.Align.LEFT
            }
        }
        if (edit.stickers.isEmpty() && edit.texts.isEmpty()) return
        val stickerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setShadowLayer(minEdge * .012f, 0f, minEdge * .006f, 0xcc000000.toInt())
        }
        for (sticker in edit.stickers) {
            val glyph = when (sticker.id) { "heart" -> "♥"; "sparkle" -> "✦"; "smile" -> "☺"; "flower" -> "✿"; else -> "•" }
            val x = (sticker.x * width).toFloat(); val y = (sticker.y * height).toFloat()
            stickerPaint.textSize = (minEdge * .12f * sticker.scale.toFloat()).coerceIn(minEdge * .05f, minEdge * .35f)
            canvas.save(); canvas.rotate(sticker.rotation.toFloat(), x, y)
            canvas.drawText(glyph, x, y - (stickerPaint.ascent() + stickerPaint.descent()) / 2f, stickerPaint)
            canvas.restore()
        }
        for (text in edit.texts) {
            val x = (text.x * width).toFloat(); val y = (text.y * height).toFloat()
            stickerPaint.clearShadowLayer()
            stickerPaint.color = text.color
            stickerPaint.textSize = (minEdge * .045f * text.scale.toFloat()).coerceIn(minEdge * .025f, minEdge * .16f)
            stickerPaint.typeface = Typeface.DEFAULT_BOLD
            canvas.save(); canvas.rotate(text.rotation.toFloat(), x, y)
            canvas.drawText(text.text, x, y - (stickerPaint.ascent() + stickerPaint.descent()) / 2f, stickerPaint)
            canvas.restore()
        }
    }
    fun write(source: File, destination: File, edit: PhotoEdit) {
        if (edit.original) {
            FileOutputStream(destination).use { out -> source.inputStream().use { it.copyTo(out, 64 * 1024) }; out.fd.sync() }
            return
        }
        val bitmap = render(source, edit)
        try {
            FileOutputStream(destination).use { out -> check(bitmap.compress(Bitmap.CompressFormat.JPEG, edit.jpegQuality, out)); out.fd.sync() }
            val from = ExifInterface(source)
            val to = ExifInterface(destination)
            for (tag in arrayOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)) {
                from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
            }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, bitmap.width.toString())
            to.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, bitmap.height.toString())
            to.saveAttributes()
            FileOutputStream(destination, true).use { it.fd.sync() }
        } finally { bitmap.recycle() }
    }
}
