package com.linkecosystem.linkviewer.utils.ppt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LegacyPptParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesBinaryOle2PptAndRendersSlide() {
        val pptStream = buildSamplePptStream()
        val oleBytes = wrapInOle2("PowerPoint Document", pptStream)
        val file = tempFolder.newFile("legacy.ppt")
        file.writeBytes(oleBytes)

        val parsed = LegacyPptParser.parse(file)
        assertFalse(parsed.isEncrypted)
        assertEquals(720f, parsed.slideWidthPt, 0.5f)
        assertEquals(540f, parsed.slideHeightPt, 0.5f)
        assertEquals(1, parsed.slides.size)
        assertEquals("Legacy Title", parsed.slides[0].title)

        val renderer = PowerPointCanvasRenderer(parsed)
        val bmp = renderer.renderSlideToBitmap(0, 720, 540)
        assertNotNull(bmp)
        assertEquals(720, bmp!!.width)
        assertEquals(540, bmp.height)
        renderer.close()
    }

    private fun rec(ver: Int, inst: Int, type: Int, body: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(((ver and 0xF) or ((inst and 0xFFF) shl 4)).toShort())
        bb.putShort(type.toShort())
        bb.putInt(body.size)
        bb.put(body)
        return bb.array()
    }

    private fun buildSamplePptStream(): ByteArray {
        // DocumentAtom (1001): 5760 x 4320 master units = 720 x 540 pt
        val docAtomBody = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(5760)
            putInt(4320)
        }.array()
        val docRec = rec(0xF, 0, 1000, rec(0x1, 0, 1001, docAtomBody))

        // Slide -> PPDrawing (1036) -> DgContainer (0xF002) -> SpgrContainer (0xF003) -> SpContainer (0xF004)
        val spBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(1025)
            putInt(0x0A00) // non-group shape
        }.array()
        val anchorBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(400)  // top
            putShort(400)  // left
            putShort(5360) // right
            putShort(1200) // bottom
        }.array()
        val textHdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
        val textChars = "Legacy Title".toByteArray(Charsets.UTF_16LE)
        val textbox = rec(0xF, 0, 0xF00D, concat(rec(0, 0, 3999, textHdr), rec(0, 0, 4000, textChars)))

        val spContainer = rec(
            0xF, 0, 0xF004,
            concat(
                rec(0x2, 202, 0xF00A, spBody),
                rec(0x0, 0, 0xF010, anchorBody),
                textbox
            )
        )
        val spgrContainer = rec(0xF, 0, 0xF003, spContainer)
        val dgContainer = rec(0xF, 0, 0xF002, spgrContainer)
        val ppDrawing = rec(0xF, 0, 1036, dgContainer)
        val slideRec = rec(0xF, 0, 1006, ppDrawing)

        return concat(docRec, slideRec)
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (a in arrays) out.write(a)
        return out.toByteArray()
    }

    private fun wrapInOle2(streamName: String, streamBytes: ByteArray): ByteArray {
        val sectorSize = 512
        val streamSectors = (streamBytes.size + sectorSize - 1) / sectorSize
        // Sector 0 = FAT, Sector 1 = Directory, Sectors 2..(2+streamSectors-1) = stream
        val totalSectors = 2 + streamSectors
        val out = ByteArray((1 + totalSectors) * sectorSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        // OLE2 header (sector -1)
        val magic = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        bb.position(0)
        bb.put(magic)
        bb.putShort(0x18, 0x003E.toShort())
        bb.putShort(0x1A, 0x0003.toShort())
        bb.putShort(0x1C, 0xFFFE.toShort())
        bb.putShort(0x1E, 9.toShort()) // 512 bytes
        bb.putShort(0x20, 6.toShort()) // 64 bytes
        bb.putInt(0x2C, 1) // 1 FAT sector
        bb.putInt(0x30, 1) // Directory starts at sector 1
        bb.putInt(0x38, 0) // miniCutoff = 0 so stream uses regular FAT
        bb.putInt(0x3C, -2) // no miniFAT
        bb.putInt(0x44, -2) // no DIFAT
        for (i in 0 until 109) {
            bb.putInt(0x4C + i * 4, if (i == 0) 0 else -1)
        }

        // FAT in sector 0 (offset 512)
        val fatOff = sectorSize
        bb.putInt(fatOff, -3) // sector 0 = FATSECT
        bb.putInt(fatOff + 4, -2) // sector 1 = ENDOFCHAIN (Directory)
        for (i in 0 until streamSectors) {
            val sect = 2 + i
            bb.putInt(fatOff + sect * 4, if (i == streamSectors - 1) -2 else sect + 1)
        }
        for (i in totalSectors until 128) {
            bb.putInt(fatOff + i * 4, -1)
        }

        // Directory in sector 1 (offset 1024)
        val dirOff = 2 * sectorSize
        // Entry 0: Root Entry
        writeDirEntry(bb, dirOff, "Root Entry", 5, -2, 0)
        // Entry 1: Stream
        writeDirEntry(bb, dirOff + 128, streamName, 2, 2, streamBytes.size)

        // Stream data starting at sector 2 (offset 1536)
        System.arraycopy(streamBytes, 0, out, 3 * sectorSize, streamBytes.size)
        return out
    }

    private fun writeDirEntry(bb: ByteBuffer, off: Int, name: String, type: Int, startSect: Int, size: Int) {
        val nameBytes = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
        for (i in nameBytes.indices) bb.put(off + i, nameBytes[i])
        bb.putShort(off + 0x40, nameBytes.size.toShort())
        bb.put(off + 0x42, type.toByte())
        bb.putInt(off + 0x74, startSect)
        bb.putInt(off + 0x78, size)
    }
}
