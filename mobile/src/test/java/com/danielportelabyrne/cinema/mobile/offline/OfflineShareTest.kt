package com.danielportelabyrne.cinema.mobile.offline

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineShareTest {
    @Test fun distinguishesMatroskaAndWebMUsingEbmlDocType() {
        fun ebml(docType: String) = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(),
            (0x80 or (docType.length + 7)).toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 1,
            0x42, 0x82.toByte(), (0x80 or docType.length).toByte()) + docType.toByteArray()

        assertEquals(VideoContainer.MATROSKA, VideoContainer.detect(ebml("matroska")))
        assertEquals(VideoContainer.WEBM, VideoContainer.detect(ebml("webm")))
        assertEquals(VideoContainer.UNKNOWN, VideoContainer.detect(ebml("webm").dropLast(1).toByteArray()))
    }

    @Test fun distinguishesIsoAndQuickTimeContainersByBrand() {
        fun ftyp(brand: String) = byteArrayOf(0, 0, 0, 16) + "ftyp${brand}0000".toByteArray()
        assertEquals(VideoContainer.MP4, VideoContainer.detect(ftyp("isom")))
        assertEquals(VideoContainer.QUICKTIME, VideoContainer.detect(ftyp("qt  ")))
        assertEquals(VideoContainer.THREE_GP, VideoContainer.detect(ftyp("3gp6")))
        assertEquals(VideoContainer.THREE_G2, VideoContainer.detect(ftyp("3g2a")))
        assertEquals(VideoContainer.AVI, VideoContainer.detect("RIFF0000AVI ".toByteArray()))
        assertEquals(VideoContainer.UNKNOWN, VideoContainer.detect("no video here".toByteArray()))
    }

    @Test fun distinguishesTransportStreamPacketSizes() {
        fun packets(offset: Int, stride: Int) = ByteArray(stride * 4).apply {
            repeat(4) { this[offset + it * stride] = 0x47 }
        }
        assertEquals(VideoContainer.MPEG_TS, VideoContainer.detect(packets(0, 188)))
        assertEquals(VideoContainer.BLURAY_TS, VideoContainer.detect(packets(4, 192)))
    }

    @Test fun usesFilmYearAndExistingEpisodeSubtitleInSafeFilenames() {
        assertEquals("Film (2024).mp4", shareFilename("Film", "2024", VideoContainer.MP4))
        assertEquals("Show Name - S02E07 - Episode Title.mkv",
            shareFilename("Show/Name", "S2 E7 · Episode: Title", VideoContainer.MATROSKA))
        assertEquals("Cinema download.bin", shareFilename("../", null, VideoContainer.UNKNOWN))
        assertEquals("${"影".repeat(54)} - S00E103 - Finale.webm",
            shareFilename("影".repeat(100), "S0 E103 · Finale", VideoContainer.WEBM))
    }
}
