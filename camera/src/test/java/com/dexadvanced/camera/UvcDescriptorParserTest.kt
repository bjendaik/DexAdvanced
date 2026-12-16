package com.dexadvanced.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UvcDescriptorParserTest {

    @Test
    fun parsesMjpegAndYuyvProfilesWithDiscreteAndContinuousFps() {
        val descriptors = buildList<Byte> {
            // VideoStreaming Interface Descriptor (bLength=9, type=0x04, class=0x0E, subclass=0x02)
            addAll(listOf(9, 0x04, 1, 0, 1, 0x0E, 0x02, 0, 0).map { it.toByte() })

            // VS_FORMAT_MJPEG (bLength=11, type=0x24, subtype=0x06, formatIndex=1)
            addAll(listOf(11, 0x24, 0x06, 1, 1, 1, 1, 0, 0, 0, 0).map { it.toByte() })
            // VS_FRAME_MJPEG 1920x1080 with discrete intervals: 60fps (166666) & 30fps (333333)
            addAll(
                frameDescriptor(
                    subtype = 0x07,
                    width = 1920,
                    height = 1080,
                    defaultInterval = 166666,
                    intervals = listOf(166666, 333333),
                ),
            )

            // VS_FORMAT_UNCOMPRESSED (bLength=27, type=0x24, subtype=0x04, formatIndex=2)
            addAll(listOf(27, 0x24, 0x04, 2, 1).map { it.toByte() })
            repeat(22) { add(0) }
            // VS_FRAME_UNCOMPRESSED 1280x720 continuous 5..30fps
            addAll(
                continuousFrameDescriptor(
                    subtype = 0x05,
                    width = 1280,
                    height = 720,
                    defaultInterval = 333333,
                    minInterval = 333333,
                    maxInterval = 2000000,
                ),
            )
        }.toByteArray()

        val profiles = UvcDescriptorParser.parseRawDescriptors(descriptors)
        assertEquals(2, profiles.size)

        val mjpeg = profiles[0]
        assertEquals(CameraStreamFormat.MJPEG, mjpeg.format)
        assertEquals(CameraResolution(1920, 1080), mjpeg.resolution)
        assertEquals(listOf(60, 30), mjpeg.fpsOptions.map { it.maxFps })

        val yuyv = profiles[1]
        assertEquals(CameraStreamFormat.YUYV, yuyv.format)
        assertEquals(CameraResolution(1280, 720), yuyv.resolution)
        assertTrue(30 in yuyv.fpsOptions.map { it.maxFps })
        assertTrue(5 in yuyv.fpsOptions.map { it.maxFps })
    }

    @Test
    fun parsesSupportedSizeJsonAndMergesWithRawDescriptors() {
        val json = """
            {
              "formats": [
                {
                  "index": 1,
                  "type": 6,
                  "subType": "MJPEG",
                  "size": ["1920x1080", "1280x720"]
                },
                {
                  "index": 2,
                  "type": 4,
                  "subType": "YUYV",
                  "size": ["640x480"]
                }
              ]
            }
        """.trimIndent()

        val jsonProfiles = UvcDescriptorParser.parseSupportedSizeJson(json)
        assertEquals(3, jsonProfiles.size)
        assertEquals(CameraStreamFormat.MJPEG, jsonProfiles[0].format)
        assertEquals(CameraResolution(1920, 1080), jsonProfiles[0].resolution)

        val rawOnlyMjpeg = listOf(
            CameraStreamProfile(
                resolution = CameraResolution(1920, 1080),
                format = CameraStreamFormat.MJPEG,
                fpsOptions = listOf(CameraFpsRange(60, 60), CameraFpsRange(30, 30)),
            ),
        )
        val merged = UvcDescriptorParser.mergeProfiles(rawOnlyMjpeg, jsonProfiles)
        assertEquals(1, merged.size)
        assertEquals(listOf(60, 30), merged[0].fpsOptions.map { it.maxFps })
    }

    private fun frameDescriptor(
        subtype: Int,
        width: Int,
        height: Int,
        defaultInterval: Int,
        intervals: List<Int>,
    ): List<Byte> {
        val len = 26 + intervals.size * 4
        val buf = ByteArray(len)
        buf[0] = len.toByte()
        buf[1] = 0x24
        buf[2] = subtype.toByte()
        buf[3] = 1
        putUint16Le(buf, 5, width)
        putUint16Le(buf, 7, height)
        putUint32Le(buf, 21, defaultInterval)
        buf[25] = intervals.size.toByte()
        intervals.forEachIndexed { i, value ->
            putUint32Le(buf, 26 + i * 4, value)
        }
        return buf.toList()
    }

    private fun continuousFrameDescriptor(
        subtype: Int,
        width: Int,
        height: Int,
        defaultInterval: Int,
        minInterval: Int,
        maxInterval: Int,
    ): List<Byte> {
        val len = 38
        val buf = ByteArray(len)
        buf[0] = len.toByte()
        buf[1] = 0x24
        buf[2] = subtype.toByte()
        buf[3] = 1
        putUint16Le(buf, 5, width)
        putUint16Le(buf, 7, height)
        putUint32Le(buf, 21, defaultInterval)
        buf[25] = 0
        putUint32Le(buf, 26, minInterval)
        putUint32Le(buf, 30, maxInterval)
        putUint32Le(buf, 34, 1)
        return buf.toList()
    }

    private fun putUint16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putUint32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
