package com.linkecosystem.linkviewer.utils.ppt

import android.graphics.RectF

/**
 * Unified presentation model produced by both [PptxParser] (OpenXML) and
 * [LegacyPptParser] (OLE2 binary .ppt) and rendered by [PowerPointCanvasRenderer].
 */
data class ParsedPresentation(
    val slideWidthPt: Float,
    val slideHeightPt: Float,
    val slides: List<SlideData>,
    val isEncrypted: Boolean = false,
    val imageResolver: PresentationImageResolver = PresentationImageResolver.Empty
)

interface PresentationImageResolver : AutoCloseable {
    fun openImageBytes(key: String): ByteArray?
    override fun close() {}

    object Empty : PresentationImageResolver {
        override fun openImageBytes(key: String): ByteArray? = null
    }
}

data class SlideData(
    val index: Int,
    val title: String,
    val bodyText: String,
    val speakerNotes: String,
    val background: SlideFill?,
    val elements: List<SlideElement>
)

sealed class SlideFill {
    data class Solid(val color: Int) : SlideFill()
    data class LinearGradient(
        val angleDeg: Float,
        val colors: IntArray,
        val positions: FloatArray? = null
    ) : SlideFill()
    data class RadialGradient(
        val colors: IntArray,
        val positions: FloatArray? = null
    ) : SlideFill()
    data class Image(
        val imageKey: String,
        val srcRect: RectF? = null,
        val tile: Boolean = false
    ) : SlideFill()
}

enum class DashStyle {
    SOLID, DASH, DOT, DASH_DOT, LONG_DASH
}

enum class ArrowType {
    NONE, TRIANGLE, STEALTH, DIAMOND, OVAL, OPEN
}

data class SlideStroke(
    val color: Int,
    val widthPt: Float,
    val dashStyle: DashStyle = DashStyle.SOLID,
    val headArrow: ArrowType = ArrowType.NONE,
    val tailArrow: ArrowType = ArrowType.NONE
)

sealed class PathCmd {
    data class MoveTo(val x: Float, val y: Float) : PathCmd()
    data class LineTo(val x: Float, val y: Float) : PathCmd()
    data class CubicTo(
        val x1: Float, val y1: Float,
        val x2: Float, val y2: Float,
        val x3: Float, val y3: Float
    ) : PathCmd()
    data class QuadTo(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : PathCmd()
    data object Close : PathCmd()
}

sealed class SlideElement {
    abstract val bounds: RectF
    abstract val rotationDeg: Float
    abstract val flipH: Boolean
    abstract val flipV: Boolean

    data class ShapeElement(
        override val bounds: RectF,
        override val rotationDeg: Float = 0f,
        override val flipH: Boolean = false,
        override val flipV: Boolean = false,
        val shapeType: String = "rect",
        val adjValues: Map<String, Float> = emptyMap(),
        val customPaths: List<Pair<Pair<Float, Float>, List<PathCmd>>>? = null,
        val fill: SlideFill? = null,
        val stroke: SlideStroke? = null,
        val textBody: TextBody? = null
    ) : SlideElement()

    data class ImageElement(
        override val bounds: RectF,
        override val rotationDeg: Float = 0f,
        override val flipH: Boolean = false,
        override val flipV: Boolean = false,
        val imageKey: String,
        val srcRect: RectF? = null,
        val clipShape: String? = null,
        val stroke: SlideStroke? = null
    ) : SlideElement()

    data class TableElement(
        override val bounds: RectF,
        override val rotationDeg: Float = 0f,
        override val flipH: Boolean = false,
        override val flipV: Boolean = false,
        val colWidthsPt: List<Float>,
        val rows: List<TableRow>
    ) : SlideElement()

    data class GroupElement(
        override val bounds: RectF,
        override val rotationDeg: Float = 0f,
        override val flipH: Boolean = false,
        override val flipV: Boolean = false,
        val childBounds: RectF,
        val children: List<SlideElement>
    ) : SlideElement()
}

data class TableRow(
    val heightPt: Float,
    val cells: List<TableCell>
)

data class TableCell(
    val colSpan: Int = 1,
    val rowSpan: Int = 1,
    val hMerge: Boolean = false,
    val vMerge: Boolean = false,
    val fill: SlideFill? = null,
    val borderLeft: SlideStroke? = null,
    val borderRight: SlideStroke? = null,
    val borderTop: SlideStroke? = null,
    val borderBottom: SlideStroke? = null,
    val vAnchor: TextAnchor = TextAnchor.TOP,
    val textBody: TextBody? = null
)

enum class TextAnchor {
    TOP, MIDDLE, BOTTOM
}

enum class TextAlign {
    LEFT, CENTER, RIGHT, JUSTIFY
}

data class TextBody(
    val leftInsetPt: Float = 7.2f,
    val topInsetPt: Float = 3.6f,
    val rightInsetPt: Float = 7.2f,
    val bottomInsetPt: Float = 3.6f,
    val anchor: TextAnchor = TextAnchor.TOP,
    val wordWrap: Boolean = true,
    val fontScale: Float = 1f,
    val paragraphs: List<TextParagraph> = emptyList()
)

data class TextParagraph(
    val alignment: TextAlign = TextAlign.LEFT,
    val level: Int = 0,
    val marginLeftPt: Float = 0f,
    val indentPt: Float = 0f,
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 0f,
    val lineSpacingMult: Float = 1.15f,
    val bulletText: String? = null,
    val bulletColor: Int? = null,
    val runs: List<TextRun> = emptyList()
)

data class TextRun(
    val text: String,
    val fontSizePt: Float = 18f,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val color: Int = 0xFF000000.toInt(),
    val fontFamily: String? = null,
    val baselinePercent: Float = 0f
)
