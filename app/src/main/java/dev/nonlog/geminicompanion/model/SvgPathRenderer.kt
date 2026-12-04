package dev.nonlog.geminicompanion.model

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.TypedValue
import kotlin.math.roundToInt

interface SvgPathSink {
    fun moveTo(x: Float, y: Float)
    fun lineTo(x: Float, y: Float)
    fun quadTo(x1: Float, y1: Float, x2: Float, y2: Float)
    fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float)
    fun close()
}

/**
 * Lightweight, zero-dependency renderer for Google Material Symbols / Lumi `0 0 960 960` SVG paths.
 * Ensures 1:1 identical vector geometry across Desktop Userscript, Android Bottom Sheets, and
 * Android Jetpack Compose SideNav (`PainterIcon`), with zero duplicate APK drawable collisions.
 */
object SvgPathRenderer {
    private const val VIEWPORT = 960f
    private val TOKEN_REGEX = Regex("""[MmLlHhVvCcSsQqTtZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")

    fun emitPath(pathData: String, sink: SvgPathSink) {
        val tokens = TOKEN_REGEX.findAll(pathData).map { it.value }.toList()
        var i = 0
        var cmd = ' '
        var prevCmd = ' '
        var cx = 0f
        var cy = 0f
        var subX = 0f
        var subY = 0f
        var lastCtrlX = 0f
        var lastCtrlY = 0f
        var firstCmd = true

        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.length == 1 && tok[0].isLetter()) {
                cmd = tok[0]
                i++
                if (cmd == 'Z' || cmd == 'z') {
                    sink.close()
                    cx = subX
                    cy = subY
                    prevCmd = cmd
                }
                continue
            }

            when (cmd) {
                'M' -> {
                    cx = tokens[i].toFloat()
                    cy = tokens[i + 1].toFloat()
                    i += 2
                    subX = cx
                    subY = cy
                    sink.moveTo(cx, cy)
                    prevCmd = 'M'
                    cmd = 'L'
                    firstCmd = false
                }
                'm' -> {
                    val dx = tokens[i].toFloat()
                    val dy = tokens[i + 1].toFloat()
                    i += 2
                    if (firstCmd) {
                        cx = dx
                        cy = dy
                    } else {
                        cx += dx
                        cy += dy
                    }
                    subX = cx
                    subY = cy
                    sink.moveTo(cx, cy)
                    prevCmd = 'm'
                    cmd = 'l'
                    firstCmd = false
                }
                'L' -> {
                    cx = tokens[i].toFloat()
                    cy = tokens[i + 1].toFloat()
                    i += 2
                    sink.lineTo(cx, cy)
                    prevCmd = 'L'
                }
                'l' -> {
                    cx += tokens[i].toFloat()
                    cy += tokens[i + 1].toFloat()
                    i += 2
                    sink.lineTo(cx, cy)
                    prevCmd = 'l'
                }
                'H' -> {
                    cx = tokens[i].toFloat()
                    i += 1
                    sink.lineTo(cx, cy)
                    prevCmd = 'H'
                }
                'h' -> {
                    cx += tokens[i].toFloat()
                    i += 1
                    sink.lineTo(cx, cy)
                    prevCmd = 'h'
                }
                'V' -> {
                    cy = tokens[i].toFloat()
                    i += 1
                    sink.lineTo(cx, cy)
                    prevCmd = 'V'
                }
                'v' -> {
                    cy += tokens[i].toFloat()
                    i += 1
                    sink.lineTo(cx, cy)
                    prevCmd = 'v'
                }
                'Q' -> {
                    val x1 = tokens[i].toFloat()
                    val y1 = tokens[i + 1].toFloat()
                    val x = tokens[i + 2].toFloat()
                    val y = tokens[i + 3].toFloat()
                    i += 4
                    sink.quadTo(x1, y1, x, y)
                    lastCtrlX = x1
                    lastCtrlY = y1
                    cx = x
                    cy = y
                    prevCmd = 'Q'
                }
                'q' -> {
                    val x1 = cx + tokens[i].toFloat()
                    val y1 = cy + tokens[i + 1].toFloat()
                    val x = cx + tokens[i + 2].toFloat()
                    val y = cy + tokens[i + 3].toFloat()
                    i += 4
                    sink.quadTo(x1, y1, x, y)
                    lastCtrlX = x1
                    lastCtrlY = y1
                    cx = x
                    cy = y
                    prevCmd = 'q'
                }
                'T' -> {
                    val x1 = if (prevCmd in "QqTt") 2f * cx - lastCtrlX else cx
                    val y1 = if (prevCmd in "QqTt") 2f * cy - lastCtrlY else cy
                    val x = tokens[i].toFloat()
                    val y = tokens[i + 1].toFloat()
                    i += 2
                    sink.quadTo(x1, y1, x, y)
                    lastCtrlX = x1
                    lastCtrlY = y1
                    cx = x
                    cy = y
                    prevCmd = 'T'
                }
                't' -> {
                    val x1 = if (prevCmd in "QqTt") 2f * cx - lastCtrlX else cx
                    val y1 = if (prevCmd in "QqTt") 2f * cy - lastCtrlY else cy
                    val x = cx + tokens[i].toFloat()
                    val y = cy + tokens[i + 1].toFloat()
                    i += 2
                    sink.quadTo(x1, y1, x, y)
                    lastCtrlX = x1
                    lastCtrlY = y1
                    cx = x
                    cy = y
                    prevCmd = 't'
                }
                'C' -> {
                    val x1 = tokens[i].toFloat()
                    val y1 = tokens[i + 1].toFloat()
                    val x2 = tokens[i + 2].toFloat()
                    val y2 = tokens[i + 3].toFloat()
                    val x = tokens[i + 4].toFloat()
                    val y = tokens[i + 5].toFloat()
                    i += 6
                    sink.cubicTo(x1, y1, x2, y2, x, y)
                    lastCtrlX = x2
                    lastCtrlY = y2
                    cx = x
                    cy = y
                    prevCmd = 'C'
                }
                'c' -> {
                    val x1 = cx + tokens[i].toFloat()
                    val y1 = cy + tokens[i + 1].toFloat()
                    val x2 = cx + tokens[i + 2].toFloat()
                    val y2 = cy + tokens[i + 3].toFloat()
                    val x = cx + tokens[i + 4].toFloat()
                    val y = cy + tokens[i + 5].toFloat()
                    i += 6
                    sink.cubicTo(x1, y1, x2, y2, x, y)
                    lastCtrlX = x2
                    lastCtrlY = y2
                    cx = x
                    cy = y
                    prevCmd = 'c'
                }
                'S' -> {
                    val x1 = if (prevCmd in "CcSs") 2f * cx - lastCtrlX else cx
                    val y1 = if (prevCmd in "CcSs") 2f * cy - lastCtrlY else cy
                    val x2 = tokens[i].toFloat()
                    val y2 = tokens[i + 1].toFloat()
                    val x = tokens[i + 2].toFloat()
                    val y = tokens[i + 3].toFloat()
                    i += 4
                    sink.cubicTo(x1, y1, x2, y2, x, y)
                    lastCtrlX = x2
                    lastCtrlY = y2
                    cx = x
                    cy = y
                    prevCmd = 'S'
                }
                's' -> {
                    val x1 = if (prevCmd in "CcSs") 2f * cx - lastCtrlX else cx
                    val y1 = if (prevCmd in "CcSs") 2f * cy - lastCtrlY else cy
                    val x2 = cx + tokens[i].toFloat()
                    val y2 = cy + tokens[i + 1].toFloat()
                    val x = cx + tokens[i + 2].toFloat()
                    val y = cy + tokens[i + 3].toFloat()
                    i += 4
                    sink.cubicTo(x1, y1, x2, y2, x, y)
                    lastCtrlX = x2
                    lastCtrlY = y2
                    cx = x
                    cy = y
                    prevCmd = 's'
                }
                else -> {
                    i++
                }
            }
            firstCmd = false
        }
    }

    fun buildUnscaledAndroidPath(paths: List<String>): Path {
        val androidPath = Path().apply {
            fillType = Path.FillType.WINDING
        }
        val sink = object : SvgPathSink {
            override fun moveTo(x: Float, y: Float) = androidPath.moveTo(x, y)
            override fun lineTo(x: Float, y: Float) = androidPath.lineTo(x, y)
            override fun quadTo(x1: Float, y1: Float, x2: Float, y2: Float) = androidPath.quadTo(x1, y1, x2, y2)
            override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
                androidPath.cubicTo(x1, y1, x2, y2, x3, y3)
            override fun close() = androidPath.close()
        }
        for (d in paths) {
            emitPath(d, sink)
        }
        return androidPath
    }

    fun renderMaskBitmap(paths: List<String>, sizePx: Int): Bitmap {
        val px = sizePx.coerceIn(24, 256)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val rawPath = buildUnscaledAndroidPath(paths)
        val matrix = Matrix().apply {
            val scale = px.toFloat() / VIEWPORT
            setScale(scale, scale)
        }
        rawPath.transform(matrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
            isSubpixelText = true
        }
        canvas.drawPath(rawPath, paint)
        return bmp
    }

    fun createDrawable(context: Context, paths: List<String>, sizeDp: Float = 24f): Drawable {
        val intrinsicPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            sizeDp,
            context.resources.displayMetrics,
        ).roundToInt().coerceAtLeast(16)
        val basePath = buildUnscaledAndroidPath(paths)
        return VectorPathDrawable(basePath, intrinsicPx)
    }

    private class VectorPathDrawable(
        private val unscaledPath: Path,
        private val intrinsicPx: Int,
    ) : Drawable() {
        private val scaledPath = Path()
        private val scaleMatrix = Matrix()
        private var lastW = -1
        private var lastH = -1
        private var tintFilter: ColorFilter? = null
        private var explicitFilter: ColorFilter? = null

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        override fun getIntrinsicWidth(): Int = intrinsicPx
        override fun getIntrinsicHeight(): Int = intrinsicPx

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            lastW = -1
            lastH = -1
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                val side = minOf(w, h).toFloat()
                val dx = b.left + (w - side) / 2f
                val dy = b.top + (h - side) / 2f
                scaleMatrix.reset()
                scaleMatrix.setScale(side / VIEWPORT, side / VIEWPORT)
                scaleMatrix.postTranslate(dx, dy)
                unscaledPath.transform(scaleMatrix, scaledPath)
            }
            paint.colorFilter = explicitFilter ?: tintFilter
            canvas.drawPath(scaledPath, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha.coerceIn(0, 255)
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            explicitFilter = colorFilter
            invalidateSelf()
        }

        override fun setTint(tintColor: Int) {
            tintFilter = PorterDuffColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
            invalidateSelf()
        }

        override fun setTintList(tint: ColorStateList?) {
            tintFilter = tint?.let { PorterDuffColorFilter(it.defaultColor, PorterDuff.Mode.SRC_IN) }
            invalidateSelf()
        }

        override fun mutate(): Drawable {
            return VectorPathDrawable(Path(unscaledPath), intrinsicPx).also { copy ->
                copy.paint.alpha = paint.alpha
                copy.tintFilter = tintFilter
                copy.explicitFilter = explicitFilter
            }
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
