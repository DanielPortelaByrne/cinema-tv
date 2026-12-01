package com.danielportelabyrne.cinema.mobile.offline

import java.io.File

internal enum class VideoContainer(val extension: String, val mimeType: String) {
    MATROSKA("mkv", "video/x-matroska"),
    WEBM("webm", "video/webm"),
    MP4("mp4", "video/mp4"),
    QUICKTIME("mov", "video/quicktime"),
    THREE_GP("3gp", "video/3gpp"),
    THREE_G2("3g2", "video/3gpp2"),
    AVI("avi", "video/x-msvideo"),
    MPEG_TS("ts", "video/mp2t"),
    BLURAY_TS("m2ts", "video/mp2t"),
    MPEG_PS("mpg", "video/mpeg"),
    ASF("wmv", "video/x-ms-wmv"),
    FLV("flv", "video/x-flv"),
    OGG("ogv", "video/ogg"),
    REALMEDIA("rm", "application/vnd.rn-realmedia"),
    UNKNOWN("bin", "application/octet-stream");

    companion object {
        // Inspect only the start of the original download, including when it is several GB.
        fun detect(file: File): VideoContainer = file.inputStream().use { input ->
            val header = ByteArray(8192)
            var length = 0
            while (length < header.size) {
                val count = input.read(header, length, header.size - length)
                if (count < 0) break
                length += count
            }
            detect(header.copyOf(length))
        }

        fun detect(header: ByteArray): VideoContainer = with(header) {
            when {
                matches(0, "\u001a\u0045\u00df\u00a3") -> ebmlContainer()
                matches(0, "RIFF") && matches(8, "AVI ") -> AVI
                matches(0, "FLV\u0001") -> FLV
                matches(0, "OggS\u0000") -> OGG
                matches(0, ".RMF") -> REALMEDIA
                matches(0, "\u0030\u0026\u00b2\u0075\u008e\u0066\u00cf\u0011\u00a6\u00d9\u0000\u00aa\u0000\u0062\u00ce\u006c") -> ASF
                matches(0, "\u0000\u0000\u0001\u00ba") || matches(0, "\u0000\u0000\u0001\u00b3") -> MPEG_PS
                transportStream(0, 188) -> MPEG_TS
                transportStream(4, 192) -> BLURAY_TS
                else -> mp4Family()
            }
        }

        private fun ByteArray.matches(offset: Int, signature: String): Boolean =
            offset <= size - signature.length && signature.indices.all { this[offset + it].toInt() and 0xff == signature[it].code }

        private fun ByteArray.transportStream(offset: Int, stride: Int): Boolean =
            (0..3).all { matches(offset + it * stride, "G") }

        private fun ByteArray.mp4Family(): VideoContainer {
            var offset = 0
            while (offset <= size - 8) {
                val boxSize = (offset until offset + 4).fold(0L) { result, index ->
                    (result shl 8) or (this[index].toLong() and 0xff)
                }
                when {
                    matches(offset + 4, "ftyp") && boxSize >= 16 && offset <= size - 16 -> return when {
                        matches(offset + 8, "qt  ") -> QUICKTIME
                        matches(offset + 8, "3g2") -> THREE_G2
                        matches(offset + 8, "3gp") -> THREE_GP
                        else -> MP4
                    }
                    matches(offset + 4, "moov") || matches(offset + 4, "mdat") ||
                        matches(offset + 4, "wide") -> return QUICKTIME
                    boxSize !in 8L..(size - offset).toLong() -> return UNKNOWN
                }
                offset += boxSize.toInt()
            }
            return UNKNOWN
        }

        private fun ByteArray.ebmlContainer(): VideoContainer {
            val headerSize = ebmlNumber(4, keepMarker = false) ?: return UNKNOWN
            var offset = 4 + headerSize.second
            val end = (offset + headerSize.first).coerceAtMost(size.toLong()).toInt()
            while (offset < end) {
                val (id, idLength) = ebmlNumber(offset, keepMarker = true) ?: break
                offset += idLength
                val (length, lengthBytes) = ebmlNumber(offset, keepMarker = false) ?: break
                offset += lengthBytes
                if (length > end - offset) break
                if (id == 0x4282L) return when {
                    length == 4L && matches(offset, "webm") -> WEBM
                    length == 8L && matches(offset, "matroska") -> MATROSKA
                    else -> UNKNOWN
                }
                offset += length.toInt()
            }
            return UNKNOWN
        }

        private fun ByteArray.ebmlNumber(offset: Int, keepMarker: Boolean): Pair<Long, Int>? {
            val first = getOrNull(offset)?.toInt()?.and(0xff) ?: return null
            if (first == 0) return null
            val length = Integer.numberOfLeadingZeros(first) - 23
            if (length > size - offset) return null
            var result = (if (keepMarker) first else first xor (0x80 shr (length - 1))).toLong()
            for (index in offset + 1 until offset + length) {
                result = (result shl 8) or (this[index].toLong() and 0xff)
            }
            return result to length
        }
    }
}
