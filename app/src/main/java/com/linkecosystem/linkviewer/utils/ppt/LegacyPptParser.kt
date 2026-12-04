package com.linkecosystem.linkviewer.utils.ppt

import android.graphics.Color
import android.graphics.RectF
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.min

/**
 * Pure-Kotlin reader for legacy binary PowerPoint (.ppt / .pps / .pot) files
 * stored in OLE2 Compound Document format (POIFS) with MS-PPT & OfficeArt records.
 */
internal object LegacyPptParser {

    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
    )

    private const val ENDOFCHAIN = -2
    private const val FREESECT = -1
    private const val FATSECT = -3
    private const val DIFSECT = -4

    // MS-PPT Record Types
    private const val RT_DOCUMENT = 1000
    private const val RT_DOCUMENT_ATOM = 1001
    private const val RT_SLIDE = 1006
    private const val RT_SLIDE_ATOM = 1007
    private const val RT_NOTES = 1008
    private const val RT_SLIDE_PERSIST_ATOM = 1011
    private const val RT_MAIN_MASTER = 1016
    private const val RT_DRAWING_GROUP = 1035
    private const val RT_DRAWING = 1036
    private const val RT_COLOR_SCHEME_ATOM = 2032
    private const val RT_TEXT_HEADER_ATOM = 3999
    private const val RT_TEXT_CHARS_ATOM = 4000
    private const val RT_STYLE_TEXT_PROP_ATOM = 4001
    private const val RT_TEXT_BYTES_ATOM = 4008
    private const val RT_SLIDE_LIST_WITH_TEXT = 4080
    private const val RT_USER_EDIT_ATOM = 4085
    private const val RT_PERSIST_DIRECTORY_ATOM = 6002

    // OfficeArt / Escher Record Types
    private const val OA_DGG_CONTAINER = 0xF000
    private const val OA_BSTORE_CONTAINER = 0xF001
    private const val OA_DG_CONTAINER = 0xF002
    private const val OA_SPGR_CONTAINER = 0xF003
    private const val OA_SP_CONTAINER = 0xF004
    private const val OA_FBSE = 0xF007
    private const val OA_SPGR = 0xF009
    private const val OA_SP = 0xF00A
    private const val OA_OPT = 0xF00B
    private const val OA_CLIENT_TEXTBOX = 0xF00D
    private const val OA_CHILD_ANCHOR = 0xF00F
    private const val OA_CLIENT_ANCHOR = 0xF010

    private class MemoryImageResolver(private val images: Map<String, ByteArray>) : PresentationImageResolver {
        override fun openImageBytes(key: String): ByteArray? = images[key]
    }

    fun parse(file: File): ParsedPresentation {
        if (!file.exists() || file.length() < 512L) {
            return ParsedPresentation(720f, 540f, emptyList())
        }
        val raw = file.readBytes()
        if (raw.size < 512 || !matchesMagic(raw)) {
            return ParsedPresentation(720f, 540f, emptyList())
        }

        val ole = Ole2Reader(raw)
        if (ole.hasStream("EncryptedPackage") || ole.hasStream("EncryptionInfo")) {
            return ParsedPresentation(720f, 540f, emptyList(), isEncrypted = true)
        }

        val pptStream = ole.readStream("PowerPoint Document")
            ?: return ParsedPresentation(720f, 540f, emptyList())
        val picturesStream = ole.readStream("Pictures")

        val images = HashMap<String, ByteArray>()
        if (picturesStream != null) {
            parsePicturesStream(picturesStream, images)
        }

        return parsePowerPointDocument(pptStream, images)
    }

    private fun matchesMagic(bytes: ByteArray): Boolean {
        for (i in OLE2_MAGIC.indices) {
            if (bytes[i] != OLE2_MAGIC[i]) return false
        }
        return true
    }

    private fun parsePicturesStream(data: ByteArray, outImages: MutableMap<String, ByteArray>) {
        var offset = 0
        var blipIndex = 1
        while (offset + 8 <= data.size) {
            val recVer = u16(data, offset) and 0xF
            val recInst = (u16(data, offset) ushr 4) and 0xFFF
            val recType = u16(data, offset + 2)
            val recLen = u32(data, offset + 4).toInt()
            if (recLen < 0 || offset + 8 + recLen > data.size) break

            if (recType in 0xF01A..0xF029) {
                val payloadStart = offset + 8
                val payloadEnd = payloadStart + recLen
                val extracted = extractImagePayload(data, payloadStart, payloadEnd, recType, recInst)
                if (extracted != null) {
                    outImages["blip_$blipIndex"] = extracted
                }
                blipIndex++
            } else if (recVer == 0xF) {
                offset += 8
                continue
            }
            offset += 8 + recLen
        }
    }

    private fun extractImagePayload(
        data: ByteArray,
        start: Int,
        end: Int,
        recType: Int,
        recInst: Int
    ): ByteArray? {
        if (start >= end) return null
        // Look for PNG or JPEG signature in first 64 bytes of BLIP
        val scanLimit = min(end, start + 64)
        if (recType == 0xF01E || recType == 0xF01F) { // PNG / DIB
            for (i in start until scanLimit - 8) {
                if (data[i] == 0x89.toByte() && data[i + 1] == 0x50.toByte() &&
                    data[i + 2] == 0x4E.toByte() && data[i + 3] == 0x47.toByte()
                ) {
                    return data.copyOfRange(i, end)
                }
            }
        }
        if (recType == 0xF01D || recType == 0xF02A) { // JPEG
            for (i in start until scanLimit - 3) {
                if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte() && data[i + 2] == 0xFF.toByte()) {
                    return data.copyOfRange(i, end)
                }
            }
        }
        // Standard OfficeArt BLIP uid size (16 bytes or 32 bytes) + 1 byte tag
        val hasSecondUid = when (recType) {
            0xF01D -> (recInst and 0x1) != 0 && recInst != 0x46A
            0xF01E -> recInst == 0x6E1
            else -> false
        }
        val headerSize = if (hasSecondUid) 33 else 17
        return if (start + headerSize < end) {
            data.copyOfRange(start + headerSize, end)
        } else null
    }

    private data class PptRecord(
        val recVer: Int,
        val recInstance: Int,
        val recType: Int,
        val start: Int,
        val end: Int,
        val children: List<PptRecord>
    ) {
        val isContainer: Boolean get() = recVer == 0xF
    }

    private fun parsePowerPointDocument(
        data: ByteArray,
        images: Map<String, ByteArray>
    ): ParsedPresentation {
        // Check for encryption in UserEditAtom / CurrentUserAtom or PersistDirectory
        val topRecords = parseRecordList(data, 0, data.size)

        // Collect all PersistDirectory offsets (latest UserEdit wins)
        val persistOffsets = HashMap<Int, Int>()
        for (rec in topRecords) {
            if (rec.recType == RT_PERSIST_DIRECTORY_ATOM) {
                readPersistDirectory(data, rec.start, rec.end, persistOffsets)
            }
        }

        // Fallback: scan Document record and Slide records directly in stream
        val allDocs = topRecords.filter { it.recType == RT_DOCUMENT }
        val docRec = allDocs.lastOrNull()

        var slideWidthPt = 720f
        var slideHeightPt = 540f
        if (docRec != null) {
            val docAtom = docRec.children.firstOrNull { it.recType == RT_DOCUMENT_ATOM }
            if (docAtom != null && docAtom.end - docAtom.start >= 8) {
                val cx = i32(data, docAtom.start)
                val cy = i32(data, docAtom.start + 4)
                if (cx > 0 && cy > 0) {
                    // 576 master units per inch = 8 master units per point
                    slideWidthPt = (cx / 8f).coerceAtLeast(100f)
                    slideHeightPt = (cy / 8f).coerceAtLeast(100f)
                }
            }
        }

        // Also parse embedded BStoreContainer BLIPs inside Document -> DrawingGroup if Pictures stream was absent
        val combinedImages = HashMap(images)
        if (combinedImages.isEmpty() && docRec != null) {
            val dgg = docRec.children.firstOrNull { it.recType == RT_DRAWING_GROUP }
            if (dgg != null) {
                extractBlipsFromRecordTree(data, dgg, combinedImages)
            }
        }

        // Collect ordered slide persist IDs and fallback text from Document -> SlideListWithText
        val orderedSlideRefs = mutableListOf<Int>()
        val fallbackTextsByPersistRef = HashMap<Int, List<Pair<Int, String>>>()

        if (docRec != null) {
            for (slwt in docRec.children.filter { it.recType == RT_SLIDE_LIST_WITH_TEXT }) {
                var currentPersistRef = -1
                var currentTextType = 4
                val currentTexts = mutableListOf<Pair<Int, String>>()

                for (child in slwt.children) {
                    when (child.recType) {
                        RT_SLIDE_PERSIST_ATOM -> {
                            if (currentPersistRef != -1 && currentTexts.isNotEmpty()) {
                                fallbackTextsByPersistRef[currentPersistRef] = currentTexts.toList()
                            }
                            currentTexts.clear()
                            if (child.end - child.start >= 16) {
                                currentPersistRef = i32(data, child.start)
                                val flags = i32(data, child.start + 4)
                                // Only regular slides (not notes/masters) when this is the main slide list
                                if (currentPersistRef > 0 && currentPersistRef !in orderedSlideRefs) {
                                    orderedSlideRefs.add(currentPersistRef)
                                }
                                // bit 2 (0x04) in flags indicates hasShapes
                                val unused = flags
                            }
                        }
                        RT_TEXT_HEADER_ATOM -> {
                            if (child.end - child.start >= 4) {
                                currentTextType = i32(data, child.start)
                            }
                        }
                        RT_TEXT_CHARS_ATOM -> {
                            val txt = readUtf16Le(data, child.start, child.end)
                            if (txt.isNotBlank()) currentTexts.add(currentTextType to txt)
                        }
                        RT_TEXT_BYTES_ATOM -> {
                            val txt = readLatin1(data, child.start, child.end)
                            if (txt.isNotBlank()) currentTexts.add(currentTextType to txt)
                        }
                    }
                }
                if (currentPersistRef != -1 && currentTexts.isNotEmpty()) {
                    fallbackTextsByPersistRef[currentPersistRef] = currentTexts.toList()
                }
            }
        }

        // Resolve Slide records using PersistDirectory, or fall back to scanning top-level RT_SLIDE
        val slideRecords = mutableListOf<Pair<Int, PptRecord>>()
        if (orderedSlideRefs.isNotEmpty() && persistOffsets.isNotEmpty()) {
            for (ref in orderedSlideRefs) {
                val off = persistOffsets[ref] ?: continue
                val rec = parseSingleRecord(data, off) ?: continue
                if (rec.recType == RT_SLIDE) {
                    slideRecords.add(ref to rec)
                }
            }
        }
        if (slideRecords.isEmpty()) {
            // Fallback: use all top-level RT_SLIDE records in order (deduped by slideId if possible)
            topRecords.filter { it.recType == RT_SLIDE }.forEachIndexed { idx, rec ->
                slideRecords.add(idx to rec)
            }
        }

        // Parse Master slide background if available
        val masterRec = topRecords.lastOrNull { it.recType == RT_MAIN_MASTER }
        val masterBg = masterRec?.let { extractSlideBackground(data, it) }

        val slides = slideRecords.mapIndexed { slideIdx, (ref, slideRec) ->
            buildSlideData(
                data = data,
                slideRec = slideRec,
                slideIndex = slideIdx,
                slideWidthPt = slideWidthPt,
                slideHeightPt = slideHeightPt,
                masterBg = masterBg,
                fallbackTexts = fallbackTextsByPersistRef[ref].orEmpty()
            )
        }

        return ParsedPresentation(
            slideWidthPt = slideWidthPt,
            slideHeightPt = slideHeightPt,
            slides = slides,
            isEncrypted = false,
            imageResolver = MemoryImageResolver(combinedImages)
        )
    }

    private fun buildSlideData(
        data: ByteArray,
        slideRec: PptRecord,
        slideIndex: Int,
        slideWidthPt: Float,
        slideHeightPt: Float,
        masterBg: SlideFill?,
        fallbackTexts: List<Pair<Int, String>>
    ): SlideData {
        val bg = extractSlideBackground(data, slideRec) ?: masterBg
        val elements = mutableListOf<SlideElement>()
        val extractedTexts = mutableListOf<Pair<Int, String>>()

        val drawing = slideRec.children.firstOrNull { it.recType == RT_DRAWING }
        if (drawing != null) {
            val dg = drawing.children.firstOrNull { it.recType == OA_DG_CONTAINER }
            if (dg != null) {
                for (child in dg.children) {
                    if (child.recType == OA_SPGR_CONTAINER) {
                        parseEscherGroup(
                            data = data,
                            spgrContainer = child,
                            isRootGroup = true,
                            parentBounds = RectF(0f, 0f, slideWidthPt, slideHeightPt),
                            parentCoordSpace = RectF(0f, 0f, slideWidthPt, slideHeightPt),
                            outElements = elements,
                            outTexts = extractedTexts
                        )
                    }
                }
            }
        }

        val allTexts = if (extractedTexts.isNotEmpty()) extractedTexts else fallbackTexts
        var title = allTexts.firstOrNull { it.first == 0 || it.first == 6 }?.second?.trim().orEmpty()
        if (title.isEmpty() && allTexts.isNotEmpty()) {
            title = allTexts.first().second.lineSequence().firstOrNull()?.trim().orEmpty()
        }
        val bodyText = allTexts.joinToString("\n") { it.second }.trim()

        // If Escher shapes had no textboxes, render fallback text cleanly on the slide
        if (elements.isEmpty() && allTexts.isNotEmpty()) {
            var curY = 48f
            for ((textType, txt) in allTexts) {
                val isTitle = textType == 0 || textType == 6
                val h = if (isTitle) 80f else (slideHeightPt - curY - 40f).coerceAtLeast(80f)
                elements.add(
                    SlideElement.ShapeElement(
                        bounds = RectF(48f, curY, slideWidthPt - 48f, curY + h),
                        textBody = TextBody(
                            paragraphs = txt.split('\r', '\n').filter { it.isNotBlank() }.map { line ->
                                TextParagraph(
                                    alignment = if (isTitle) TextAlign.CENTER else TextAlign.LEFT,
                                    runs = listOf(
                                        TextRun(
                                            text = line.trim(),
                                            fontSizePt = if (isTitle) 28f else 18f,
                                            bold = isTitle,
                                            color = Color.BLACK
                                        )
                                    )
                                )
                            }
                        )
                    )
                )
                curY += h + 16f
            }
        }

        return SlideData(
            index = slideIndex,
            title = title.ifBlank { "Slide ${slideIndex + 1}" },
            bodyText = bodyText,
            speakerNotes = "",
            background = bg,
            elements = elements
        )
    }

    private fun extractSlideBackground(data: ByteArray, slideOrMaster: PptRecord): SlideFill? {
        val drawing = slideOrMaster.children.firstOrNull { it.recType == RT_DRAWING } ?: return null
        val dg = drawing.children.firstOrNull { it.recType == OA_DG_CONTAINER } ?: return null
        // Background shape is an SpContainer directly under DgContainer
        val bgSp = dg.children.firstOrNull { it.recType == OA_SP_CONTAINER } ?: return null
        val opt = bgSp.children.firstOrNull { it.recType == OA_OPT } ?: return null
        val props = parseOptProperties(data, opt)
        val fillColor = props[0x0181]?.let { decodePptColor(it) }
        val filledFlag = props[0x01BF]?.let { hasFlag(it, 0x10) } ?: (fillColor != null)
        return if (filledFlag && fillColor != null) SlideFill.Solid(fillColor) else null
    }

    private fun parseEscherGroup(
        data: ByteArray,
        spgrContainer: PptRecord,
        isRootGroup: Boolean,
        parentBounds: RectF,
        parentCoordSpace: RectF,
        outElements: MutableList<SlideElement>,
        outTexts: MutableList<Pair<Int, String>>
    ) {
        var groupBounds = parentBounds
        var coordSpace = parentCoordSpace

        if (!isRootGroup) {
            val headerSp = spgrContainer.children.firstOrNull { it.recType == OA_SP_CONTAINER }
            if (headerSp != null) {
                val anchor = parseEscherAnchor(data, headerSp, isRootChild = false)
                val spgr = headerSp.children.firstOrNull { it.recType == OA_SPGR }
                if (anchor != null) {
                    groupBounds = mapRect(anchor, parentCoordSpace, parentBounds)
                }
                if (spgr != null && spgr.end - spgr.start >= 16) {
                    val l = i32(data, spgr.start).toFloat()
                    val t = i32(data, spgr.start + 4).toFloat()
                    val r = i32(data, spgr.start + 8).toFloat()
                    val b = i32(data, spgr.start + 12).toFloat()
                    if (r > l && b > t) {
                        coordSpace = RectF(l, t, r, b)
                    }
                }
            }
        }

        val startIdx = if (isRootGroup) 0 else 1
        for (i in startIdx until spgrContainer.children.size) {
            val child = spgrContainer.children[i]
            when (child.recType) {
                OA_SPGR_CONTAINER -> {
                    parseEscherGroup(
                        data = data,
                        spgrContainer = child,
                        isRootGroup = false,
                        parentBounds = groupBounds,
                        parentCoordSpace = coordSpace,
                        outElements = outElements,
                        outTexts = outTexts
                    )
                }
                OA_SP_CONTAINER -> {
                    parseEscherShape(
                        data = data,
                        spContainer = child,
                        isRootChild = isRootGroup,
                        groupBounds = groupBounds,
                        coordSpace = coordSpace,
                        outTexts = outTexts
                    )?.let { outElements.add(it) }
                }
            }
        }
    }

    private fun parseEscherShape(
        data: ByteArray,
        spContainer: PptRecord,
        isRootChild: Boolean,
        groupBounds: RectF,
        coordSpace: RectF,
        outTexts: MutableList<Pair<Int, String>>
    ): SlideElement? {
        val sp = spContainer.children.firstOrNull { it.recType == OA_SP } ?: return null
        val spFlags = if (sp.end - sp.start >= 8) i32(data, sp.start + 4) else 0
        // Skip the root patriarch shape (bit 0 = fGroup, bit 11 = fPatriarch)
        if ((spFlags and 0x0801) == 0x0801) return null

        val anchor = parseEscherAnchor(data, spContainer, isRootChild) ?: return null
        val bounds = if (isRootChild) anchor else mapRect(anchor, coordSpace, groupBounds)
        if (bounds.width() <= 0f && bounds.height() <= 0f) return null

        val opt = spContainer.children.firstOrNull { it.recType == OA_OPT }
        val props = if (opt != null) parseOptProperties(data, opt) else emptyMap()

        val pib = props[0x0104]
        val shapeType = msosptToPreset(sp.recInstance)
        val rotDeg = (props[0x0004] ?: 0) / 65536f

        val fillColor = props[0x0181]?.let { decodePptColor(it) }
        val isFilled = props[0x01BF]?.let { hasFlag(it, 0x10) } ?: (fillColor != null)
        val fill = if (isFilled && fillColor != null) SlideFill.Solid(fillColor) else null

        val lineColor = props[0x01C0]?.let { decodePptColor(it) } ?: Color.BLACK
        val hasLine = props[0x01FF]?.let { hasFlag(it, 0x08) } ?: false
        val lineWidthPt = props[0x01CB]?.let { emuToPt(it.toLong()).coerceAtLeast(0.5f) } ?: 1f
        val stroke = if (hasLine) SlideStroke(lineColor, lineWidthPt) else null

        if (pib != null && pib > 0 && bounds.width() > 1f && bounds.height() > 1f) {
            return SlideElement.ImageElement(
                bounds = bounds,
                rotationDeg = rotDeg,
                imageKey = "blip_$pib",
                stroke = stroke
            )
        }

        val textbox = spContainer.children.firstOrNull { it.recType == OA_CLIENT_TEXTBOX }
        val textBody = if (textbox != null) parseClientTextbox(data, textbox, outTexts) else null

        if (fill == null && stroke == null && (textBody == null || textBody.paragraphs.isEmpty())) {
            return null
        }

        return SlideElement.ShapeElement(
            bounds = bounds,
            rotationDeg = rotDeg,
            shapeType = shapeType,
            fill = fill,
            stroke = stroke,
            textBody = textBody
        )
    }

    private fun parseClientTextbox(
        data: ByteArray,
        textbox: PptRecord,
        outTexts: MutableList<Pair<Int, String>>
    ): TextBody? {
        var textType = 4
        var fullText = ""
        var styleAtom: PptRecord? = null

        for (child in textbox.children) {
            when (child.recType) {
                RT_TEXT_HEADER_ATOM -> {
                    if (child.end - child.start >= 4) textType = i32(data, child.start)
                }
                RT_TEXT_CHARS_ATOM -> fullText = readUtf16Le(data, child.start, child.end)
                RT_TEXT_BYTES_ATOM -> fullText = readLatin1(data, child.start, child.end)
                RT_STYLE_TEXT_PROP_ATOM -> styleAtom = child
            }
        }
        if (fullText.isBlank()) return null
        outTexts.add(textType to fullText)

        val defaultSize = if (textType == 0 || textType == 6) 28f else 18f
        val defaultBold = textType == 0 || textType == 6
        val defaultAlign = if (textType == 0 || textType == 6) TextAlign.CENTER else TextAlign.LEFT

        // Parse simple style runs if available
        val paragraphs = fullText.split('\r', '\n').map { line ->
            TextParagraph(
                alignment = defaultAlign,
                runs = listOf(
                    TextRun(
                        text = line,
                        fontSizePt = defaultSize,
                        bold = defaultBold,
                        color = Color.BLACK
                    )
                )
            )
        }

        // Refine font size / bold / color from first StyleTextPropAtom character run if present
        if (styleAtom != null) {
            val styled = applySimpleStyleRuns(data, styleAtom, fullText, defaultSize, defaultBold, defaultAlign)
            if (styled != null) return styled
        }

        return TextBody(paragraphs = paragraphs)
    }

    private fun applySimpleStyleRuns(
        data: ByteArray,
        styleAtom: PptRecord,
        text: String,
        defaultSize: Float,
        defaultBold: Boolean,
        defaultAlign: TextAlign
    ): TextBody? {
        return try {
            var pos = styleAtom.start
            val end = styleAtom.end
            val totalLen = text.length + 1

            // Skip paragraph runs until consumed == totalLen
            val paraAligns = mutableListOf<Pair<Int, TextAlign>>()
            var covered = 0
            while (covered < totalLen && pos + 8 <= end) {
                val count = i32(data, pos)
                val indentLevel = u16(data, pos + 4)
                val mask = i32(data, pos + 6)
                pos += 8
                if (count <= 0) break

                // Skip paragraph property fields according to mask bits
                var align = defaultAlign
                if ((mask and 0x000F) != 0 && pos + 2 <= end) pos += 2 // bulletFlags
                if ((mask and 0x0080) != 0 && pos + 2 <= end) pos += 2 // bulletChar
                if ((mask and 0x0010) != 0 && pos + 2 <= end) pos += 2 // bulletFontRef
                if ((mask and 0x0040) != 0 && pos + 2 <= end) pos += 2 // bulletSize
                if ((mask and 0x0020) != 0 && pos + 4 <= end) pos += 4 // bulletColor
                if ((mask and 0x0800) != 0 && pos + 2 <= end) {
                    val a = u16(data, pos)
                    align = when (a) {
                        1 -> TextAlign.CENTER
                        2 -> TextAlign.RIGHT
                        3 -> TextAlign.JUSTIFY
                        else -> TextAlign.LEFT
                    }
                    pos += 2
                }
                if ((mask and 0x1000) != 0 && pos + 2 <= end) pos += 2 // lineSpacing
                if ((mask and 0x2000) != 0 && pos + 2 <= end) pos += 2 // spaceBefore
                if ((mask and 0x4000) != 0 && pos + 2 <= end) pos += 2 // spaceAfter
                if ((mask and 0x0100) != 0 && pos + 2 <= end) pos += 2 // leftMargin
                if ((mask and 0x0400) != 0 && pos + 2 <= end) pos += 2 // indent
                if ((mask and 0x8000) != 0 && pos + 2 <= end) pos += 2 // defaultTabSize
                if ((mask and 0x100000) != 0 && pos + 2 <= end) {
                    val tabCount = u16(data, pos)
                    pos += 2 + tabCount * 4
                }
                if ((mask and 0x200000) != 0 && pos + 2 <= end) pos += 2 // fontAlign
                if ((mask and 0xE0000) != 0 && pos + 2 <= end) pos += 2 // wrapFlags
                if ((mask and 0x200000) != 0 && pos + 2 <= end) { /* already handled */ }
                if ((mask and 0x400000) != 0 && pos + 2 <= end) pos += 2 // textDirection

                paraAligns.add(count to align)
                covered += count
                val unused = indentLevel
            }

            // Parse character runs
            data class CharRunStyle(val count: Int, val bold: Boolean, val italic: Boolean, val size: Float, val color: Int)
            val charStyles = mutableListOf<CharRunStyle>()
            var cCovered = 0
            while (cCovered < totalLen && pos + 8 <= end) {
                val count = i32(data, pos)
                val mask = i32(data, pos + 4)
                pos += 8
                if (count <= 0) break

                var bold = defaultBold
                var italic = false
                var size = defaultSize
                var color = Color.BLACK

                if ((mask and 0xFFFF) != 0 && pos + 2 <= end) {
                    val flags = u16(data, pos)
                    if ((mask and 0x01) != 0) bold = (flags and 0x01) != 0
                    if ((mask and 0x02) != 0) italic = (flags and 0x02) != 0
                    pos += 2
                }
                if ((mask and 0x10000) != 0 && pos + 2 <= end) pos += 2 // fontRef
                if ((mask and 0x200000) != 0 && pos + 2 <= end) pos += 2 // oldEAFontRef
                if ((mask and 0x400000) != 0 && pos + 2 <= end) pos += 2 // ansiFontRef
                if ((mask and 0x800000) != 0 && pos + 2 <= end) pos += 2 // symbolFontRef
                if ((mask and 0x20000) != 0 && pos + 2 <= end) {
                    val s = u16(data, pos)
                    if (s in 6..120) size = s.toFloat()
                    pos += 2
                }
                if ((mask and 0x40000) != 0 && pos + 4 <= end) {
                    color = decodePptColor(i32(data, pos)) ?: Color.BLACK
                    pos += 4
                }
                if ((mask and 0x80000) != 0 && pos + 2 <= end) pos += 2 // position

                charStyles.add(CharRunStyle(count, bold, italic, size, color))
                cCovered += count
            }

            if (charStyles.isEmpty()) return null

            val firstCharStyle = charStyles.first()
            val firstAlign = paraAligns.firstOrNull()?.second ?: defaultAlign
            val paragraphs = text.split('\r', '\n').map { line ->
                TextParagraph(
                    alignment = firstAlign,
                    runs = listOf(
                        TextRun(
                            text = line,
                            fontSizePt = firstCharStyle.size,
                            bold = firstCharStyle.bold,
                            italic = firstCharStyle.italic,
                            color = firstCharStyle.color
                        )
                    )
                )
            }
            TextBody(paragraphs = paragraphs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseEscherAnchor(data: ByteArray, spContainer: PptRecord, isRootChild: Boolean): RectF? {
        val anchorRec = if (isRootChild) {
            spContainer.children.firstOrNull { it.recType == OA_CLIENT_ANCHOR }
                ?: spContainer.children.firstOrNull { it.recType == OA_CHILD_ANCHOR }
        } else {
            spContainer.children.firstOrNull { it.recType == OA_CHILD_ANCHOR }
                ?: spContainer.children.firstOrNull { it.recType == OA_CLIENT_ANCHOR }
        } ?: return null

        val len = anchorRec.end - anchorRec.start
        return if (anchorRec.recType == OA_CLIENT_ANCHOR && len == 8) {
            // SmallRect: top, left, right, bottom (Int16 LE in master units: / 8f -> pt)
            val top = i16(data, anchorRec.start) / 8f
            val left = i16(data, anchorRec.start + 2) / 8f
            val right = i16(data, anchorRec.start + 4) / 8f
            val bottom = i16(data, anchorRec.start + 6) / 8f
            RectF(left, top, right, bottom)
        } else if (len >= 16) {
            val l = i32(data, anchorRec.start).toFloat()
            val t = i32(data, anchorRec.start + 4).toFloat()
            val r = i32(data, anchorRec.start + 8).toFloat()
            val b = i32(data, anchorRec.start + 12).toFloat()
            if (anchorRec.recType == OA_CLIENT_ANCHOR) {
                RectF(l / 8f, t / 8f, r / 8f, b / 8f)
            } else {
                RectF(l, t, r, b)
            }
        } else null
    }

    private fun parseOptProperties(data: ByteArray, opt: PptRecord): Map<Int, Int> {
        val count = opt.recInstance
        val map = HashMap<Int, Int>(count)
        var pos = opt.start
        for (i in 0 until count) {
            if (pos + 6 > opt.end) break
            val propId = u16(data, pos) and 0x3FFF
            val value = i32(data, pos + 2)
            map[propId] = value
            pos += 6
        }
        return map
    }

    private fun decodePptColor(raw: Int): Int? {
        val flag = (raw ushr 24) and 0xFF
        // Scheme index (0x08) or sys color (0x10)
        if (flag == 0x08) {
            val idx = raw and 0xFF
            return when (idx) {
                0 -> Color.WHITE
                1 -> Color.BLACK
                2 -> 0xFF808080.toInt()
                3 -> Color.BLACK
                4 -> 0xFF3366CC.toInt()
                5 -> 0xFFCC3300.toInt()
                6 -> 0xFF0055AA.toInt()
                7 -> 0xFF663399.toInt()
                else -> Color.BLACK
            }
        }
        if (flag == 0xFE || flag == 0xFF) return null
        val r = raw and 0xFF
        val g = (raw ushr 8) and 0xFF
        val b = (raw ushr 16) and 0xFF
        return Color.rgb(r, g, b)
    }

    private fun hasFlag(bitmask: Int, bit: Int): Boolean {
        val useBit = bit shl 16
        return if ((bitmask and useBit) != 0) (bitmask and bit) != 0 else false
    }

    private fun msosptToPreset(msospt: Int): String = when (msospt) {
        2 -> "roundRect"
        3 -> "ellipse"
        4 -> "diamond"
        5 -> "triangle"
        6 -> "rtTriangle"
        7 -> "parallelogram"
        8 -> "trapezoid"
        9 -> "hexagon"
        10 -> "octagon"
        11 -> "plus"
        12 -> "star5"
        13 -> "rightArrow"
        20 -> "line"
        55 -> "chevron"
        56 -> "pentagon"
        66 -> "leftArrow"
        67 -> "downArrow"
        68 -> "upArrow"
        69 -> "leftRightArrow"
        else -> "rect"
    }

    private fun mapRect(r: RectF, fromSpace: RectF, toSpace: RectF): RectF {
        val fw = fromSpace.width().takeIf { it > 0f } ?: 1f
        val fh = fromSpace.height().takeIf { it > 0f } ?: 1f
        val sx = toSpace.width() / fw
        val sy = toSpace.height() / fh
        return RectF(
            toSpace.left + (r.left - fromSpace.left) * sx,
            toSpace.top + (r.top - fromSpace.top) * sy,
            toSpace.left + (r.right - fromSpace.left) * sx,
            toSpace.top + (r.bottom - fromSpace.top) * sy
        )
    }

    private fun extractBlipsFromRecordTree(data: ByteArray, rec: PptRecord, out: MutableMap<String, ByteArray>) {
        if (rec.recType in 0xF01A..0xF029) {
            val nextIdx = out.size + 1
            extractImagePayload(data, rec.start, rec.end, rec.recType, rec.recInstance)?.let {
                out["blip_$nextIdx"] = it
            }
            return
        }
        for (c in rec.children) {
            extractBlipsFromRecordTree(data, c, out)
        }
    }

    private fun readPersistDirectory(data: ByteArray, start: Int, end: Int, out: MutableMap<Int, Int>) {
        var pos = start
        while (pos + 4 <= end) {
            val header = i32(data, pos)
            pos += 4
            val count = (header ushr 20) and 0xFFF
            val startId = header and 0xFFFFF
            for (i in 0 until count) {
                if (pos + 4 > end) break
                val offset = i32(data, pos)
                pos += 4
                out[startId + i] = offset
            }
        }
    }

    private fun parseSingleRecord(data: ByteArray, offset: Int): PptRecord? {
        if (offset < 0 || offset + 8 > data.size) return null
        val verAndInst = u16(data, offset)
        val recVer = verAndInst and 0xF
        val recInst = (verAndInst ushr 4) and 0xFFF
        val recType = u16(data, offset + 2)
        val recLen = u32(data, offset + 4)
        val bodyStart = offset + 8
        val bodyEnd = (bodyStart + recLen).coerceAtMost(data.size.toLong()).toInt()
        if (bodyEnd < bodyStart) return null
        val children = if (recVer == 0xF) parseRecordList(data, bodyStart, bodyEnd) else emptyList()
        return PptRecord(recVer, recInst, recType, bodyStart, bodyEnd, children)
    }

    private fun parseRecordList(data: ByteArray, start: Int, end: Int): List<PptRecord> {
        val list = mutableListOf<PptRecord>()
        var pos = start
        while (pos + 8 <= end) {
            val verAndInst = u16(data, pos)
            val recVer = verAndInst and 0xF
            val recInst = (verAndInst ushr 4) and 0xFFF
            val recType = u16(data, pos + 2)
            val recLen = u32(data, pos + 4)
            val bodyStart = pos + 8
            val bodyEnd = (bodyStart + recLen).coerceAtMost(end.toLong()).toInt()
            if (bodyEnd < bodyStart) break
            val children = if (recVer == 0xF) parseRecordList(data, bodyStart, bodyEnd) else emptyList()
            list.add(PptRecord(recVer, recInst, recType, bodyStart, bodyEnd, children))
            pos = bodyEnd
        }
        return list
    }

    private fun readUtf16Le(data: ByteArray, start: Int, end: Int): String {
        val len = ((end - start) / 2) * 2
        if (len <= 0) return ""
        return String(data, start, len, Charsets.UTF_16LE)
    }

    private fun readLatin1(data: ByteArray, start: Int, end: Int): String {
        val len = end - start
        if (len <= 0) return ""
        return String(data, start, len, Charset.forName("windows-1252"))
    }

    private fun u16(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

    private fun i16(data: ByteArray, off: Int): Int =
        u16(data, off).toShort().toInt()

    private fun i32(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or
            ((data[off + 1].toInt() and 0xFF) shl 8) or
            ((data[off + 2].toInt() and 0xFF) shl 16) or
            ((data[off + 3].toInt() and 0xFF) shl 24)

    private fun u32(data: ByteArray, off: Int): Long =
        i32(data, off).toLong() and 0xFFFFFFFFL

    /**
     * Minimal OLE2 Compound Document reader (supports FAT, DIFAT, MiniFAT, and Directory streams).
     */
    private class Ole2Reader(private val raw: ByteArray) {
        private val sectorSize: Int
        private val miniSectorSize: Int
        private val miniCutoff: Int
        private val fat: IntArray
        private val miniFat: IntArray
        private val dirEntries: Map<String, DirEntry>
        private val rootMiniStream: ByteArray

        data class DirEntry(
            val name: String,
            val type: Int,
            val startSector: Int,
            val size: Int
        )

        init {
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val sectorShift = bb.getShort(0x1E).toInt().coerceIn(9, 12)
            val miniShift = bb.getShort(0x20).toInt().coerceIn(5, 8)
            sectorSize = 1 shl sectorShift
            miniSectorSize = 1 shl miniShift

            val numFatSectors = bb.getInt(0x2C).coerceAtLeast(0)
            val dirStart = bb.getInt(0x30)
            miniCutoff = bb.getInt(0x38).coerceAtLeast(0)
            val miniFatStart = bb.getInt(0x3C)
            val numMiniFat = bb.getInt(0x40).coerceAtLeast(0)
            var difatStart = bb.getInt(0x44)
            val numDifat = bb.getInt(0x48).coerceAtLeast(0)

            // Collect FAT sector indices
            val fatSectorList = mutableListOf<Int>()
            for (i in 0 until 109) {
                val s = bb.getInt(0x4C + i * 4)
                if (s >= 0) fatSectorList.add(s)
            }
            var difatCount = 0
            while (difatStart >= 0 && difatCount < numDifat) {
                val off = sectorOffset(difatStart)
                if (off < 0 || off + sectorSize > raw.size) break
                val entriesPerSector = (sectorSize / 4) - 1
                for (i in 0 until entriesPerSector) {
                    val s = bb.getInt(off + i * 4)
                    if (s >= 0) fatSectorList.add(s)
                }
                difatStart = bb.getInt(off + entriesPerSector * 4)
                difatCount++
            }

            val intsPerSector = sectorSize / 4
            val fatList = IntArray(fatSectorList.size * intsPerSector)
            for ((idx, sect) in fatSectorList.withIndex()) {
                val off = sectorOffset(sect)
                if (off < 0 || off + sectorSize > raw.size) continue
                for (j in 0 until intsPerSector) {
                    fatList[idx * intsPerSector + j] = bb.getInt(off + j * 4)
                }
            }
            fat = fatList

            // MiniFAT
            val miniBytes = if (miniFatStart >= 0 && numMiniFat > 0) {
                readChain(miniFatStart, numMiniFat * sectorSize)
            } else ByteArray(0)
            miniFat = IntArray(miniBytes.size / 4)
            if (miniFat.isNotEmpty()) {
                ByteBuffer.wrap(miniBytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(miniFat)
            }

            // Directory
            val dirBytes = if (dirStart >= 0) readChain(dirStart, Int.MAX_VALUE) else ByteArray(0)
            val entries = HashMap<String, DirEntry>()
            var rootEntry: DirEntry? = null
            var dOff = 0
            while (dOff + 128 <= dirBytes.size) {
                val dbb = ByteBuffer.wrap(dirBytes, dOff, 128).order(ByteOrder.LITTLE_ENDIAN)
                val nameLen = dbb.getShort(0x40).toInt().coerceIn(0, 64)
                val type = dirBytes[dOff + 0x42].toInt() and 0xFF
                val startSect = dbb.getInt(0x74)
                val size = dbb.getInt(0x78).coerceAtLeast(0)
                if (type != 0 && nameLen >= 2) {
                    val cleanLen = (nameLen - 2).coerceAtLeast(0)
                    val name = String(dirBytes, dOff, cleanLen, Charsets.UTF_16LE)
                    val entry = DirEntry(name, type, startSect, size)
                    if (type == 5) {
                        rootEntry = entry
                    } else if (type == 2) {
                        entries[name] = entry
                    }
                }
                dOff += 128
            }
            dirEntries = entries
            rootMiniStream = if (rootEntry != null && rootEntry.startSector >= 0 && rootEntry.size > 0) {
                readChain(rootEntry.startSector, rootEntry.size)
            } else ByteArray(0)
        }

        fun hasStream(name: String): Boolean = dirEntries.containsKey(name)

        fun readStream(name: String): ByteArray? {
            val entry = dirEntries[name] ?: return null
            if (entry.size <= 0 || entry.startSector < 0) return null
            return if (entry.size < miniCutoff && rootMiniStream.isNotEmpty()) {
                readMiniChain(entry.startSector, entry.size)
            } else {
                readChain(entry.startSector, entry.size)
            }
        }

        private fun sectorOffset(sector: Int): Int {
            if (sector < 0) return -1
            val pos = (sector.toLong() + 1L) * sectorSize
            return if (pos >= raw.size) -1 else pos.toInt()
        }

        private fun readChain(startSector: Int, maxSize: Int): ByteArray {
            val chunks = mutableListOf<ByteArray>()
            var total = 0
            var cur = startSector
            val visited = HashSet<Int>()
            while (cur >= 0 && cur != ENDOFCHAIN && cur != FREESECT && cur != FATSECT && cur != DIFSECT) {
                if (!visited.add(cur)) break
                val off = sectorOffset(cur)
                if (off < 0 || off >= raw.size) break
                val take = min(sectorSize, min(raw.size - off, maxSize - total))
                if (take <= 0) break
                chunks.add(raw.copyOfRange(off, off + take))
                total += take
                if (total >= maxSize) break
                cur = if (cur < fat.size) fat[cur] else ENDOFCHAIN
            }
            val out = ByteArray(total)
            var p = 0
            for (c in chunks) {
                System.arraycopy(c, 0, out, p, c.size)
                p += c.size
            }
            return out
        }

        private fun readMiniChain(startMiniSector: Int, size: Int): ByteArray {
            val clampedSize = min(size, rootMiniStream.size).coerceAtLeast(0)
            val out = ByteArray(clampedSize)
            var total = 0
            var cur = startMiniSector
            val visited = HashSet<Int>()
            while (cur >= 0 && cur != ENDOFCHAIN && total < clampedSize) {
                if (!visited.add(cur)) break
                val off = cur * miniSectorSize
                if (off < 0 || off >= rootMiniStream.size) break
                val take = min(miniSectorSize, min(rootMiniStream.size - off, clampedSize - total))
                if (take <= 0) break
                System.arraycopy(rootMiniStream, off, out, total, take)
                total += take
                cur = if (cur < miniFat.size) miniFat[cur] else ENDOFCHAIN
            }
            return if (total == clampedSize) out else out.copyOf(total)
        }
    }
}
