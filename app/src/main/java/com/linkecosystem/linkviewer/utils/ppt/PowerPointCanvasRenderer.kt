package com.linkecosystem.linkviewer.utils.ppt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Renders [SlideData] onto an Android [Canvas] at any target resolution,
 * with image LRU caching, preset/custom geometry, gradients, tables, groups,
 * and rich text layout.
 */
internal class PowerPointCanvasRenderer(
    private val presentation: ParsedPresentation
) : AutoCloseable {

    private val imageCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun renderSlideToBitmap(slideIndex: Int, targetWidth: Int, targetHeight: Int): Bitmap? {
        val slide = presentation.slides.getOrNull(slideIndex) ?: return null
        if (targetWidth <= 0 || targetHeight <= 0) return null

        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        renderSlide(canvas, slide, targetWidth.toFloat(), targetHeight.toFloat())
        return bitmap
    }

    fun renderSlide(canvas: Canvas, slide: SlideData, targetWidth: Float, targetHeight: Float) {
        canvas.drawColor(Color.WHITE)

        val sx = targetWidth / presentation.slideWidthPt.coerceAtLeast(1f)
        val sy = targetHeight / presentation.slideHeightPt.coerceAtLeast(1f)

        canvas.save()
        canvas.scale(sx, sy)

        val slideRect = RectF(0f, 0f, presentation.slideWidthPt, presentation.slideHeightPt)
        slide.background?.let { drawFill(canvas, slideRect, null, it) }

        for (elem in slide.elements) {
            drawElement(canvas, elem)
        }

        canvas.restore()
    }

    fun exportToPdf(targetPdfPath: String): Boolean {
        return try {
            val pdfDoc = PdfDocument()
            val w = presentation.slideWidthPt.roundToInt().coerceAtLeast(1)
            val h = presentation.slideHeightPt.roundToInt().coerceAtLeast(1)
            for (i in presentation.slides.indices) {
                val pageInfo = PdfDocument.PageInfo.Builder(w, h, i + 1).create()
                val page = pdfDoc.startPage(pageInfo)
                renderSlide(page.canvas, presentation.slides[i], w.toFloat(), h.toFloat())
                pdfDoc.finishPage(page)
            }
            val outFile = File(targetPdfPath)
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
            pdfDoc.close()
            outFile.exists() && outFile.length() > 0L
        } catch (_: Throwable) {
            false
        }
    }

    private fun drawElement(canvas: Canvas, elem: SlideElement) {
        val b = elem.bounds
        canvas.save()

        val cx = b.centerX()
        val cy = b.centerY()
        if (elem.rotationDeg != 0f) {
            canvas.rotate(elem.rotationDeg, cx, cy)
        }
        if (elem.flipH || elem.flipV) {
            canvas.scale(if (elem.flipH) -1f else 1f, if (elem.flipV) -1f else 1f, cx, cy)
        }

        when (elem) {
            is SlideElement.ShapeElement -> drawShape(canvas, elem)
            is SlideElement.ImageElement -> drawImage(canvas, elem)
            is SlideElement.TableElement -> drawTable(canvas, elem)
            is SlideElement.GroupElement -> drawGroup(canvas, elem)
        }

        canvas.restore()
    }

    private fun drawGroup(canvas: Canvas, group: SlideElement.GroupElement) {
        val cb = group.childBounds
        val b = group.bounds
        val cw = cb.width().takeIf { it > 0f } ?: 1f
        val ch = cb.height().takeIf { it > 0f } ?: 1f

        canvas.save()
        canvas.translate(b.left, b.top)
        canvas.scale(b.width() / cw, b.height() / ch)
        canvas.translate(-cb.left, -cb.top)
        for (child in group.children) {
            drawElement(canvas, child)
        }
        canvas.restore()
    }

    private fun drawShape(canvas: Canvas, shape: SlideElement.ShapeElement) {
        val b = shape.bounds

        if (isLineShape(shape.shapeType) && shape.customPaths == null) {
            shape.stroke?.let { stroke ->
                val paint = createStrokePaint(stroke)
                canvas.drawLine(b.left, b.top, b.right, b.bottom, paint)
                drawLineArrows(canvas, b.left, b.top, b.right, b.bottom, stroke)
            }
            return
        }

        val path = buildShapePath(shape)

        shape.fill?.let { fill ->
            drawFill(canvas, b, path, fill)
        }

        shape.stroke?.let { stroke ->
            val paint = createStrokePaint(stroke)
            canvas.drawPath(path, paint)
        }

        shape.textBody?.let { textBody ->
            if (textBody.paragraphs.any { it.runs.isNotEmpty() }) {
                // Undo flip for text so text remains readable if shape was flipped
                canvas.save()
                if (shape.flipH || shape.flipV) {
                    canvas.scale(if (shape.flipH) -1f else 1f, if (shape.flipV) -1f else 1f, b.centerX(), b.centerY())
                }
                drawTextBody(canvas, b, textBody)
                canvas.restore()
            }
        }
    }

    private fun drawImage(canvas: Canvas, img: SlideElement.ImageElement) {
        val bitmap = loadImageBitmap(img.imageKey) ?: return
        val b = img.bounds

        val src = if (img.srcRect != null) {
            Rect(
                (img.srcRect.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1),
                (img.srcRect.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1),
                (img.srcRect.right * bitmap.width).roundToInt().coerceIn(1, bitmap.width),
                (img.srcRect.bottom * bitmap.height).roundToInt().coerceIn(1, bitmap.height)
            )
        } else {
            Rect(0, 0, bitmap.width, bitmap.height)
        }

        val clipPath = img.clipShape?.let { shape ->
            buildPresetPath(shape, b, emptyMap())
        }

        canvas.save()
        if (clipPath != null) canvas.clipPath(clipPath)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(bitmap, src, b, paint)
        canvas.restore()

        img.stroke?.let { stroke ->
            val sPaint = createStrokePaint(stroke)
            if (clipPath != null) canvas.drawPath(clipPath, sPaint)
            else canvas.drawRect(b, sPaint)
        }
    }

    private fun drawTable(canvas: Canvas, table: SlideElement.TableElement) {
        if (table.rows.isEmpty() || table.colWidthsPt.isEmpty()) return

        val colCount = table.colWidthsPt.size
        val rowCount = table.rows.size

        // Compute column X offsets
        val colX = FloatArray(colCount + 1)
        colX[0] = table.bounds.left
        for (c in 0 until colCount) {
            colX[c + 1] = colX[c] + table.colWidthsPt[c]
        }

        // Compute row Y offsets
        val totalDefinedH = table.rows.sumOf { it.heightPt.toDouble() }.toFloat().coerceAtLeast(1f)
        val rowScale = if (table.bounds.height() > totalDefinedH) table.bounds.height() / totalDefinedH else 1f
        val rowY = FloatArray(rowCount + 1)
        rowY[0] = table.bounds.top
        for (r in 0 until rowCount) {
            rowY[r + 1] = rowY[r] + table.rows[r].heightPt * rowScale
        }

        for (r in 0 until rowCount) {
            val row = table.rows[r]
            for (c in 0 until min(colCount, row.cells.size)) {
                val cell = row.cells[c]
                if (cell.hMerge || cell.vMerge) continue

                val endCol = (c + cell.colSpan).coerceAtMost(colCount)
                val endRow = (r + cell.rowSpan).coerceAtMost(rowCount)
                val cellRect = RectF(colX[c], rowY[r], colX[endCol], rowY[endRow])

                cell.fill?.let { drawFill(canvas, cellRect, null, it) }

                cell.textBody?.let { tb ->
                    val adjusted = tb.copy(anchor = cell.vAnchor)
                    drawTextBody(canvas, cellRect, adjusted)
                }

                cell.borderLeft?.let {
                    canvas.drawLine(cellRect.left, cellRect.top, cellRect.left, cellRect.bottom, createStrokePaint(it))
                }
                cell.borderRight?.let {
                    canvas.drawLine(cellRect.right, cellRect.top, cellRect.right, cellRect.bottom, createStrokePaint(it))
                }
                cell.borderTop?.let {
                    canvas.drawLine(cellRect.left, cellRect.top, cellRect.right, cellRect.top, createStrokePaint(it))
                }
                cell.borderBottom?.let {
                    canvas.drawLine(cellRect.left, cellRect.bottom, cellRect.right, cellRect.bottom, createStrokePaint(it))
                }
            }
        }
    }

    private fun drawFill(canvas: Canvas, bounds: RectF, path: Path?, fill: SlideFill) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        when (fill) {
            is SlideFill.Solid -> {
                paint.color = fill.color
                if (path != null) canvas.drawPath(path, paint) else canvas.drawRect(bounds, paint)
            }
            is SlideFill.LinearGradient -> {
                val rad = Math.toRadians(fill.angleDeg.toDouble())
                val dx = cos(rad).toFloat()
                val dy = sin(rad).toFloat()
                val cx = bounds.centerX()
                val cy = bounds.centerY()
                val halfLen = (bounds.width() * kotlin.math.abs(dx) + bounds.height() * kotlin.math.abs(dy)) / 2f
                paint.shader = LinearGradient(
                    cx - dx * halfLen, cy - dy * halfLen,
                    cx + dx * halfLen, cy + dy * halfLen,
                    fill.colors, fill.positions, Shader.TileMode.CLAMP
                )
                if (path != null) canvas.drawPath(path, paint) else canvas.drawRect(bounds, paint)
            }
            is SlideFill.RadialGradient -> {
                val r = maxOf(bounds.width(), bounds.height()) / 2f
                if (r > 0f) {
                    paint.shader = RadialGradient(
                        bounds.centerX(), bounds.centerY(), r,
                        fill.colors, fill.positions, Shader.TileMode.CLAMP
                    )
                    if (path != null) canvas.drawPath(path, paint) else canvas.drawRect(bounds, paint)
                }
            }
            is SlideFill.Image -> {
                val bmp = loadImageBitmap(fill.imageKey) ?: return
                canvas.save()
                if (path != null) canvas.clipPath(path) else canvas.clipRect(bounds)
                val src = if (fill.srcRect != null) {
                    Rect(
                        (fill.srcRect.left * bmp.width).roundToInt().coerceIn(0, bmp.width - 1),
                        (fill.srcRect.top * bmp.height).roundToInt().coerceIn(0, bmp.height - 1),
                        (fill.srcRect.right * bmp.width).roundToInt().coerceIn(1, bmp.width),
                        (fill.srcRect.bottom * bmp.height).roundToInt().coerceIn(1, bmp.height)
                    )
                } else Rect(0, 0, bmp.width, bmp.height)
                canvas.drawBitmap(bmp, src, bounds, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                canvas.restore()
            }
        }
    }

    private fun drawTextBody(canvas: Canvas, bounds: RectF, textBody: TextBody) {
        val contentLeft = bounds.left + textBody.leftInsetPt
        val contentTop = bounds.top + textBody.topInsetPt
        val contentWidth = (bounds.width() - textBody.leftInsetPt - textBody.rightInsetPt).coerceAtLeast(8f)
        val contentHeight = (bounds.height() - textBody.topInsetPt - textBody.bottomInsetPt).coerceAtLeast(8f)

        val scale = textBody.fontScale
        val ssb = buildSpannable(textBody, scale)
        if (ssb.isEmpty()) return

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = 18f * scale
            color = Color.BLACK
        }

        val layoutWidth = contentWidth.roundToInt().coerceAtLeast(1)
        var layout = buildStaticLayout(ssb, textPaint, layoutWidth)

        // Gentle auto-shrink if text overflows a bounded text box significantly
        if (layout.height > contentHeight * 1.05f && contentHeight > 20f) {
            val shrink = (contentHeight / layout.height.toFloat()).coerceIn(0.55f, 1f)
            val shrunkSsb = buildSpannable(textBody, scale * shrink)
            layout = buildStaticLayout(shrunkSsb, textPaint, layoutWidth)
        }

        val dy = when (textBody.anchor) {
            TextAnchor.TOP -> 0f
            TextAnchor.MIDDLE -> ((contentHeight - layout.height) / 2f).coerceAtLeast(0f)
            TextAnchor.BOTTOM -> (contentHeight - layout.height).coerceAtLeast(0f)
        }

        canvas.save()
        canvas.clipRect(bounds)
        canvas.translate(contentLeft, contentTop + dy)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildSpannable(textBody: TextBody, fontScale: Float): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        val nonEmptyIndices = textBody.paragraphs.indices.filter { idx ->
            val p = textBody.paragraphs[idx]
            p.runs.any { it.text.isNotEmpty() } || idx < textBody.paragraphs.lastIndex
        }

        for ((posInList, idx) in nonEmptyIndices.withIndex()) {
            val para = textBody.paragraphs[idx]
            val pStart = ssb.length

            // Bullet prefix
            if (!para.bulletText.isNullOrEmpty() && para.runs.any { it.text.isNotBlank() }) {
                val firstRun = para.runs.firstOrNull()
                val bulletStart = ssb.length
                ssb.append(para.bulletText).append("  ")
                val bulletEnd = ssb.length
                val bSize = ((firstRun?.fontSizePt ?: 16f) * fontScale).roundToInt().coerceAtLeast(4)
                ssb.setSpan(AbsoluteSizeSpan(bSize, false), bulletStart, bulletEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val bColor = para.bulletColor ?: firstRun?.color ?: Color.BLACK
                ssb.setSpan(ForegroundColorSpan(bColor), bulletStart, bulletEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            for (run in para.runs) {
                if (run.text.isEmpty()) continue
                val rStart = ssb.length
                ssb.append(run.text)
                val rEnd = ssb.length

                val pxSize = (run.fontSizePt * fontScale).roundToInt().coerceAtLeast(4)
                ssb.setSpan(AbsoluteSizeSpan(pxSize, false), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(ForegroundColorSpan(run.color), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                val style = when {
                    run.bold && run.italic -> Typeface.BOLD_ITALIC
                    run.bold -> Typeface.BOLD
                    run.italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
                if (style != Typeface.NORMAL) {
                    ssb.setSpan(StyleSpan(style), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (run.underline) {
                    ssb.setSpan(UnderlineSpan(), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (run.strike) {
                    ssb.setSpan(StrikethroughSpan(), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (run.baselinePercent > 5f) {
                    ssb.setSpan(SuperscriptSpan(), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.7f), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else if (run.baselinePercent < -5f) {
                    ssb.setSpan(SubscriptSpan(), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.7f), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                run.fontFamily?.let { fam ->
                    val mapped = mapFontFamily(fam)
                    if (mapped != null) {
                        ssb.setSpan(TypefaceSpan(mapped), rStart, rEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }

            if (ssb.length == pStart) {
                ssb.append(" ")
            }

            val pEnd = ssb.length
            val layoutAlign = when (para.alignment) {
                TextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
                TextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            ssb.setSpan(AlignmentSpan.Standard(layoutAlign), pStart, pEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val firstLineMargin = (para.marginLeftPt + para.indentPt).roundToInt().coerceAtLeast(0)
            val restMargin = para.marginLeftPt.roundToInt().coerceAtLeast(0)
            if (firstLineMargin > 0 || restMargin > 0) {
                ssb.setSpan(LeadingMarginSpan.Standard(firstLineMargin, restMargin), pStart, pEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            if (posInList < nonEmptyIndices.lastIndex) {
                ssb.append('\n')
            }
        }
        return ssb
    }

    private fun buildStaticLayout(text: CharSequence, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.1f)
            .setIncludePad(false)
            .build()
    }

    private fun mapFontFamily(name: String): String? {
        val lower = name.lowercase()
        return when {
            lower.contains("courier") || lower.contains("consolas") || lower.contains("mono") -> "monospace"
            lower.contains("times") || lower.contains("georgia") || lower.contains("cambria") || lower.contains("serif") -> "serif"
            else -> "sans-serif"
        }
    }

    private fun createStrokePaint(stroke: SlideStroke): Paint {
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = stroke.color
            strokeWidth = stroke.widthPt
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            val w = stroke.widthPt.coerceAtLeast(1f)
            pathEffect = when (stroke.dashStyle) {
                DashStyle.DASH -> DashPathEffect(floatArrayOf(w * 4f, w * 2.5f), 0f)
                DashStyle.DOT -> DashPathEffect(floatArrayOf(w * 1.2f, w * 2f), 0f)
                DashStyle.DASH_DOT -> DashPathEffect(floatArrayOf(w * 4f, w * 2f, w * 1.2f, w * 2f), 0f)
                DashStyle.LONG_DASH -> DashPathEffect(floatArrayOf(w * 7f, w * 3f), 0f)
                DashStyle.SOLID -> null
            }
        }
    }

    private fun drawLineArrows(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, stroke: SlideStroke) {
        val size = (stroke.widthPt * 4.5f).coerceIn(6f, 18f)
        if (stroke.tailArrow != ArrowType.NONE) {
            drawArrowHead(canvas, x1, y1, x2, y2, size, stroke.color, stroke.tailArrow)
        }
        if (stroke.headArrow != ArrowType.NONE) {
            drawArrowHead(canvas, x2, y2, x1, y1, size, stroke.color, stroke.headArrow)
        }
    }

    private fun drawArrowHead(
        canvas: Canvas,
        fromX: Float,
        fromY: Float,
        tipX: Float,
        tipY: Float,
        size: Float,
        color: Int,
        type: ArrowType
    ) {
        val angle = atan2((tipY - fromY).toDouble(), (tipX - fromX).toDouble())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = if (type == ArrowType.OPEN) Paint.Style.STROKE else Paint.Style.FILL
            strokeWidth = (size / 4f).coerceAtLeast(1.5f)
        }
        if (type == ArrowType.OVAL) {
            canvas.drawCircle(tipX, tipY, size * 0.4f, paint)
            return
        }
        val a1 = angle - Math.toRadians(28.0)
        val a2 = angle + Math.toRadians(28.0)
        val p1x = tipX - size * cos(a1).toFloat()
        val p1y = tipY - size * sin(a1).toFloat()
        val p2x = tipX - size * cos(a2).toFloat()
        val p2y = tipY - size * sin(a2).toFloat()

        val path = Path().apply {
            moveTo(p1x, p1y)
            lineTo(tipX, tipY)
            lineTo(p2x, p2y)
            if (type != ArrowType.OPEN) close()
        }
        canvas.drawPath(path, paint)
    }

    private fun isLineShape(shapeType: String): Boolean =
        shapeType == "line" || shapeType == "straightConnector1"

    private fun buildShapePath(shape: SlideElement.ShapeElement): Path {
        val custom = shape.customPaths
        if (!custom.isNullOrEmpty()) {
            val out = Path()
            val b = shape.bounds
            for ((dims, cmds) in custom) {
                val sx = b.width() / dims.first.coerceAtLeast(1f)
                val sy = b.height() / dims.second.coerceAtLeast(1f)
                val sub = Path()
                for (cmd in cmds) {
                    when (cmd) {
                        is PathCmd.MoveTo -> sub.moveTo(b.left + cmd.x * sx, b.top + cmd.y * sy)
                        is PathCmd.LineTo -> sub.lineTo(b.left + cmd.x * sx, b.top + cmd.y * sy)
                        is PathCmd.CubicTo -> sub.cubicTo(
                            b.left + cmd.x1 * sx, b.top + cmd.y1 * sy,
                            b.left + cmd.x2 * sx, b.top + cmd.y2 * sy,
                            b.left + cmd.x3 * sx, b.top + cmd.y3 * sy
                        )
                        is PathCmd.QuadTo -> sub.quadTo(
                            b.left + cmd.x1 * sx, b.top + cmd.y1 * sy,
                            b.left + cmd.x2 * sx, b.top + cmd.y2 * sy
                        )
                        PathCmd.Close -> sub.close()
                    }
                }
                out.addPath(sub)
            }
            return out
        }
        return buildPresetPath(shape.shapeType, shape.bounds, shape.adjValues)
    }

    private fun buildPresetPath(shapeType: String, b: RectF, adj: Map<String, Float>): Path {
        val path = Path()
        val l = b.left
        val t = b.top
        val r = b.right
        val bt = b.bottom
        val w = b.width()
        val h = b.height()
        val cx = b.centerX()
        val cy = b.centerY()

        when (shapeType) {
            "roundRect", "round1Rect", "round2SameRect" -> {
                val adjFrac = (adj["adj"] ?: 16667f) / 100000f
                val rad = min(w, h) * adjFrac.coerceIn(0f, 0.5f)
                path.addRoundRect(b, rad, rad, Path.Direction.CW)
            }
            "ellipse" -> path.addOval(b, Path.Direction.CW)
            "triangle" -> {
                val apex = l + w * ((adj["adj"] ?: 50000f) / 100000f).coerceIn(0f, 1f)
                path.moveTo(apex, t); path.lineTo(r, bt); path.lineTo(l, bt); path.close()
            }
            "rtTriangle" -> {
                path.moveTo(l, t); path.lineTo(r, bt); path.lineTo(l, bt); path.close()
            }
            "diamond" -> {
                path.moveTo(cx, t); path.lineTo(r, cy); path.lineTo(cx, bt); path.lineTo(l, cy); path.close()
            }
            "parallelogram" -> {
                val skew = min(w, h) * ((adj["adj"] ?: 25000f) / 100000f).coerceIn(0f, 0.5f)
                path.moveTo(l + skew, t); path.lineTo(r, t); path.lineTo(r - skew, bt); path.lineTo(l, bt); path.close()
            }
            "trapezoid" -> {
                val inset = min(w, h) * ((adj["adj"] ?: 25000f) / 100000f).coerceIn(0f, 0.45f)
                path.moveTo(l + inset, t); path.lineTo(r - inset, t); path.lineTo(r, bt); path.lineTo(l, bt); path.close()
            }
            "pentagon" -> addRegularPolygon(path, b, 5, -90.0)
            "hexagon" -> addRegularPolygon(path, b, 6, 0.0)
            "octagon" -> addRegularPolygon(path, b, 8, 22.5)
            "star4" -> addStar(path, b, 4, 0.38f)
            "star5" -> addStar(path, b, 5, 0.38f)
            "star6" -> addStar(path, b, 6, 0.50f)
            "star8" -> addStar(path, b, 8, 0.45f)
            "rightArrow" -> {
                val headW = min(w * 0.45f, h * 0.5f)
                val shaftTop = t + h * 0.25f
                val shaftBot = bt - h * 0.25f
                path.moveTo(l, shaftTop); path.lineTo(r - headW, shaftTop); path.lineTo(r - headW, t)
                path.lineTo(r, cy); path.lineTo(r - headW, bt); path.lineTo(r - headW, shaftBot)
                path.lineTo(l, shaftBot); path.close()
            }
            "leftArrow" -> {
                val headW = min(w * 0.45f, h * 0.5f)
                val shaftTop = t + h * 0.25f
                val shaftBot = bt - h * 0.25f
                path.moveTo(l, cy); path.lineTo(l + headW, t); path.lineTo(l + headW, shaftTop)
                path.lineTo(r, shaftTop); path.lineTo(r, shaftBot); path.lineTo(l + headW, shaftBot)
                path.lineTo(l + headW, bt); path.close()
            }
            "upArrow" -> {
                val headH = min(h * 0.45f, w * 0.5f)
                val shaftL = l + w * 0.25f
                val shaftR = r - w * 0.25f
                path.moveTo(cx, t); path.lineTo(r, t + headH); path.lineTo(shaftR, t + headH)
                path.lineTo(shaftR, bt); path.lineTo(shaftL, bt); path.lineTo(shaftL, t + headH)
                path.lineTo(l, t + headH); path.close()
            }
            "downArrow" -> {
                val headH = min(h * 0.45f, w * 0.5f)
                val shaftL = l + w * 0.25f
                val shaftR = r - w * 0.25f
                path.moveTo(shaftL, t); path.lineTo(shaftR, t); path.lineTo(shaftR, bt - headH)
                path.lineTo(r, bt - headH); path.lineTo(cx, bt); path.lineTo(l, bt - headH)
                path.lineTo(shaftL, bt - headH); path.close()
            }
            "chevron" -> {
                val tip = min(w * 0.35f, h * 0.5f)
                path.moveTo(l, t); path.lineTo(r - tip, t); path.lineTo(r, cy)
                path.lineTo(r - tip, bt); path.lineTo(l, bt); path.lineTo(l + tip, cy); path.close()
            }
            "homePlate" -> {
                val tip = min(w * 0.35f, h * 0.5f)
                path.moveTo(l, t); path.lineTo(r - tip, t); path.lineTo(r, cy)
                path.lineTo(r - tip, bt); path.lineTo(l, bt); path.close()
            }
            "plus" -> {
                val d = min(w, h) * 0.33f
                path.moveTo(cx - d / 2, t); path.lineTo(cx + d / 2, t)
                path.lineTo(cx + d / 2, cy - d / 2); path.lineTo(r, cy - d / 2)
                path.lineTo(r, cy + d / 2); path.lineTo(cx + d / 2, cy + d / 2)
                path.lineTo(cx + d / 2, bt); path.lineTo(cx - d / 2, bt)
                path.lineTo(cx - d / 2, cy + d / 2); path.lineTo(l, cy + d / 2)
                path.lineTo(l, cy - d / 2); path.lineTo(cx - d / 2, cy - d / 2); path.close()
            }
            "bentConnector2" -> {
                path.moveTo(l, t); path.lineTo(r, t); path.lineTo(r, bt)
            }
            "bentConnector3" -> {
                path.moveTo(l, t); path.lineTo(cx, t); path.lineTo(cx, bt); path.lineTo(r, bt)
            }
            else -> path.addRect(b, Path.Direction.CW)
        }
        return path
    }

    private fun addRegularPolygon(path: Path, b: RectF, sides: Int, startAngleDeg: Double) {
        val rx = b.width() / 2f
        val ry = b.height() / 2f
        val cx = b.centerX()
        val cy = b.centerY()
        for (i in 0 until sides) {
            val angle = Math.toRadians(startAngleDeg + (360.0 * i) / sides)
            val x = cx + rx * cos(angle).toFloat()
            val y = cy + ry * sin(angle).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
    }

    private fun addStar(path: Path, b: RectF, points: Int, innerRatio: Float) {
        val rx = b.width() / 2f
        val ry = b.height() / 2f
        val cx = b.centerX()
        val cy = b.centerY()
        val total = points * 2
        for (i in 0 until total) {
            val angle = Math.toRadians(-90.0 + (360.0 * i) / total)
            val mult = if (i % 2 == 0) 1f else innerRatio
            val x = cx + rx * mult * cos(angle).toFloat()
            val y = cy + ry * mult * sin(angle).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
    }

    private fun loadImageBitmap(key: String): Bitmap? {
        imageCache.get(key)?.let { if (!it.isRecycled) return it }
        val bytes = presentation.imageResolver.openImageBytes(key) ?: return null
        val decoded = decodeSampledBitmap(bytes, 2048, 2048) ?: return null
        imageCache.put(key, decoded)
        return decoded
    }

    private fun decodeSampledBitmap(bytes: ByteArray, maxW: Int, maxH: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > maxW || opts.outHeight / sample > maxH) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {
        imageCache.evictAll()
    }
}
