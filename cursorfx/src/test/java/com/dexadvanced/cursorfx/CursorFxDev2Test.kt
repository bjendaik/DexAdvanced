package com.dexadvanced.cursorfx

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CursorFxDev2Test {

    // ---- 1. Windows .cur binary decoder tests ----

    @Test
    fun curDecoderParses32BppDibWithAlphaAndHotspot() {
        val cur = buildSyntheticCur32Bpp(width = 4, height = 4, hotspotX = 2, hotspotY = 1)
        val headers = WindowsCurDecoder.parseHeaders(cur)
        assertEquals(1, headers.size)
        assertEquals(4, headers[0].width)
        assertEquals(4, headers[0].height)
        assertEquals(2, headers[0].hotspotX)
        assertEquals(1, headers[0].hotspotY)
        assertFalse(headers[0].isPng)

        val decoded = WindowsCurDecoder.decodeDibPixels(cur, headers[0])
        assertEquals(4, decoded.width)
        assertEquals(4, decoded.height)
        assertEquals(2f, decoded.hotspotX, 0.001f)
        assertEquals(1f, decoded.hotspotY, 0.001f)
        // Top-left pixel (0,0) in our bottom-up DIB is solid neon green 0xFF39FF14
        assertEquals(0xFF39FF14.toInt(), decoded.argbPixels[0])
        // Bottom-right pixel (3,3) is fully transparent 0x00000000
        assertEquals(0x00000000, decoded.argbPixels[15])
    }

    @Test
    fun curDecoderAppliesAndMaskFor24BppDib() {
        val cur = buildSyntheticCur24BppWithAndMask(width = 2, height = 2, hotspotX = 1, hotspotY = 0)
        val headers = WindowsCurDecoder.parseHeaders(cur)
        val decoded = WindowsCurDecoder.decodeDibPixels(cur, headers[0])
        // (0,0) mask bit=0 -> opaque red; (1,0) mask bit=1 -> transparent
        assertEquals(0xFFFF0000.toInt(), decoded.argbPixels[0])
        assertEquals(0x00000000, decoded.argbPixels[1])
    }

    @Test
    fun curDecoderSelectsBestResolutionFromMultiSizePack() {
        val entries = listOf(
            WindowsCurDecoder.CurEntryHeader(0, 32, 32, 0, 0, 100, 54, isPng = false, bitCount = 32),
            WindowsCurDecoder.CurEntryHeader(1, 64, 64, 4, 4, 200, 154, isPng = true, bitCount = 32),
            WindowsCurDecoder.CurEntryHeader(2, 128, 128, 8, 8, 400, 354, isPng = true, bitCount = 32),
        )
        val best64 = WindowsCurDecoder.selectBestEntry(entries, preferredSizePx = 64)
        assertEquals(64, best64.width)
        assertEquals(4, best64.hotspotX)

        val best96 = WindowsCurDecoder.selectBestEntry(entries, preferredSizePx = 96)
        assertEquals(128, best96.width)
    }

    // ---- 2. Windows .ani RIFF ACON decoder tests ----

    @Test
    fun aniDecoderParsesHeaderSequenceRatesInfoAndFrames() {
        val frame0 = buildSyntheticCur32Bpp(4, 4, hotspotX = 1, hotspotY = 1)
        val frame1 = buildSyntheticCur32Bpp(4, 4, hotspotX = 2, hotspotY = 2)
        val ani = buildSyntheticAni(
            frames = listOf(frame0, frame1),
            seq = intArrayOf(0, 1, 0),
            ratesJiffies = intArrayOf(6, 12, 6),
            title = "Neon Pulse",
            author = "DexAdvanced",
        )
        val parsed = WindowsAniDecoder.parseContainer(ani)
        assertEquals("Neon Pulse", parsed.title)
        assertEquals("DexAdvanced", parsed.author)
        assertEquals(2, parsed.rawIconFrames.size)
        assertEquals(listOf(0, 1, 0), parsed.stepFrameIndices)
        assertEquals(listOf(100L, 200L, 100L), parsed.stepDurationsMs)

        // Verify system FPS cap never drops below 1000 / maxFps.
        assertEquals(100L, WindowsAniDecoder.systemStepDurationMs(33L, maxFps = 10))
        assertEquals(200L, WindowsAniDecoder.systemStepDurationMs(200L, maxFps = 10))
    }

    // ---- 3. Hotspot scaling & rotation math tests ----

    @Test
    fun hotspotScalesProportionallyAndRotatesAccurately() {
        val base = CursorAppearanceConfig(
            sizePx = 64,
            keepAspectRatio = true,
            hotspotNormX = 0.25f,
            hotspotNormY = 0.5f,
            rotationDegrees = 0f,
        )
        val m64 = CursorGeometryMath.computeMetrics(64, 64, base)
        assertEquals(64, m64.widthPx)
        assertEquals(64, m64.heightPx)
        assertEquals(0.25f * 63f, m64.hotspotX, 0.01f)
        assertEquals(0.5f * 63f, m64.hotspotY, 0.01f)

        val m128 = CursorGeometryMath.computeMetrics(64, 64, base.copy(sizePx = 128))
        assertEquals(128, m128.widthPx)
        assertEquals(0.25f * 127f, m128.hotspotX, 0.01f)
        assertEquals(0.5f * 127f, m128.hotspotY, 0.01f)

        // Rotate tip at top-center (0.5, 0.0) clockwise by 90 deg -> moves to right-center (1.0, 0.5).
        val mRot90 = CursorGeometryMath.computeMetrics(
            64,
            64,
            base.copy(sizePx = 64, hotspotNormX = 0.5f, hotspotNormY = 0f, rotationDegrees = 90f),
        )
        assertEquals(63f, mRot90.hotspotX, 0.1f)
        assertEquals(31.5f, mRot90.hotspotY, 0.1f)

        // Unlocked aspect ratio adjusts width & height independently while keeping hotspot inside bounds.
        val mStretch = CursorGeometryMath.computeMetrics(
            64,
            64,
            base.copy(sizePx = 64, keepAspectRatio = false, widthScale = 1.5f, heightScale = 0.5f),
        )
        assertEquals(96, mStretch.widthPx)
        assertEquals(32, mStretch.heightPx)
        assertTrue(mStretch.hotspotX in 0f..95f)
        assertTrue(mStretch.hotspotY in 0f..31f)
    }

    // ---- 4. Cursor Scheme & INF / THEME parser tests ----

    @Test
    fun infAndThemeParsersMapWindowsRolesPassively() {
        val inf = """
            [Version]
            signature="${'$'}CHICAGO${'$'}"

            [Scheme.Reg]
            HKCU,"Control Panel\Cursors\Schemes","%SCHEME_NAME%",,"%10%\%CUR_DIR%\%pointer%,%10%\%CUR_DIR%\%help%,%10%\%CUR_DIR%\%work%,%10%\%CUR_DIR%\%busy%,%10%\%CUR_DIR%\%cross%,%10%\%CUR_DIR%\%text%,,%10%\%CUR_DIR%\%unavailiable%,%10%\%CUR_DIR%\%vert%,%10%\%CUR_DIR%\%horz%,%10%\%CUR_DIR%\%dgn1%,%10%\%CUR_DIR%\%dgn2%,%10%\%CUR_DIR%\%move%,,%10%\%CUR_DIR%\%link%"

            [Strings]
            SCHEME_NAME = "Aero Neon"
            CUR_DIR = "Cursors\AeroNeon"
            pointer = "normal.cur"
            help = "help.cur"
            work = "working.ani"
            busy = "busy.ani"
            cross = "precision.cur"
            text = "beam.cur"
            unavailiable = "no.cur"
            vert = "ns.cur"
            horz = "ew.cur"
            dgn1 = "nwse.cur"
            dgn2 = "nesw.cur"
            move = "move.cur"
            link = "hand.cur"
        """.trimIndent()

        val parsedInf = WindowsInfThemeParser.parseInf(inf)
        assertEquals("Aero Neon", parsedInf.schemeName)
        assertEquals("normal.cur", parsedInf.roleToFilename[CursorRole.NORMAL])
        assertEquals("hand.cur", parsedInf.roleToFilename[CursorRole.LINK])
        assertEquals("working.ani", parsedInf.roleToFilename[CursorRole.WORKING_BG])
        assertEquals("no.cur", parsedInf.roleToFilename[CursorRole.UNAVAILABLE])
        assertEquals("nwse.cur", parsedInf.roleToFilename[CursorRole.RESIZE_NWSE])
        assertEquals("nesw.cur", parsedInf.roleToFilename[CursorRole.RESIZE_NESW])

        val theme = """
            [Theme]
            DisplayName=Dark Crystal
            [Control Panel\Cursors]
            Arrow=C:\Windows\Cursors\crystal_arrow.cur
            Hand=C:\Windows\Cursors\crystal_link.cur
            IBeam=C:\Windows\Cursors\crystal_text.cur
        """.trimIndent()
        val parsedTheme = WindowsInfThemeParser.parseTheme(theme)
        assertEquals("Dark Crystal", parsedTheme.schemeName)
        assertEquals("crystal_arrow.cur", parsedTheme.roleToFilename[CursorRole.NORMAL])
        assertEquals("crystal_link.cur", parsedTheme.roleToFilename[CursorRole.LINK])
        assertEquals("crystal_text.cur", parsedTheme.roleToFilename[CursorRole.TEXT])

        // Honest support contract: only NORMAL is marked applySupported=true until per-state API is verified.
        assertTrue(CursorRole.NORMAL.applySupported)
        assertFalse(CursorRole.LINK.applySupported)
        assertFalse(CursorRole.TEXT.applySupported)
    }

    // ---- 5. ZIP security & profile store round-trip tests ----

    @Test
    fun zipImporterBlocksTraversalExecutablesAndZipBombs() {
        assertFalse(CursorZipImporter.isSafeZipEntryPath("../evil.cur"))
        assertFalse(CursorZipImporter.isSafeZipEntryPath("pack/../../evil.cur"))
        assertFalse(CursorZipImporter.isSafeZipEntryPath("/abs/evil.cur"))
        assertFalse(CursorZipImporter.isSafeZipEntryPath("C:\\Windows\\evil.cur"))
        assertTrue(CursorZipImporter.isSafeZipEntryPath("AeroPack/normal.cur"))

        // Traversal inside ZIP throws SecurityException
        val traversalZip = buildZip(mapOf("../escape.cur" to byteArrayOf(1, 2, 3)))
        try {
            CursorZipImporter.extractSafeZipEntries(ByteArrayInputStream(traversalZip))
            fail("Expected SecurityException for path traversal")
        } catch (_: SecurityException) {
            // Expected
        }

        // Executables/scripts are blocked & reported in skipped list while valid cursors are kept
        val mixedZip = buildZip(
            mapOf(
                "pack/installer.exe" to byteArrayOf(0x4D, 0x5A),
                "pack/setup.ps1" to "echo hi".toByteArray(),
                "pack/normal.cur" to buildSyntheticCur32Bpp(4, 4, 0, 0),
                "pack/link.cur" to buildSyntheticCur32Bpp(4, 4, 1, 1),
            ),
        )
        val (accepted, skipped) = CursorZipImporter.extractSafeZipEntries(ByteArrayInputStream(mixedZip))
        assertEquals(2, accepted.size)
        assertEquals(2, skipped.size)
        assertTrue(skipped.any { it.contains("installer.exe") })
        assertTrue(skipped.any { it.contains("setup.ps1") })

        // Zip bomb protection enforces uncompressed total limit
        val largeZip = buildZip(mapOf("pack/huge.png" to ByteArray(2048) { 1 }))
        try {
            CursorZipImporter.extractSafeZipEntries(
                ByteArrayInputStream(largeZip),
                maxEntryBytes = 512,
                maxTotalBytes = 1024,
            )
            fail("Expected SecurityException for oversized entry")
        } catch (_: SecurityException) {
            // Expected
        }
    }

    @Test
    fun profileStoreAndProfileZipRoundTripPreserveAllData() {
        val slot = SchemeSlotEntry(
            role = CursorRole.NORMAL,
            assetFile = "normal_abc12345.cur",
            displayName = "aero_arrow.cur",
            format = "cur",
            hotspotNormX = 0.1f,
            hotspotNormY = 0.15f,
            originalWidth = 64,
            originalHeight = 64,
            frameCount = 1,
        )
        val profile = CursorProfile(
            id = "prof_test",
            name = "Gaming Cyber",
            appearance = CursorAppearanceConfig(
                sourceKind = CursorSourceKind.IMPORTED_STATIC,
                assetFile = slot.assetFile,
                sizePx = 72,
                rotationDegrees = 15f,
                hotspotNormX = 0.1f,
                hotspotNormY = 0.15f,
            ),
            schemeSlots = mapOf(CursorRole.NORMAL to slot),
            effect = MotionEffectConfig(
                enabled = true,
                type = MotionEffectType.SPARKLES,
                particleDensity = 1.4f,
                trailLength = 24,
                lifetimeMs = 700,
                targetFps = 60,
            ),
        )
        val snapshot = CursorFxProfileStore.StoreSnapshot(
            settings = CursorFxSettings(
                enabled = true,
                autoApplyOnDexConnect = true,
                restoreOnDisconnect = true,
                defaultProfileId = profile.id,
                activeProfileId = profile.id,
            ),
            profiles = listOf(profile),
        )

        val serialized = CursorFxProfileStore.serializeStore(snapshot)
        val restored = CursorFxProfileStore.deserializeStore(serialized)
        assertEquals(snapshot.settings, restored.settings)
        assertEquals(1, restored.profiles.size)
        val p = restored.profiles.first()
        assertEquals("Gaming Cyber", p.name)
        assertEquals(72, p.appearance.sizePx)
        assertEquals(MotionEffectType.SPARKLES, p.effect.type)
        assertEquals(slot, p.schemeSlots[CursorRole.NORMAL])

        // Portable profile ZIP export + safe extraction round-trip
        val fakeCurBytes = buildSyntheticCur32Bpp(4, 4, 1, 1)
        val zipOut = ByteArrayOutputStream()
        CursorZipImporter.writeProfileZip(
            profile = profile,
            assetResolver = { name -> if (name == slot.assetFile) fakeCurBytes else null },
            output = zipOut,
        )
        val (entries, skipped) = CursorZipImporter.extractSafeZipEntries(ByteArrayInputStream(zipOut.toByteArray()))
        assertTrue(skipped.isEmpty())
        val meta = entries.firstOrNull { it.baseName == CursorZipImporter.PROFILE_METADATA_ENTRY }
        assertNotNull(meta)
        val decodedProfile = CursorProfile.fromJson(JSONObject(meta!!.bytes.toString(Charsets.UTF_8)))
        assertNotNull(decodedProfile)
        assertEquals("Gaming Cyber", decodedProfile!!.name)
        assertTrue(entries.any { it.baseName == slot.assetFile })
    }

    // ---- Binary fixture builders ----

    private fun buildSyntheticCur32Bpp(width: Int, height: Int, hotspotX: Int, hotspotY: Int): ByteArray {
        val xorBytes = width * height * 4
        val andStride = ((width + 31) / 32) * 4
        val andBytes = andStride * height
        val dibSize = 40 + xorBytes + andBytes
        val buf = ByteBuffer.allocate(6 + 16 + dibSize).order(ByteOrder.LITTLE_ENDIAN)

        // ICONDIR
        buf.putShort(0) // reserved
        buf.putShort(2) // CUR
        buf.putShort(1) // 1 entry
        // ICONDIRENTRY
        buf.put(width.toByte())
        buf.put(height.toByte())
        buf.put(0) // colorCount
        buf.put(0) // reserved
        buf.putShort(hotspotX.toShort())
        buf.putShort(hotspotY.toShort())
        buf.putInt(dibSize)
        buf.putInt(22) // offset
        // BITMAPINFOHEADER
        buf.putInt(40)
        buf.putInt(width)
        buf.putInt(height * 2) // bottom-up XOR+AND
        buf.putShort(1) // planes
        buf.putShort(32) // 32bpp
        buf.putInt(0) // BI_RGB
        buf.putInt(xorBytes)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0)
        // XOR pixels (bottom-up): row 0 = bottom (transparent), row height-1 = top (solid neon green 0xFF39FF14)
        for (srcRow in 0 until height) {
            for (x in 0 until width) {
                if (srcRow == height - 1) {
                    // BGRA for 0xFF39FF14 -> B=0x14, G=0xFF, R=0x39, A=0xFF
                    buf.put(0x14.toByte())
                    buf.put(0xFF.toByte())
                    buf.put(0x39.toByte())
                    buf.put(0xFF.toByte())
                } else {
                    buf.putInt(0)
                }
            }
        }
        // AND mask zeros
        buf.put(ByteArray(andBytes))
        return buf.array()
    }

    private fun buildSyntheticCur24BppWithAndMask(width: Int, height: Int, hotspotX: Int, hotspotY: Int): ByteArray {
        val xorStride = ((width * 24 + 31) / 32) * 4
        val xorBytes = xorStride * height
        val andStride = ((width + 31) / 32) * 4
        val andBytes = andStride * height
        val dibSize = 40 + xorBytes + andBytes
        val buf = ByteBuffer.allocate(6 + 16 + dibSize).order(ByteOrder.LITTLE_ENDIAN)

        buf.putShort(0); buf.putShort(2); buf.putShort(1)
        buf.put(width.toByte()); buf.put(height.toByte()); buf.put(0); buf.put(0)
        buf.putShort(hotspotX.toShort()); buf.putShort(hotspotY.toShort())
        buf.putInt(dibSize); buf.putInt(22)

        buf.putInt(40); buf.putInt(width); buf.putInt(height * 2)
        buf.putShort(1); buf.putShort(24); buf.putInt(0); buf.putInt(xorBytes)
        buf.putInt(0); buf.putInt(0); buf.putInt(0); buf.putInt(0)

        // Fill all pixels with pure red (BGR: 0, 0, 255)
        for (row in 0 until height) {
            val rowBuf = ByteArray(xorStride)
            for (x in 0 until width) {
                rowBuf[x * 3] = 0
                rowBuf[x * 3 + 1] = 0
                rowBuf[x * 3 + 2] = 0xFF.toByte()
            }
            buf.put(rowBuf)
        }
        // AND mask (bottom-up): top row (srcRow = height - 1) has bit 0 = 0 (opaque), bit 1 = 1 (transparent) => 0x40
        for (srcRow in 0 until height) {
            val maskRow = ByteArray(andStride)
            if (srcRow == height - 1) {
                maskRow[0] = 0x40.toByte()
            }
            buf.put(maskRow)
        }
        return buf.array()
    }

    private fun buildSyntheticAni(
        frames: List<ByteArray>,
        seq: IntArray,
        ratesJiffies: IntArray,
        title: String,
        author: String,
    ): ByteArray {
        fun chunk(fourCc: String, body: ByteArray): ByteArray {
            val pad = body.size and 1
            val out = ByteBuffer.allocate(8 + body.size + pad).order(ByteOrder.LITTLE_ENDIAN)
            out.put(fourCc.toByteArray(Charsets.US_ASCII))
            out.putInt(body.size)
            out.put(body)
            if (pad == 1) out.put(0)
            return out.array()
        }

        val anih = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(36) // cbSize
            putInt(frames.size)
            putInt(seq.size)
            putInt(4); putInt(4); putInt(32); putInt(1)
            putInt(6) // default jiffies
            putInt(3) // icon + seq flags
        }.array()

        val seqBody = ByteBuffer.allocate(seq.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            seq.forEach { putInt(it) }
        }.array()
        val rateBody = ByteBuffer.allocate(ratesJiffies.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            ratesJiffies.forEach { putInt(it) }
        }.array()

        val infoStream = ByteArrayOutputStream().apply {
            write("INFO".toByteArray(Charsets.US_ASCII))
            write(chunk("INAM", (title + "\u0000").toByteArray(Charsets.UTF_8)))
            write(chunk("IART", (author + "\u0000").toByteArray(Charsets.UTF_8)))
        }.toByteArray()

        val framStream = ByteArrayOutputStream().apply {
            write("fram".toByteArray(Charsets.US_ASCII))
            frames.forEach { write(chunk("icon", it)) }
        }.toByteArray()

        val body = ByteArrayOutputStream().apply {
            write("ACON".toByteArray(Charsets.US_ASCII))
            write(chunk("anih", anih))
            write(chunk("seq ", seqBody))
            write(chunk("rate", rateBody))
            write(chunk("LIST", infoStream))
            write(chunk("LIST", framStream))
        }.toByteArray()

        val riff = ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        riff.put("RIFF".toByteArray(Charsets.US_ASCII))
        riff.putInt(body.size)
        riff.put(body)
        return riff.array()
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
