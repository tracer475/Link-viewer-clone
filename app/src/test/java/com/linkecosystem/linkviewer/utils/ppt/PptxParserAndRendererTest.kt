package com.linkecosystem.linkviewer.utils.ppt

import com.linkecosystem.linkviewer.data.model.DocumentType
import com.linkecosystem.linkviewer.ui.reader.PptxDocumentRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PptxParserAndRendererTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesOrderedSlidesMasterInheritanceNotesAndRendersBitmap() = runBlocking {
        val pptxFile = tempFolder.newFile("sample.pptx")
        writeSamplePptx(pptxFile)

        val parsed = PptxParser.parse(pptxFile)
        assertFalse(parsed.isEncrypted)
        assertEquals(960f, parsed.slideWidthPt, 0.5f)
        assertEquals(540f, parsed.slideHeightPt, 0.5f)
        assertEquals(2, parsed.slides.size)

        // Verify slide order follows presentation.xml sldIdLst (slide2 first, slide1 second)
        assertEquals("First Ordered Slide", parsed.slides[0].title)
        assertEquals("Second Ordered Slide", parsed.slides[1].title)
        assertEquals("Remember to explain the chart.", parsed.slides[0].speakerNotes)

        // Verify placeholder bounds inherited from layout
        val titleShape = parsed.slides[0].elements.filterIsInstance<SlideElement.ShapeElement>().firstOrNull()
        assertNotNull(titleShape)
        assertTrue(titleShape!!.bounds.width() > 100f)

        val renderer = PptxDocumentRenderer(RuntimeEnvironment.getApplication(), pptxFile)
        renderer.initialize()
        assertEquals(DocumentType.PPTX, renderer.documentType)
        assertEquals(2, renderer.pageCount)

        val bmp = renderer.renderPage(0, 960, 540)
        assertNotNull(bmp)
        assertEquals(960, bmp!!.width)
        assertEquals(540, bmp.height)

        val matches = renderer.search("Ordered")
        assertEquals(2, matches.size)
        assertTrue(matches[0].isTitleMatch)

        val noteMatches = renderer.search("explain the chart")
        assertEquals(1, noteMatches.size)
        assertEquals(0, noteMatches[0].pageIndex)

        renderer.close()
    }

    private fun writeSamplePptx(target: File) {
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            fun put(path: String, xml: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(xml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            put(
                "ppt/presentation.xml",
                """
                <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <p:sldIdLst>
                    <p:sldId id="256" r:id="rId2"/>
                    <p:sldId id="257" r:id="rId1"/>
                  </p:sldIdLst>
                  <p:sldSz cx="12192000" cy="6858000"/>
                </p:presentation>
                """.trimIndent()
            )
            put(
                "ppt/_rels/presentation.xml.rels",
                """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
                  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide2.xml"/>
                </Relationships>
                """.trimIndent()
            )
            put(
                "ppt/theme/theme1.xml",
                """
                <a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <a:themeElements>
                    <a:clrScheme name="Custom">
                      <a:dk1><a:srgbClr val="111111"/></a:dk1>
                      <a:lt1><a:srgbClr val="FFFFFF"/></a:lt1>
                      <a:accent1><a:srgbClr val="FF6600"/></a:accent1>
                    </a:clrScheme>
                  </a:themeElements>
                </a:theme>
                """.trimIndent()
            )
            put(
                "ppt/slideMasters/slideMaster1.xml",
                """
                <p:sldMaster xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                             xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld>
                    <p:spTree>
                      <p:sp>
                        <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                        <p:spPr><a:xfrm><a:off x="609600" y="381000"/><a:ext cx="10972800" cy="1143000"/></a:xfrm></p:spPr>
                      </p:sp>
                    </p:spTree>
                  </p:cSld>
                  <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1"/>
                </p:sldMaster>
                """.trimIndent()
            )
            put(
                "ppt/slideMasters/_rels/slideMaster1.xml.rels",
                """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
                </Relationships>
                """.trimIndent()
            )
            put(
                "ppt/slideLayouts/slideLayout1.xml",
                """
                <p:sldLayout xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
                  <p:cSld><p:spTree/></p:cSld>
                </p:sldLayout>
                """.trimIndent()
            )
            put(
                "ppt/slideLayouts/_rels/slideLayout1.xml.rels",
                """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
                </Relationships>
                """.trimIndent()
            )
            put(
                "ppt/slides/slide2.xml",
                """
                <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                       xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld>
                    <p:spTree>
                      <p:sp>
                        <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                        <p:txBody>
                          <a:bodyPr/>
                          <a:p><a:r><a:rPr sz="3200" b="1"><a:solidFill><a:schemeClr val="accent1"/></a:solidFill></a:rPr><a:t>First Ordered Slide</a:t></a:r></a:p>
                        </p:txBody>
                      </p:sp>
                    </p:spTree>
                  </p:cSld>
                </p:sld>
                """.trimIndent()
            )
            put(
                "ppt/slides/_rels/slide2.xml.rels",
                """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
                  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
                </Relationships>
                """.trimIndent()
            )
            put(
                "ppt/slides/slide1.xml",
                """
                <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                       xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld>
                    <p:spTree>
                      <p:sp>
                        <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                        <p:txBody><a:bodyPr/><a:p><a:r><a:t>Second Ordered Slide</a:t></a:r></a:p></p:txBody>
                      </p:sp>
                    </p:spTree>
                  </p:cSld>
                </p:sld>
                """.trimIndent()
            )
            put(
                "ppt/slides/_rels/slide1.xml.rels",
                """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
                </Relationships>
                """.trimIndent()
            )
            put(
                "ppt/notesSlides/notesSlide1.xml",
                """
                <p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                         xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld>
                    <p:spTree>
                      <p:sp>
                        <p:nvSpPr><p:cNvPr id="3" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr>
                        <p:txBody><a:bodyPr/><a:p><a:r><a:t>Remember to explain the chart.</a:t></a:r></a:p></p:txBody>
                      </p:sp>
                    </p:spTree>
                  </p:cSld>
                </p:notes>
                """.trimIndent()
            )
        }
    }
}
