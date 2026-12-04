package com.linkecosystem.linkviewer.utils.ppt

import android.graphics.Color
import android.graphics.RectF
import java.io.File
import java.util.zip.ZipFile

/**
 * Pure-Kotlin OpenXML (.pptx / .pptm / .ppsx) parser that extracts slide order,
 * dimensions, theme colors, master/layout inheritance, backgrounds, shapes,
 * images, tables, groups, rich text, and speaker notes.
 */
internal object PptxParser {

    private val DEFAULT_THEME_COLORS = mapOf(
        "dk1" to 0xFF000000.toInt(),
        "lt1" to 0xFFFFFFFF.toInt(),
        "dk2" to 0xFF44546A.toInt(),
        "lt2" to 0xFFE7E6E6.toInt(),
        "accent1" to 0xFF4472C4.toInt(),
        "accent2" to 0xFFED7D31.toInt(),
        "accent3" to 0xFFA5A5A5.toInt(),
        "accent4" to 0xFFFFC000.toInt(),
        "accent5" to 0xFF5B9BD5.toInt(),
        "accent6" to 0xFF70AD47.toInt(),
        "hlink" to 0xFF0563C1.toInt(),
        "folHlink" to 0xFF954F72.toInt()
    )

    private val DEFAULT_COLOR_MAP = mapOf(
        "bg1" to "lt1",
        "tx1" to "dk1",
        "bg2" to "lt2",
        "tx2" to "dk2",
        "accent1" to "accent1",
        "accent2" to "accent2",
        "accent3" to "accent3",
        "accent4" to "accent4",
        "accent5" to "accent5",
        "accent6" to "accent6",
        "hlink" to "hlink",
        "folHlink" to "folHlink"
    )

    private data class ThemeData(
        val colors: Map<String, Int>,
        val majorFont: String?,
        val minorFont: String?,
        val fillStyles: List<XmlNode>,
        val lineStyles: List<XmlNode>
    )

    private data class LevelStyle(
        val alignment: TextAlign? = null,
        val marginLeftPt: Float? = null,
        val indentPt: Float? = null,
        val spaceBeforePt: Float? = null,
        val spaceAfterPt: Float? = null,
        val lineSpacingMult: Float? = null,
        val bulletChar: String? = null,
        val bulletAutoNum: Boolean = false,
        val bulletNone: Boolean = false,
        val bulletColor: Int? = null,
        val fontSizePt: Float? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val underline: Boolean? = null,
        val color: Int? = null,
        val fontFamily: String? = null
    )

    private data class PlaceholderDef(
        val type: String?,
        val idx: String?,
        val spNode: XmlNode,
        val xfrm: Xfrm?,
        val lstStyle: Map<Int, LevelStyle>
    )

    private data class Xfrm(
        val bounds: RectF,
        val rotationDeg: Float,
        val flipH: Boolean,
        val flipV: Boolean,
        val childBounds: RectF? = null
    )

    private data class MasterData(
        val path: String,
        val rels: Map<String, RelTarget>,
        val theme: ThemeData,
        val colorMap: Map<String, String>,
        val background: SlideFill?,
        val nonPlaceholderElements: List<SlideElement>,
        val placeholders: List<PlaceholderDef>,
        val titleStyles: Map<Int, LevelStyle>,
        val bodyStyles: Map<Int, LevelStyle>,
        val otherStyles: Map<Int, LevelStyle>
    )

    private data class LayoutData(
        val path: String,
        val rels: Map<String, RelTarget>,
        val master: MasterData?,
        val showMasterSp: Boolean,
        val colorMapOvr: Map<String, String>?,
        val background: SlideFill?,
        val nonPlaceholderElements: List<SlideElement>,
        val placeholders: List<PlaceholderDef>
    )

    private data class RelTarget(
        val type: String,
        val target: String,
        val isExternal: Boolean
    )

    private class ZipImageResolver(private val zip: ZipFile) : PresentationImageResolver {
        override fun openImageBytes(key: String): ByteArray? {
            return synchronized(zip) {
                val entry = zip.getEntry(key) ?: return@synchronized null
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }

        override fun close() {
            runCatching { zip.close() }
        }
    }

    fun parse(file: File): ParsedPresentation {
        if (!file.exists() || file.length() == 0L) {
            return ParsedPresentation(720f, 540f, emptyList())
        }

        val zip = ZipFile(file)
        var keepZipOpen = false
        try {
            if (zip.getEntry("EncryptedPackage") != null || zip.getEntry("EncryptionInfo") != null) {
                return ParsedPresentation(720f, 540f, emptyList(), isEncrypted = true)
            }

            val presNode = readXml(zip, "ppt/presentation.xml")
            val presRels = readRels(zip, "ppt/presentation.xml")

            // Slide size (defaults to 4:3 = 9144000 x 6858000 EMUs = 720 x 540 pt)
            val sldSz = presNode?.child("sldSz")
            val slideWidthPt = emuToPt(sldSz?.attrLong("cx", 9144000L) ?: 9144000L).coerceAtLeast(100f)
            val slideHeightPt = emuToPt(sldSz?.attrLong("cy", 6858000L) ?: 6858000L).coerceAtLeast(100f)

            // Determine slide paths in true presentation order
            val slidePaths = resolveSlidePaths(zip, presNode, presRels)
            if (slidePaths.isEmpty()) {
                return ParsedPresentation(slideWidthPt, slideHeightPt, emptyList())
            }

            // Cache themes, masters, layouts
            val themeCache = HashMap<String, ThemeData>()
            val masterCache = HashMap<String, MasterData>()
            val layoutCache = HashMap<String, LayoutData>()

            // Default fallback theme
            val fallbackThemePath = findFirstEntry(zip, "ppt/theme/theme", ".xml")
            val defaultTheme = if (fallbackThemePath != null) {
                themeCache.getOrPut(fallbackThemePath) { parseTheme(zip, fallbackThemePath) }
            } else {
                ThemeData(DEFAULT_THEME_COLORS, null, null, emptyList(), emptyList())
            }

            val slides = slidePaths.mapIndexed { index, slidePath ->
                parseSlide(
                    zip = zip,
                    slidePath = slidePath,
                    slideIndex = index,
                    slideWidthPt = slideWidthPt,
                    slideHeightPt = slideHeightPt,
                    defaultTheme = defaultTheme,
                    themeCache = themeCache,
                    masterCache = masterCache,
                    layoutCache = layoutCache
                )
            }

            keepZipOpen = true
            return ParsedPresentation(
                slideWidthPt = slideWidthPt,
                slideHeightPt = slideHeightPt,
                slides = slides,
                isEncrypted = false,
                imageResolver = ZipImageResolver(zip)
            )
        } finally {
            if (!keepZipOpen) {
                runCatching { zip.close() }
            }
        }
    }

    private fun resolveSlidePaths(
        zip: ZipFile,
        presNode: XmlNode?,
        presRels: Map<String, RelTarget>
    ): List<String> {
        val ordered = mutableListOf<String>()
        val sldIdLst = presNode?.child("sldIdLst")
        if (sldIdLst != null) {
            for (sldId in sldIdLst.children("sldId")) {
                val rId = sldId.attr("id") ?: continue
                val rel = presRels[rId] ?: continue
                if (!rel.isExternal && zip.getEntry(rel.target) != null) {
                    ordered.add(rel.target)
                }
            }
        }
        if (ordered.isNotEmpty()) return ordered

        // Fallback: enumerate ppt/slides/slideN.xml numerically
        val entries = mutableListOf<String>()
        val e = zip.entries()
        while (e.hasMoreElements()) {
            val name = e.nextElement().name
            if (name.startsWith("ppt/slides/slide") && name.endsWith(".xml")) {
                entries.add(name)
            }
        }
        entries.sortBy { name ->
            name.removePrefix("ppt/slides/slide").removeSuffix(".xml").toIntOrNull() ?: Int.MAX_VALUE
        }
        return entries
    }

    private fun parseSlide(
        zip: ZipFile,
        slidePath: String,
        slideIndex: Int,
        slideWidthPt: Float,
        slideHeightPt: Float,
        defaultTheme: ThemeData,
        themeCache: MutableMap<String, ThemeData>,
        masterCache: MutableMap<String, MasterData>,
        layoutCache: MutableMap<String, LayoutData>
    ): SlideData {
        val slideNode = readXml(zip, slidePath)
            ?: return SlideData(slideIndex, "Slide ${slideIndex + 1}", "", "", null, emptyList())
        val slideRels = readRels(zip, slidePath)

        // Resolve layout -> master -> theme
        val layoutRel = slideRels.values.firstOrNull { it.type.endsWith("/slideLayout") && !it.isExternal }
        val layout = layoutRel?.let {
            layoutCache.getOrPut(it.target) {
                parseLayout(zip, it.target, defaultTheme, themeCache, masterCache)
            }
        }
        val master = layout?.master

        val theme = master?.theme ?: defaultTheme
        val baseColorMap = layout?.colorMapOvr ?: master?.colorMap ?: DEFAULT_COLOR_MAP
        val slideColorMap = parseClrMapOverride(slideNode.child("clrMapOvr")) ?: baseColorMap

        val showMasterSp = slideNode.attr("showMasterSp") != "0"

        // Background inheritance: slide -> layout -> master -> white
        val cSld = slideNode.child("cSld")
        val slideBg = parseBackground(cSld?.child("bg"), slideRels, theme, slideColorMap)
        val background = slideBg ?: layout?.background ?: master?.background

        val elements = mutableListOf<SlideElement>()

        // Inherit non-placeholder shapes from master & layout if enabled
        if (showMasterSp && master != null && (layout?.showMasterSp != false)) {
            elements.addAll(master.nonPlaceholderElements)
        }
        if (showMasterSp && layout != null) {
            elements.addAll(layout.nonPlaceholderElements)
        }

        // Slide shapes
        val spTree = cSld?.child("spTree")
        if (spTree != null) {
            parseShapeTree(
                tree = spTree,
                rels = slideRels,
                theme = theme,
                colorMap = slideColorMap,
                layout = layout,
                master = master,
                slideNumber = slideIndex + 1,
                zip = zip,
                outElements = elements
            )
        }

        // Extract title, body text, and speaker notes
        val (title, bodyText) = extractSlideText(slideNode, slideIndex)
        val notesRel = slideRels.values.firstOrNull { it.type.endsWith("/notesSlide") && !it.isExternal }
        val speakerNotes = notesRel?.let { parseNotesText(zip, it.target) }.orEmpty()

        return SlideData(
            index = slideIndex,
            title = title,
            bodyText = bodyText,
            speakerNotes = speakerNotes,
            background = background,
            elements = elements
        )
    }

    private fun parseMaster(
        zip: ZipFile,
        masterPath: String,
        defaultTheme: ThemeData,
        themeCache: MutableMap<String, ThemeData>
    ): MasterData {
        val node = readXml(zip, masterPath)
        val rels = readRels(zip, masterPath)

        val themeRel = rels.values.firstOrNull { it.type.endsWith("/theme") && !it.isExternal }
        val theme = themeRel?.let {
            themeCache.getOrPut(it.target) { parseTheme(zip, it.target) }
        } ?: defaultTheme

        val colorMap = parseColorMap(node?.child("clrMap")) ?: DEFAULT_COLOR_MAP
        val cSld = node?.child("cSld")
        val bg = parseBackground(cSld?.child("bg"), rels, theme, colorMap)

        val txStyles = node?.child("txStyles")
        val titleStyles = parseListStyle(txStyles?.child("titleStyle"), theme, colorMap)
        val bodyStyles = parseListStyle(txStyles?.child("bodyStyle"), theme, colorMap)
        val otherStyles = parseListStyle(txStyles?.child("otherStyle"), theme, colorMap)

        val placeholders = mutableListOf<PlaceholderDef>()
        val nonPlaceholder = mutableListOf<SlideElement>()

        val spTree = cSld?.child("spTree")
        if (spTree != null) {
            collectMasterOrLayoutShapes(
                tree = spTree,
                rels = rels,
                theme = theme,
                colorMap = colorMap,
                layout = null,
                master = null,
                defaultTextStyles = otherStyles,
                zip = zip,
                placeholdersOut = placeholders,
                elementsOut = nonPlaceholder
            )
        }

        return MasterData(
            path = masterPath,
            rels = rels,
            theme = theme,
            colorMap = colorMap,
            background = bg,
            nonPlaceholderElements = nonPlaceholder,
            placeholders = placeholders,
            titleStyles = titleStyles,
            bodyStyles = bodyStyles,
            otherStyles = otherStyles
        )
    }

    private fun parseLayout(
        zip: ZipFile,
        layoutPath: String,
        defaultTheme: ThemeData,
        themeCache: MutableMap<String, ThemeData>,
        masterCache: MutableMap<String, MasterData>
    ): LayoutData {
        val node = readXml(zip, layoutPath)
        val rels = readRels(zip, layoutPath)

        val masterRel = rels.values.firstOrNull { it.type.endsWith("/slideMaster") && !it.isExternal }
        val master = masterRel?.let {
            masterCache.getOrPut(it.target) {
                parseMaster(zip, it.target, defaultTheme, themeCache)
            }
        }

        val theme = master?.theme ?: defaultTheme
        val colorMapOvr = parseClrMapOverride(node?.child("clrMapOvr"))
        val effectiveMap = colorMapOvr ?: master?.colorMap ?: DEFAULT_COLOR_MAP
        val showMasterSp = node?.attr("showMasterSp") != "0"

        val cSld = node?.child("cSld")
        val bg = parseBackground(cSld?.child("bg"), rels, theme, effectiveMap)

        val placeholders = mutableListOf<PlaceholderDef>()
        val nonPlaceholder = mutableListOf<SlideElement>()

        val spTree = cSld?.child("spTree")
        if (spTree != null) {
            collectMasterOrLayoutShapes(
                tree = spTree,
                rels = rels,
                theme = theme,
                colorMap = effectiveMap,
                layout = null,
                master = master,
                defaultTextStyles = master?.otherStyles ?: emptyMap(),
                zip = zip,
                placeholdersOut = placeholders,
                elementsOut = nonPlaceholder
            )
        }

        return LayoutData(
            path = layoutPath,
            rels = rels,
            master = master,
            showMasterSp = showMasterSp,
            colorMapOvr = colorMapOvr,
            background = bg,
            nonPlaceholderElements = nonPlaceholder,
            placeholders = placeholders
        )
    }

    private fun collectMasterOrLayoutShapes(
        tree: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        layout: LayoutData?,
        master: MasterData?,
        defaultTextStyles: Map<Int, LevelStyle>,
        zip: ZipFile,
        placeholdersOut: MutableList<PlaceholderDef>,
        elementsOut: MutableList<SlideElement>
    ) {
        for (child in tree.children) {
            when (child.name) {
                "sp" -> {
                    val ph = child.path("nvSpPr", "nvPr", "ph")
                    if (ph != null) {
                        val phType = ph.attr("type")
                        val phIdx = ph.attr("idx")
                        val xfrm = parseXfrm(child.path("spPr", "xfrm"))
                            ?: findPlaceholder(master, null, phType, phIdx)?.xfrm
                        val lstStyle = parseListStyle(child.path("txBody", "lstStyle"), theme, colorMap)
                        placeholdersOut.add(PlaceholderDef(phType, phIdx, child, xfrm, lstStyle))
                    } else {
                        parseShape(
                            spNode = child,
                            rels = rels,
                            theme = theme,
                            colorMap = colorMap,
                            layout = layout,
                            master = master,
                            slideNumber = null,
                            defaultTextStyles = defaultTextStyles
                        )?.let { elementsOut.add(it) }
                    }
                }
                "cxnSp" -> {
                    parseConnector(child, rels, theme, colorMap)?.let { elementsOut.add(it) }
                }
                "pic" -> {
                    val ph = child.path("nvPicPr", "nvPr", "ph")
                    if (ph == null) {
                        parsePicture(child, rels, theme, colorMap)?.let { elementsOut.add(it) }
                    }
                }
                "grpSp" -> {
                    parseGroup(
                        grpNode = child,
                        rels = rels,
                        theme = theme,
                        colorMap = colorMap,
                        layout = layout,
                        master = master,
                        slideNumber = null,
                        zip = zip
                    )?.let { elementsOut.add(it) }
                }
                "graphicFrame" -> {
                    parseGraphicFrame(child, rels, theme, colorMap, zip)?.let { elementsOut.add(it) }
                }
            }
        }
    }

    private fun parseShapeTree(
        tree: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        layout: LayoutData?,
        master: MasterData?,
        slideNumber: Int?,
        zip: ZipFile,
        outElements: MutableList<SlideElement>
    ) {
        for (child in tree.children) {
            when (child.name) {
                "sp" -> parseShape(
                    spNode = child,
                    rels = rels,
                    theme = theme,
                    colorMap = colorMap,
                    layout = layout,
                    master = master,
                    slideNumber = slideNumber,
                    defaultTextStyles = master?.otherStyles ?: emptyMap()
                )?.let { outElements.add(it) }

                "cxnSp" -> parseConnector(child, rels, theme, colorMap)?.let { outElements.add(it) }
                "pic" -> parsePicture(child, rels, theme, colorMap)?.let { outElements.add(it) }
                "grpSp" -> parseGroup(
                    grpNode = child,
                    rels = rels,
                    theme = theme,
                    colorMap = colorMap,
                    layout = layout,
                    master = master,
                    slideNumber = slideNumber,
                    zip = zip
                )?.let { outElements.add(it) }
                "graphicFrame" -> parseGraphicFrame(child, rels, theme, colorMap, zip)?.let { outElements.add(it) }
            }
        }
    }

    private fun findPlaceholder(
        master: MasterData?,
        layout: LayoutData?,
        type: String?,
        idx: String?
    ): PlaceholderDef? {
        fun matchIn(list: List<PlaceholderDef>?): PlaceholderDef? {
            if (list.isNullOrEmpty()) return null
            if (idx != null) {
                list.firstOrNull { it.idx == idx && (type == null || it.type == type) }?.let { return it }
                list.firstOrNull { it.idx == idx }?.let { return it }
            }
            if (type != null) {
                list.firstOrNull { it.type == type }?.let { return it }
                // ctrTitle falls back to title; subTitle falls back to body
                if (type == "ctrTitle") list.firstOrNull { it.type == "title" }?.let { return it }
                if (type == "subTitle") list.firstOrNull { it.type == "body" }?.let { return it }
                if (type == "obj") list.firstOrNull { it.type == "body" }?.let { return it }
            }
            return null
        }
        return matchIn(layout?.placeholders) ?: matchIn(master?.placeholders)
    }

    private fun parseShape(
        spNode: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        layout: LayoutData?,
        master: MasterData?,
        slideNumber: Int?,
        defaultTextStyles: Map<Int, LevelStyle>
    ): SlideElement.ShapeElement? {
        val ph = spNode.path("nvSpPr", "nvPr", "ph")
        val phType = ph?.attr("type")
        val phIdx = ph?.attr("idx")

        val layoutPh = if (ph != null) findPlaceholder(null, layout, phType, phIdx) else null
        val masterPh = if (ph != null) findPlaceholder(master, null, phType, phIdx) else null

        val spPr = spNode.child("spPr")
        val xfrm = parseXfrm(spPr?.child("xfrm"))
            ?: layoutPh?.xfrm
            ?: masterPh?.xfrm
            ?: return null

        if (xfrm.bounds.width() <= 0f && xfrm.bounds.height() <= 0f) return null

        // Geometry
        val prstGeom = spPr?.child("prstGeom")
            ?: layoutPh?.spNode?.path("spPr", "prstGeom")
            ?: masterPh?.spNode?.path("spPr", "prstGeom")
        val shapeType = prstGeom?.attr("prst") ?: "rect"
        val adjValues = parseAdjValues(prstGeom)

        val custGeom = spPr?.child("custGeom")
        val customPaths = if (custGeom != null) parseCustomGeom(custGeom, xfrm.bounds) else null

        // Style references (p:style)
        val styleNode = spNode.child("style") ?: layoutPh?.spNode?.child("style") ?: masterPh?.spNode?.child("style")
        val styleFill = parseStyleFillRef(styleNode?.child("fillRef"), theme, colorMap)
        val styleStroke = parseStyleLineRef(styleNode?.child("lnRef"), theme, colorMap)
        val styleFontColor = parseStyleFontRefColor(styleNode?.child("fontRef"), theme, colorMap)

        val fill = parseShapeFill(spPr, rels, theme, colorMap)
            ?: layoutPh?.spNode?.child("spPr")?.let { parseShapeFill(it, layout?.rels ?: rels, theme, colorMap) }
            ?: masterPh?.spNode?.child("spPr")?.let { parseShapeFill(it, master?.rels ?: rels, theme, colorMap) }
            ?: styleFill

        val stroke = parseLine(spPr?.child("ln"), theme, colorMap)
            ?: layoutPh?.spNode?.path("spPr", "ln")?.let { parseLine(it, theme, colorMap) }
            ?: masterPh?.spNode?.path("spPr", "ln")?.let { parseLine(it, theme, colorMap) }
            ?: styleStroke

        // Determine base text style hierarchy
        val masterTxStyles = when (phType) {
            "title", "ctrTitle" -> master?.titleStyles
            "body", "subTitle", "obj" -> master?.bodyStyles
            else -> if (ph != null) master?.bodyStyles else master?.otherStyles
        } ?: defaultTextStyles

        val combinedLevels = mergeLevelStyles(
            masterTxStyles,
            masterPh?.lstStyle,
            layoutPh?.lstStyle,
            parseListStyle(spNode.path("txBody", "lstStyle"), theme, colorMap)
        )

        val txBodyNode = spNode.child("txBody")
        val textBody = if (txBodyNode != null) {
            parseTextBody(
                txBodyNode = txBodyNode,
                levelStyles = combinedLevels,
                theme = theme,
                colorMap = colorMap,
                defaultFontColor = styleFontColor,
                slideNumber = slideNumber
            )
        } else null

        // Skip invisible shapes with no fill, no stroke, and no text
        if (fill == null && stroke == null && (textBody == null || textBody.paragraphs.all { it.runs.isEmpty() })) {
            return null
        }

        return SlideElement.ShapeElement(
            bounds = xfrm.bounds,
            rotationDeg = xfrm.rotationDeg,
            flipH = xfrm.flipH,
            flipV = xfrm.flipV,
            shapeType = shapeType,
            adjValues = adjValues,
            customPaths = customPaths,
            fill = fill,
            stroke = stroke,
            textBody = textBody
        )
    }

    private fun parseConnector(
        cxnNode: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideElement.ShapeElement? {
        val spPr = cxnNode.child("spPr") ?: return null
        val xfrm = parseXfrm(spPr.child("xfrm")) ?: return null
        val shapeType = spPr.child("prstGeom")?.attr("prst") ?: "line"
        val styleStroke = parseStyleLineRef(cxnNode.path("style", "lnRef"), theme, colorMap)
        val stroke = parseLine(spPr.child("ln"), theme, colorMap) ?: styleStroke ?: SlideStroke(Color.BLACK, 1f)
        return SlideElement.ShapeElement(
            bounds = xfrm.bounds,
            rotationDeg = xfrm.rotationDeg,
            flipH = xfrm.flipH,
            flipV = xfrm.flipV,
            shapeType = shapeType,
            stroke = stroke
        )
    }

    private fun parsePicture(
        picNode: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideElement.ImageElement? {
        val spPr = picNode.child("spPr") ?: return null
        val xfrm = parseXfrm(spPr.child("xfrm")) ?: return null
        if (xfrm.bounds.width() <= 0f || xfrm.bounds.height() <= 0f) return null

        val blipFill = picNode.child("blipFill") ?: return null
        val blip = blipFill.child("blip") ?: return null
        val rId = blip.attr("embed") ?: blip.attr("link") ?: return null
        val rel = rels[rId] ?: return null
        if (rel.isExternal) return null

        val srcRectNode = blipFill.child("srcRect")
        val srcRect = if (srcRectNode != null) {
            RectF(
                srcRectNode.attrFloat("l") / 100000f,
                srcRectNode.attrFloat("t") / 100000f,
                1f - (srcRectNode.attrFloat("r") / 100000f),
                1f - (srcRectNode.attrFloat("b") / 100000f)
            )
        } else null

        val clipShape = spPr.child("prstGeom")?.attr("prst")?.takeIf { it != "rect" }
        val stroke = parseLine(spPr.child("ln"), theme, colorMap)

        return SlideElement.ImageElement(
            bounds = xfrm.bounds,
            rotationDeg = xfrm.rotationDeg,
            flipH = xfrm.flipH,
            flipV = xfrm.flipV,
            imageKey = rel.target,
            srcRect = srcRect,
            clipShape = clipShape,
            stroke = stroke
        )
    }

    private fun parseGroup(
        grpNode: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        layout: LayoutData?,
        master: MasterData?,
        slideNumber: Int?,
        zip: ZipFile
    ): SlideElement.GroupElement? {
        val xfrm = parseXfrm(grpNode.path("grpSpPr", "xfrm")) ?: return null
        val childBounds = xfrm.childBounds ?: xfrm.bounds
        val children = mutableListOf<SlideElement>()
        parseShapeTree(
            tree = grpNode,
            rels = rels,
            theme = theme,
            colorMap = colorMap,
            layout = layout,
            master = master,
            slideNumber = slideNumber,
            zip = zip,
            outElements = children
        )
        if (children.isEmpty()) return null
        return SlideElement.GroupElement(
            bounds = xfrm.bounds,
            rotationDeg = xfrm.rotationDeg,
            flipH = xfrm.flipH,
            flipV = xfrm.flipV,
            childBounds = childBounds,
            children = children
        )
    }

    private fun parseGraphicFrame(
        frameNode: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        zip: ZipFile
    ): SlideElement? {
        val xfrm = parseXfrm(frameNode.child("xfrm")) ?: return null
        val graphicData = frameNode.path("graphic", "graphicData") ?: return null
        val tbl = graphicData.child("tbl")
        if (tbl != null) {
            return parseTable(tbl, xfrm.bounds, rels, theme, colorMap)
        }

        // SmartArt / Diagram fallback: check relIds or chart text
        val relIds = graphicData.child("relIds")
        val dmId = relIds?.attr("dm")
        if (dmId != null) {
            val dmRel = rels[dmId]
            if (dmRel != null && !dmRel.isExternal) {
                // Check if there is a pre-rendered diagram drawing XML linked from presentation/rels
                val dataNode = readXml(zip, dmRel.target)
                val labels = mutableListOf<String>()
                collectAllTextNodes(dataNode, labels)
                if (labels.isNotEmpty()) {
                    return createFallbackBox(xfrm.bounds, labels.distinct().joinToString("  •  "), theme, colorMap)
                }
            }
        }

        val chartNode = graphicData.child("chart")
        val chartId = chartNode?.attr("id")
        if (chartId != null) {
            val chartRel = rels[chartId]
            if (chartRel != null && !chartRel.isExternal) {
                val cNode = readXml(zip, chartRel.target)
                val labels = mutableListOf<String>()
                collectAllTextNodes(cNode, labels)
                val title = labels.firstOrNull { it.isNotBlank() } ?: "Chart"
                return createFallbackBox(xfrm.bounds, title, theme, colorMap)
            }
        }
        return null
    }

    private fun createFallbackBox(
        bounds: RectF,
        text: String,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideElement.ShapeElement {
        val borderColor = theme.colors[colorMap["accent1"] ?: "accent1"] ?: 0xFF888888.toInt()
        val textColor = theme.colors[colorMap["tx1"] ?: "dk1"] ?: Color.BLACK
        return SlideElement.ShapeElement(
            bounds = bounds,
            shapeType = "roundRect",
            fill = SlideFill.Solid(0x14888888),
            stroke = SlideStroke(borderColor, 1f),
            textBody = TextBody(
                anchor = TextAnchor.MIDDLE,
                paragraphs = listOf(
                    TextParagraph(
                        alignment = TextAlign.CENTER,
                        runs = listOf(TextRun(text = text, fontSizePt = 12f, color = textColor))
                    )
                )
            )
        )
    }

    private fun parseTable(
        tbl: XmlNode,
        bounds: RectF,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideElement.TableElement {
        val tblPr = tbl.child("tblPr")
        val firstRow = tblPr?.attr("firstRow") == "1"
        val bandRow = tblPr?.attr("bandRow") == "1"

        val gridCols = tbl.path("tblGrid")?.children("gridCol").orEmpty()
        var colWidths = gridCols.map { emuToPt(it.attrLong("w", 914400L)).coerceAtLeast(1f) }
        val totalGridW = colWidths.sum().coerceAtLeast(1f)
        if (colWidths.isNotEmpty() && bounds.width() > 0f) {
            val scale = bounds.width() / totalGridW
            colWidths = colWidths.map { it * scale }
        }

        val accent1 = theme.colors[colorMap["accent1"] ?: "accent1"] ?: 0xFF4472C4.toInt()
        val lightBand = blendColors(accent1, Color.WHITE, 0.85f)
        val altBand = blendColors(accent1, Color.WHITE, 0.93f)
        val defaultBorder = SlideStroke(0xFFCCCCCC.toInt(), 0.75f)

        val rows = tbl.children("tr").mapIndexed { rIdx, tr ->
            val hPt = emuToPt(tr.attrLong("h", 370840L)).coerceAtLeast(12f)
            val cells = tr.children("tc").map { tc ->
                val colSpan = tc.attrInt("gridSpan", 1).coerceAtLeast(1)
                val rowSpan = tc.attrInt("rowSpan", 1).coerceAtLeast(1)
                val hMerge = tc.attr("hMerge") == "1"
                val vMerge = tc.attr("vMerge") == "1"

                val tcPr = tc.child("tcPr")
                val explicitFill = parseFillElement(tcPr, rels, theme, colorMap)
                val fill = explicitFill ?: when {
                    firstRow && rIdx == 0 -> SlideFill.Solid(accent1)
                    bandRow && rIdx % 2 == 1 -> SlideFill.Solid(lightBand)
                    bandRow -> SlideFill.Solid(altBand)
                    else -> null
                }

                val isHeader = firstRow && rIdx == 0 && explicitFill == null
                val defaultCellColor = if (isHeader) Color.WHITE else (theme.colors[colorMap["tx1"] ?: "dk1"] ?: Color.BLACK)

                val vAnchor = when (tcPr?.attr("anchor")) {
                    "ctr" -> TextAnchor.MIDDLE
                    "b" -> TextAnchor.BOTTOM
                    else -> TextAnchor.TOP
                }

                val txBody = tc.child("txBody")?.let { body ->
                    parseTextBody(
                        txBodyNode = body,
                        levelStyles = mapOf(
                            0 to LevelStyle(
                                fontSizePt = 12f,
                                bold = isHeader,
                                color = defaultCellColor
                            )
                        ),
                        theme = theme,
                        colorMap = colorMap,
                        defaultFontColor = defaultCellColor,
                        slideNumber = null
                    )
                }

                TableCell(
                    colSpan = colSpan,
                    rowSpan = rowSpan,
                    hMerge = hMerge,
                    vMerge = vMerge,
                    fill = fill,
                    borderLeft = parseLine(tcPr?.child("lnL"), theme, colorMap) ?: defaultBorder,
                    borderRight = parseLine(tcPr?.child("lnR"), theme, colorMap) ?: defaultBorder,
                    borderTop = parseLine(tcPr?.child("lnT"), theme, colorMap) ?: defaultBorder,
                    borderBottom = parseLine(tcPr?.child("lnB"), theme, colorMap) ?: defaultBorder,
                    vAnchor = vAnchor,
                    textBody = txBody
                )
            }
            TableRow(hPt, cells)
        }

        return SlideElement.TableElement(
            bounds = bounds,
            colWidthsPt = colWidths,
            rows = rows
        )
    }

    private fun parseTextBody(
        txBodyNode: XmlNode,
        levelStyles: Map<Int, LevelStyle>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        defaultFontColor: Int?,
        slideNumber: Int?
    ): TextBody {
        val bodyPr = txBodyNode.child("bodyPr")
        val lIns = emuToPt(bodyPr?.attrLong("lIns", 91440L) ?: 91440L)
        val tIns = emuToPt(bodyPr?.attrLong("tIns", 45720L) ?: 45720L)
        val rIns = emuToPt(bodyPr?.attrLong("rIns", 91440L) ?: 91440L)
        val bIns = emuToPt(bodyPr?.attrLong("bIns", 45720L) ?: 45720L)
        val anchor = when (bodyPr?.attr("anchor")) {
            "ctr" -> TextAnchor.MIDDLE
            "b" -> TextAnchor.BOTTOM
            else -> TextAnchor.TOP
        }
        val wordWrap = bodyPr?.attr("wrap") != "none"
        val fontScale = bodyPr?.child("normAutofit")?.attrFloat("fontScale", 100000f)?.div(100000f)?.coerceIn(0.3f, 1.5f) ?: 1f

        val autoCounters = IntArray(10) { 0 }
        val paragraphs = mutableListOf<TextParagraph>()

        for (pNode in txBodyNode.children("p")) {
            val pPr = pNode.child("pPr")
            val lvl = pPr?.attrInt("lvl", 0)?.coerceIn(0, 8) ?: 0
            val lvlStyle = levelStyles[lvl] ?: levelStyles[0] ?: LevelStyle()

            val alignment = when (pPr?.attr("algn")) {
                "ctr" -> TextAlign.CENTER
                "r" -> TextAlign.RIGHT
                "just" -> TextAlign.JUSTIFY
                "l" -> TextAlign.LEFT
                else -> lvlStyle.alignment ?: TextAlign.LEFT
            }

            val marL = pPr?.attr("marL")?.toLongOrNull()?.let(::emuToPt) ?: lvlStyle.marginLeftPt ?: (lvl * 18f)
            val indent = pPr?.attr("indent")?.toLongOrNull()?.let(::emuToPt) ?: lvlStyle.indentPt ?: 0f

            val buNone = pPr?.child("buNone") != null
            val buAuto = pPr?.child("buAutoNum")
            val buChar = pPr?.child("buChar")?.attr("char")

            val bulletText: String? = when {
                buNone -> null
                buAuto != null -> {
                    autoCounters[lvl]++
                    "${autoCounters[lvl]}."
                }
                buChar != null -> normalizeBulletChar(buChar)
                lvlStyle.bulletNone -> null
                lvlStyle.bulletAutoNum -> {
                    autoCounters[lvl]++
                    "${autoCounters[lvl]}."
                }
                lvlStyle.bulletChar != null -> normalizeBulletChar(lvlStyle.bulletChar)
                else -> null
            }

            val bulletColor = PptxColorUtils.resolveColor(pPr?.child("buClr"), theme.colors, colorMap)
                ?: lvlStyle.bulletColor

            val defRPr = pPr?.child("defRPr")
            val runs = mutableListOf<TextRun>()

            for (child in pNode.children) {
                when (child.name) {
                    "r" -> {
                        val rPr = child.child("rPr")
                        val txt = child.child("t")?.text ?: ""
                        if (txt.isNotEmpty()) {
                            runs.add(buildTextRun(txt, rPr, defRPr, lvlStyle, theme, colorMap, defaultFontColor))
                        }
                    }
                    "fld" -> {
                        val rPr = child.child("rPr")
                        val fldType = child.attr("type")
                        val rawTxt = child.child("t")?.text.orEmpty()
                        val txt = if (fldType == "slidenum" && slideNumber != null) slideNumber.toString() else rawTxt
                        if (txt.isNotEmpty()) {
                            runs.add(buildTextRun(txt, rPr, defRPr, lvlStyle, theme, colorMap, defaultFontColor))
                        }
                    }
                    "br" -> {
                        val rPr = child.child("rPr")
                        runs.add(buildTextRun("\n", rPr, defRPr, lvlStyle, theme, colorMap, defaultFontColor))
                    }
                }
            }

            // Reset deeper auto-number counters
            for (k in (lvl + 1) until autoCounters.size) autoCounters[k] = 0

            val spaceBefore = parseSpacing(pPr?.child("spcBef")) ?: lvlStyle.spaceBeforePt ?: 0f
            val spaceAfter = parseSpacing(pPr?.child("spcAft")) ?: lvlStyle.spaceAfterPt ?: 0f
            val lineMult = parseLineSpacing(pPr?.child("lnSpc")) ?: lvlStyle.lineSpacingMult ?: 1.15f

            paragraphs.add(
                TextParagraph(
                    alignment = alignment,
                    level = lvl,
                    marginLeftPt = marL,
                    indentPt = indent,
                    spaceBeforePt = spaceBefore,
                    spaceAfterPt = spaceAfter,
                    lineSpacingMult = lineMult,
                    bulletText = bulletText,
                    bulletColor = bulletColor,
                    runs = runs
                )
            )
        }

        return TextBody(
            leftInsetPt = lIns,
            topInsetPt = tIns,
            rightInsetPt = rIns,
            bottomInsetPt = bIns,
            anchor = anchor,
            wordWrap = wordWrap,
            fontScale = fontScale,
            paragraphs = paragraphs
        )
    }

    private fun buildTextRun(
        text: String,
        rPr: XmlNode?,
        defRPr: XmlNode?,
        lvlStyle: LevelStyle,
        theme: ThemeData,
        colorMap: Map<String, String>,
        defaultFontColor: Int?
    ): TextRun {
        val szPt = (rPr?.attrFloat("sz", 0f)?.takeIf { it > 0f }?.div(100f))
            ?: (defRPr?.attrFloat("sz", 0f)?.takeIf { it > 0f }?.div(100f))
            ?: lvlStyle.fontSizePt
            ?: 18f

        val bold = parseBoolAttr(rPr, "b") ?: parseBoolAttr(defRPr, "b") ?: lvlStyle.bold ?: false
        val italic = parseBoolAttr(rPr, "i") ?: parseBoolAttr(defRPr, "i") ?: lvlStyle.italic ?: false
        val uAttr = rPr?.attr("u") ?: defRPr?.attr("u")
        val underline = if (uAttr != null) uAttr != "none" else (lvlStyle.underline ?: false)
        val strikeAttr = rPr?.attr("strike") ?: defRPr?.attr("strike")
        val strike = strikeAttr != null && strikeAttr != "noStrike"
        val baseline = rPr?.attrFloat("baseline", 0f)?.div(1000f) ?: 0f

        val color = PptxColorUtils.resolveColor(rPr?.child("solidFill"), theme.colors, colorMap)
            ?: PptxColorUtils.resolveColor(defRPr?.child("solidFill"), theme.colors, colorMap)
            ?: lvlStyle.color
            ?: defaultFontColor
            ?: theme.colors[colorMap["tx1"] ?: "dk1"]
            ?: Color.BLACK

        val rawFont = rPr?.child("latin")?.attr("typeface")
            ?: defRPr?.child("latin")?.attr("typeface")
            ?: lvlStyle.fontFamily
        val fontFamily = when (rawFont) {
            "+mj-lt", "+mj-ea", "+mj-cs" -> theme.majorFont
            "+mn-lt", "+mn-ea", "+mn-cs" -> theme.minorFont
            else -> rawFont
        }

        return TextRun(
            text = text,
            fontSizePt = szPt,
            bold = bold,
            italic = italic,
            underline = underline,
            strike = strike,
            color = color,
            fontFamily = fontFamily,
            baselinePercent = baseline
        )
    }

    private fun parseListStyle(
        lstStyle: XmlNode?,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): Map<Int, LevelStyle> {
        if (lstStyle == null) return emptyMap()
        val map = HashMap<Int, LevelStyle>()
        val defPPr = lstStyle.child("defPPr")
        if (defPPr != null) {
            map[0] = parseLevelStyleNode(defPPr, theme, colorMap)
        }
        for (lvl in 1..9) {
            val node = lstStyle.child("lvl${lvl}pPr") ?: continue
            map[lvl - 1] = parseLevelStyleNode(node, theme, colorMap)
        }
        return map
    }

    private fun parseLevelStyleNode(
        pPr: XmlNode,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): LevelStyle {
        val alignment = when (pPr.attr("algn")) {
            "ctr" -> TextAlign.CENTER
            "r" -> TextAlign.RIGHT
            "just" -> TextAlign.JUSTIFY
            "l" -> TextAlign.LEFT
            else -> null
        }
        val marL = pPr.attr("marL")?.toLongOrNull()?.let(::emuToPt)
        val indent = pPr.attr("indent")?.toLongOrNull()?.let(::emuToPt)
        val defRPr = pPr.child("defRPr")
        val sz = defRPr?.attrFloat("sz", 0f)?.takeIf { it > 0f }?.div(100f)
        val bold = parseBoolAttr(defRPr, "b")
        val italic = parseBoolAttr(defRPr, "i")
        val uAttr = defRPr?.attr("u")
        val underline = if (uAttr != null) uAttr != "none" else null
        val color = PptxColorUtils.resolveColor(defRPr?.child("solidFill"), theme.colors, colorMap)
        val fontFamily = defRPr?.child("latin")?.attr("typeface")
        val bulletChar = pPr.child("buChar")?.attr("char")
        val bulletAutoNum = pPr.child("buAutoNum") != null
        val bulletNone = pPr.child("buNone") != null
        val bulletColor = PptxColorUtils.resolveColor(pPr.child("buClr"), theme.colors, colorMap)

        return LevelStyle(
            alignment = alignment,
            marginLeftPt = marL,
            indentPt = indent,
            spaceBeforePt = parseSpacing(pPr.child("spcBef")),
            spaceAfterPt = parseSpacing(pPr.child("spcAft")),
            lineSpacingMult = parseLineSpacing(pPr.child("lnSpc")),
            bulletChar = bulletChar,
            bulletAutoNum = bulletAutoNum,
            bulletNone = bulletNone,
            bulletColor = bulletColor,
            fontSizePt = sz,
            bold = bold,
            italic = italic,
            underline = underline,
            color = color,
            fontFamily = fontFamily
        )
    }

    private fun mergeLevelStyles(vararg layers: Map<Int, LevelStyle>?): Map<Int, LevelStyle> {
        val out = HashMap<Int, LevelStyle>()
        for (lvl in 0..8) {
            var cur = LevelStyle()
            for (layer in layers) {
                val s = layer?.get(lvl) ?: continue
                cur = LevelStyle(
                    alignment = s.alignment ?: cur.alignment,
                    marginLeftPt = s.marginLeftPt ?: cur.marginLeftPt,
                    indentPt = s.indentPt ?: cur.indentPt,
                    spaceBeforePt = s.spaceBeforePt ?: cur.spaceBeforePt,
                    spaceAfterPt = s.spaceAfterPt ?: cur.spaceAfterPt,
                    lineSpacingMult = s.lineSpacingMult ?: cur.lineSpacingMult,
                    bulletChar = s.bulletChar ?: cur.bulletChar,
                    bulletAutoNum = s.bulletAutoNum || cur.bulletAutoNum,
                    bulletNone = s.bulletNone || cur.bulletNone,
                    bulletColor = s.bulletColor ?: cur.bulletColor,
                    fontSizePt = s.fontSizePt ?: cur.fontSizePt,
                    bold = s.bold ?: cur.bold,
                    italic = s.italic ?: cur.italic,
                    underline = s.underline ?: cur.underline,
                    color = s.color ?: cur.color,
                    fontFamily = s.fontFamily ?: cur.fontFamily
                )
            }
            if (cur != LevelStyle()) out[lvl] = cur
        }
        return out
    }

    private fun parseBackground(
        bgNode: XmlNode?,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideFill? {
        bgNode ?: return null
        val bgPr = bgNode.child("bgPr")
        if (bgPr != null) {
            return parseFillElement(bgPr, rels, theme, colorMap)
        }
        val bgRef = bgNode.child("bgRef")
        if (bgRef != null) {
            val phClr = PptxColorUtils.resolveColor(bgRef, theme.colors, colorMap)
            val idx = bgRef.attrInt("idx", 0)
            // bgRef idx 1001.. refer into theme bgFillStyleLst; simplest accurate fallback is phClr solid fill
            if (phClr != null) {
                return SlideFill.Solid(phClr)
            }
            if (idx in 1..theme.fillStyles.size) {
                return parseFillNode(theme.fillStyles[idx - 1], rels, theme, colorMap, phClr)
            }
        }
        return null
    }

    private fun parseShapeFill(
        spPr: XmlNode?,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideFill? {
        spPr ?: return null
        if (spPr.child("noFill") != null) return null
        return parseFillElement(spPr, rels, theme, colorMap)
    }

    private fun parseFillElement(
        container: XmlNode?,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        phClrOverride: Int? = null
    ): SlideFill? {
        container ?: return null
        for (child in container.children) {
            val f = parseFillNode(child, rels, theme, colorMap, phClrOverride)
            if (f != null) return f
        }
        return null
    }

    private fun parseFillNode(
        node: XmlNode,
        rels: Map<String, RelTarget>,
        theme: ThemeData,
        colorMap: Map<String, String>,
        phClrOverride: Int? = null
    ): SlideFill? {
        return when (node.name) {
            "solidFill" -> {
                PptxColorUtils.resolveColor(node, theme.colors, colorMap, phClrOverride)?.let { SlideFill.Solid(it) }
            }
            "gradFill" -> {
                val gsList = node.child("gsLst")?.children("gs").orEmpty()
                if (gsList.size >= 2) {
                    val sorted = gsList.sortedBy { it.attrFloat("pos", 0f) }
                    val colors = IntArray(sorted.size) { idx ->
                        PptxColorUtils.resolveColor(sorted[idx], theme.colors, colorMap, phClrOverride) ?: Color.WHITE
                    }
                    val positions = FloatArray(sorted.size) { idx ->
                        (sorted[idx].attrFloat("pos", 0f) / 100000f).coerceIn(0f, 1f)
                    }
                    val pathNode = node.child("path")
                    if (pathNode != null) {
                        SlideFill.RadialGradient(colors, positions)
                    } else {
                        val angleDeg = (node.child("lin")?.attrFloat("ang", 0f) ?: 0f) / 60000f
                        SlideFill.LinearGradient(angleDeg, colors, positions)
                    }
                } else if (gsList.size == 1) {
                    PptxColorUtils.resolveColor(gsList[0], theme.colors, colorMap, phClrOverride)?.let { SlideFill.Solid(it) }
                } else null
            }
            "blipFill" -> {
                val rId = node.child("blip")?.attr("embed") ?: return null
                val rel = rels[rId] ?: return null
                if (rel.isExternal) return null
                val srcRectNode = node.child("srcRect")
                val srcRect = if (srcRectNode != null) {
                    RectF(
                        srcRectNode.attrFloat("l") / 100000f,
                        srcRectNode.attrFloat("t") / 100000f,
                        1f - (srcRectNode.attrFloat("r") / 100000f),
                        1f - (srcRectNode.attrFloat("b") / 100000f)
                    )
                } else null
                SlideFill.Image(rel.target, srcRect, tile = node.child("tile") != null)
            }
            "pattFill" -> {
                PptxColorUtils.resolveColor(node.child("bgClr"), theme.colors, colorMap, phClrOverride)
                    ?.let { SlideFill.Solid(it) }
                    ?: PptxColorUtils.resolveColor(node.child("fgClr"), theme.colors, colorMap, phClrOverride)
                        ?.let { SlideFill.Solid(it) }
            }
            else -> null
        }
    }

    private fun parseStyleFillRef(
        fillRef: XmlNode?,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideFill? {
        fillRef ?: return null
        val idx = fillRef.attrInt("idx", 0)
        if (idx == 0) return null
        val phClr = PptxColorUtils.resolveColor(fillRef, theme.colors, colorMap) ?: return null
        return SlideFill.Solid(phClr)
    }

    private fun parseStyleLineRef(
        lnRef: XmlNode?,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideStroke? {
        lnRef ?: return null
        val idx = lnRef.attrInt("idx", 0)
        if (idx == 0) return null
        val phClr = PptxColorUtils.resolveColor(lnRef, theme.colors, colorMap) ?: return null
        return SlideStroke(color = phClr, widthPt = 1f)
    }

    private fun parseStyleFontRefColor(
        fontRef: XmlNode?,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): Int? {
        fontRef ?: return null
        return PptxColorUtils.resolveColor(fontRef, theme.colors, colorMap)
    }

    private fun parseLine(
        lnNode: XmlNode?,
        theme: ThemeData,
        colorMap: Map<String, String>
    ): SlideStroke? {
        lnNode ?: return null
        if (lnNode.child("noFill") != null) return null
        val color = PptxColorUtils.resolveColor(lnNode.child("solidFill"), theme.colors, colorMap)
            ?: PptxColorUtils.resolveColor(lnNode.path("gradFill", "gsLst", "gs"), theme.colors, colorMap)
            ?: return null
        val wEmu = lnNode.attrLong("w", 12700L)
        val widthPt = emuToPt(wEmu).coerceAtLeast(0.5f)
        val dash = when (lnNode.child("prstDash")?.attr("val")) {
            "dash", "sysDash" -> DashStyle.DASH
            "dot", "sysDot" -> DashStyle.DOT
            "dashDot", "sysDashDot" -> DashStyle.DASH_DOT
            "lgDash", "lgDashDot" -> DashStyle.LONG_DASH
            else -> DashStyle.SOLID
        }
        val headArrow = parseArrow(lnNode.child("headEnd")?.attr("type"))
        val tailArrow = parseArrow(lnNode.child("tailEnd")?.attr("type"))
        return SlideStroke(color, widthPt, dash, headArrow, tailArrow)
    }

    private fun parseArrow(type: String?): ArrowType = when (type) {
        "triangle" -> ArrowType.TRIANGLE
        "stealth" -> ArrowType.STEALTH
        "diamond" -> ArrowType.DIAMOND
        "oval" -> ArrowType.OVAL
        "arrow" -> ArrowType.OPEN
        else -> ArrowType.NONE
    }

    private fun parseXfrm(xfrm: XmlNode?): Xfrm? {
        xfrm ?: return null
        val off = xfrm.child("off") ?: return null
        val ext = xfrm.child("ext") ?: return null
        val x = emuToPt(off.attrLong("x", 0L))
        val y = emuToPt(off.attrLong("y", 0L))
        val w = emuToPt(ext.attrLong("cx", 0L))
        val h = emuToPt(ext.attrLong("cy", 0L))
        val rot = xfrm.attrFloat("rot", 0f) / 60000f
        val flipH = xfrm.attr("flipH") == "1"
        val flipV = xfrm.attr("flipV") == "1"

        val chOff = xfrm.child("chOff")
        val chExt = xfrm.child("chExt")
        val childBounds = if (chOff != null && chExt != null) {
            val cx = emuToPt(chOff.attrLong("x", 0L))
            val cy = emuToPt(chOff.attrLong("y", 0L))
            val cw = emuToPt(chExt.attrLong("cx", 0L))
            val ch = emuToPt(chExt.attrLong("cy", 0L))
            RectF(cx, cy, cx + cw, cy + ch)
        } else null

        return Xfrm(
            bounds = RectF(x, y, x + w, y + h),
            rotationDeg = rot,
            flipH = flipH,
            flipV = flipV,
            childBounds = childBounds
        )
    }

    private fun parseAdjValues(prstGeom: XmlNode?): Map<String, Float> {
        val avLst = prstGeom?.child("avLst") ?: return emptyMap()
        val map = HashMap<String, Float>()
        for (gd in avLst.children("gd")) {
            val name = gd.attr("name") ?: continue
            val fmla = gd.attr("fmla") ?: continue
            if (fmla.startsWith("val ")) {
                fmla.removePrefix("val ").trim().toFloatOrNull()?.let { map[name] = it }
            }
        }
        return map
    }

    private fun parseCustomGeom(
        custGeom: XmlNode,
        bounds: RectF
    ): List<Pair<Pair<Float, Float>, List<PathCmd>>>? {
        val pathLst = custGeom.child("pathLst") ?: return null
        val result = mutableListOf<Pair<Pair<Float, Float>, List<PathCmd>>>()
        for (p in pathLst.children("path")) {
            val pw = p.attrFloat("w", bounds.width().coerceAtLeast(1f))
            val ph = p.attrFloat("h", bounds.height().coerceAtLeast(1f))
            val cmds = mutableListOf<PathCmd>()
            for (c in p.children) {
                when (c.name) {
                    "moveTo" -> c.child("pt")?.let {
                        cmds.add(PathCmd.MoveTo(it.attrFloat("x"), it.attrFloat("y")))
                    }
                    "lnTo" -> c.child("pt")?.let {
                        cmds.add(PathCmd.LineTo(it.attrFloat("x"), it.attrFloat("y")))
                    }
                    "cubicBezTo" -> {
                        val pts = c.children("pt")
                        if (pts.size >= 3) {
                            cmds.add(
                                PathCmd.CubicTo(
                                    pts[0].attrFloat("x"), pts[0].attrFloat("y"),
                                    pts[1].attrFloat("x"), pts[1].attrFloat("y"),
                                    pts[2].attrFloat("x"), pts[2].attrFloat("y")
                                )
                            )
                        }
                    }
                    "quadBezTo" -> {
                        val pts = c.children("pt")
                        if (pts.size >= 2) {
                            cmds.add(
                                PathCmd.QuadTo(
                                    pts[0].attrFloat("x"), pts[0].attrFloat("y"),
                                    pts[1].attrFloat("x"), pts[1].attrFloat("y")
                                )
                            )
                        }
                    }
                    "close" -> cmds.add(PathCmd.Close)
                }
            }
            if (cmds.isNotEmpty()) {
                result.add((pw to ph) to cmds)
            }
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private fun parseTheme(zip: ZipFile, themePath: String): ThemeData {
        val node = readXml(zip, themePath)
            ?: return ThemeData(DEFAULT_THEME_COLORS, null, null, emptyList(), emptyList())
        val themeElems = node.child("themeElements")
        val colors = HashMap(DEFAULT_THEME_COLORS)
        val clrScheme = themeElems?.child("clrScheme")
        if (clrScheme != null) {
            for (c in clrScheme.children) {
                val resolved = PptxColorUtils.resolveColor(c, colors, emptyMap())
                if (resolved != null) {
                    colors[c.name] = resolved
                }
            }
        }
        val fontScheme = themeElems?.child("fontScheme")
        val majorFont = fontScheme?.path("majorFont", "latin")?.attr("typeface")
        val minorFont = fontScheme?.path("minorFont", "latin")?.attr("typeface")
        val fmtScheme = themeElems?.child("fmtScheme")
        val fillStyles = fmtScheme?.child("fillStyleLst")?.children.orEmpty()
        val lineStyles = fmtScheme?.child("lnStyleLst")?.children.orEmpty()
        return ThemeData(colors, majorFont, minorFont, fillStyles, lineStyles)
    }

    private fun parseColorMap(clrMap: XmlNode?): Map<String, String>? {
        clrMap ?: return null
        if (clrMap.attrs.isEmpty()) return null
        val out = HashMap(DEFAULT_COLOR_MAP)
        for ((k, v) in clrMap.attrs) {
            out[k] = v
        }
        return out
    }

    private fun parseClrMapOverride(ovr: XmlNode?): Map<String, String>? {
        ovr ?: return null
        val overrideMap = ovr.child("overrideClrMapping") ?: return null
        return parseColorMap(overrideMap)
    }

    private fun extractSlideText(slideNode: XmlNode, slideIndex: Int): Pair<String, String> {
        var title = ""
        val body = StringBuilder()
        val spTree = slideNode.path("cSld", "spTree") ?: return "Slide ${slideIndex + 1}" to ""

        fun visitShapes(node: XmlNode) {
            for (child in node.children) {
                when (child.name) {
                    "sp" -> {
                        val phType = child.path("nvSpPr", "nvPr", "ph")?.attr("type")
                        val isTitlePh = phType == "title" || phType == "ctrTitle"
                        val text = collectShapeText(child.child("txBody"))
                        if (text.isNotBlank()) {
                            if (isTitlePh && title.isEmpty()) {
                                title = text
                            } else if (title.isEmpty()) {
                                title = text
                            } else {
                                body.append(text).append('\n')
                            }
                        }
                    }
                    "grpSp" -> visitShapes(child)
                    "graphicFrame" -> {
                        val labels = mutableListOf<String>()
                        collectAllTextNodes(child, labels)
                        if (labels.isNotEmpty()) {
                            body.append(labels.joinToString(" ")).append('\n')
                        }
                    }
                }
            }
        }
        visitShapes(spTree)
        val cleanTitle = title.ifBlank { "Slide ${slideIndex + 1}" }.replace('\n', ' ').trim()
        return cleanTitle to body.toString().trim()
    }

    private fun collectShapeText(txBody: XmlNode?): String {
        txBody ?: return ""
        val sb = StringBuilder()
        for (p in txBody.children("p")) {
            val line = StringBuilder()
            for (c in p.children) {
                if (c.name == "r" || c.name == "fld") {
                    line.append(c.child("t")?.text.orEmpty())
                } else if (c.name == "br") {
                    line.append(' ')
                }
            }
            val t = line.toString().trim()
            if (t.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(t)
            }
        }
        return sb.toString().trim()
    }

    private fun parseNotesText(zip: ZipFile, notesPath: String): String {
        val node = readXml(zip, notesPath) ?: return ""
        val spTree = node.path("cSld", "spTree") ?: return ""
        val sb = StringBuilder()
        for (sp in spTree.children("sp")) {
            val phType = sp.path("nvSpPr", "nvPr", "ph")?.attr("type")
            if (phType == "sldNum" || phType == "dt" || phType == "hdr" || phType == "ftr" || phType == "sldImg") {
                continue
            }
            val txt = collectShapeText(sp.child("txBody"))
            if (txt.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(txt)
            }
        }
        return sb.toString().trim()
    }

    private fun collectAllTextNodes(node: XmlNode?, out: MutableList<String>) {
        node ?: return
        if (node.name == "t" && node.text.isNotBlank()) {
            out.add(node.text.trim())
            return
        }
        for (c in node.children) {
            collectAllTextNodes(c, out)
        }
    }

    private fun readXml(zip: ZipFile, path: String): XmlNode? {
        val entry = zip.getEntry(path) ?: return null
        return zip.getInputStream(entry).use { XmlNode.parse(it) }
    }

    private fun readRels(zip: ZipFile, partPath: String): Map<String, RelTarget> {
        val slash = partPath.lastIndexOf('/')
        val dir = if (slash >= 0) partPath.substring(0, slash + 1) else ""
        val file = if (slash >= 0) partPath.substring(slash + 1) else partPath
        val relsPath = "${dir}_rels/$file.rels"
        val node = readXml(zip, relsPath) ?: return emptyMap()

        val map = HashMap<String, RelTarget>()
        for (rel in node.children("Relationship")) {
            val id = rel.attr("Id") ?: continue
            val type = rel.attr("Type") ?: ""
            val rawTarget = rel.attr("Target") ?: continue
            val isExternal = rel.attr("TargetMode").equals("External", ignoreCase = true)
            val resolved = if (isExternal) rawTarget else resolveZipPath(dir, rawTarget)
            map[id] = RelTarget(type, resolved, isExternal)
        }
        return map
    }

    internal fun resolveZipPath(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val combined = "$baseDir$target"
        val parts = combined.split('/')
        val stack = ArrayDeque<String>()
        for (part in parts) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    private fun findFirstEntry(zip: ZipFile, prefix: String, suffix: String): String? {
        val e = zip.entries()
        while (e.hasMoreElements()) {
            val name = e.nextElement().name
            if (name.startsWith(prefix) && name.endsWith(suffix)) return name
        }
        return null
    }

    private fun parseBoolAttr(node: XmlNode?, key: String): Boolean? {
        val v = node?.attr(key) ?: return null
        return v == "1" || v.equals("true", ignoreCase = true)
    }

    private fun parseSpacing(spcNode: XmlNode?): Float? {
        spcNode ?: return null
        val pts = spcNode.child("spcPts")?.attrFloat("val", -1f)
        if (pts != null && pts >= 0f) return pts / 100f
        return null
    }

    private fun parseLineSpacing(lnSpcNode: XmlNode?): Float? {
        lnSpcNode ?: return null
        val pct = lnSpcNode.child("spcPct")?.attrFloat("val", -1f)
        if (pct != null && pct > 0f) return (pct / 100000f).coerceIn(0.6f, 3.0f)
        return null
    }

    private fun normalizeBulletChar(ch: String): String {
        if (ch.isEmpty()) return "•"
        val code = ch[0].code
        return when (code) {
            0xF0B7, 0xF0A7, 0xF075 -> "•"
            0xF0D8, 0xF0E8 -> "▸"
            0xF0FC -> "✓"
            0xF0A8 -> "▪"
            else -> ch
        }
    }

    private fun blendColors(c1: Int, c2: Int, ratioC2: Float): Int {
        val ratioC1 = 1f - ratioC2
        val r = (Color.red(c1) * ratioC1 + Color.red(c2) * ratioC2).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * ratioC1 + Color.green(c2) * ratioC2).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * ratioC1 + Color.blue(c2) * ratioC2).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
