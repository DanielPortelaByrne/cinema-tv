package com.danielportelabyrne.cinema.data.vr

/**
 * Decides how to project a video, from the evidence there is, strongest first: what a trusted provider says, what the
 * file itself carries (spherical/stereo metadata found by ffprobe on the server), a sidecar next to the file, then the
 * DeoVR filename conventions. A choice the viewer made by hand ([FormatOverride]) wins over all of them.
 *
 * The aspect ratio is never used: a 2:1 frame can be 360 mono or 180 side by side, and guessing wrong is sickening.
 */
object FormatResolver {

    /** The format, or null when nothing says (the player then asks the viewer). */
    fun resolve(
        provider: VideoFormat? = null,
        embedded: VideoFormat? = null,
        sidecar: VideoFormat? = null,
        fileName: String? = null,
        manual: FormatOverride? = null
    ): VideoFormat? {
        val base = provider?.copy(source = FormatSource.PROVIDER)
            ?: embedded?.copy(source = FormatSource.EMBEDDED)
            ?: sidecar?.copy(source = FormatSource.SIDECAR)
            ?: fileName?.let { fromFileName(it) }
        if (manual == null) return base
        val projection = manual.projection ?: base?.projection ?: return base
        return VideoFormat(
            projection = projection,
            stereo = manual.stereo ?: base?.stereo ?: StereoLayout.MONO,
            fovDegrees = manual.fovDegrees ?: base?.fovDegrees?.takeIf { projection == Projection.FISHEYE } ?: if (projection == Projection.FISHEYE) 180 else null,
            swapEyes = manual.swapEyes ?: base?.swapEyes ?: false,
            source = FormatSource.MANUAL
        )
    }

    /**
     * DeoVR's filename flags (case-insensitive, any order, separated by _ - . or space): _180 / _360 / _fisheye /
     * _fisheye190 / _mkx200 / _vrca220 for the projection; SBS, LR, 3DH for side by side; TB, 3DV, OverUnder, OU for top
     * and bottom. Also VR180 / VR360. Null unless the name says at least the projection or the stereo layout.
     */
    fun fromFileName(name: String): VideoFormat? {
        val stem = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        val tokens = stem.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
        fun has(vararg t: String) = t.any { it in tokens }
        val stereo = when {
            has("sbs", "lr", "3dh", "rl") -> StereoLayout.SIDE_BY_SIDE
            has("tb", "3dv", "overunder", "ou", "bt") -> StereoLayout.TOP_BOTTOM
            else -> null
        }
        var fov: Int? = null
        val projection = when {
            has("fisheye190") -> { fov = 190; Projection.FISHEYE }
            has("mkx200") -> { fov = 200; Projection.FISHEYE }
            has("vrca220") -> { fov = 220; Projection.FISHEYE }
            has("rf52") -> { fov = 190; Projection.FISHEYE }
            has("fisheye") -> { fov = 180; Projection.FISHEYE }
            has("360", "vr360") -> Projection.EQUIRECT_360
            has("180", "vr180") -> Projection.EQUIRECT_180
            else -> null
        }
        if (projection == null && stereo == null) return null
        // A stereo flag alone ("Film_SBS.mp4") is flat 3D; a projection alone is mono.
        return VideoFormat(projection ?: Projection.FLAT, stereo ?: StereoLayout.MONO, fov, source = FormatSource.FILENAME)
    }

    /** DeoVR JSON's screenType and stereoMode (see deovr.com/documentation). Null for values DeoVR does not define. */
    fun fromDeoVr(screenType: String?, stereoMode: String?, is3d: Boolean? = null): VideoFormat? {
        var fov: Int? = null
        val projection = when (screenType?.trim()?.lowercase()) {
            "flat" -> Projection.FLAT
            "dome" -> Projection.EQUIRECT_180
            "sphere" -> Projection.EQUIRECT_360
            "fisheye" -> { fov = 180; Projection.FISHEYE }
            "mkx200" -> { fov = 200; Projection.FISHEYE }
            "rf52" -> { fov = 190; Projection.FISHEYE }
            "fisheye190" -> { fov = 190; Projection.FISHEYE }
            "vrca220" -> { fov = 220; Projection.FISHEYE }
            else -> null
        } ?: return null
        val stereo = when (stereoMode?.trim()?.lowercase()) {
            "sbs" -> StereoLayout.SIDE_BY_SIDE
            "tb" -> StereoLayout.TOP_BOTTOM
            "off" -> StereoLayout.MONO
            // "cuv" is Canon's custom UV layout: side by side per lens. Missing: DeoVR's own default is stereo SBS when is3d.
            "cuv" -> StereoLayout.SIDE_BY_SIDE
            null, "" -> if (is3d == false) StereoLayout.MONO else if (is3d == true) StereoLayout.SIDE_BY_SIDE else return null
            else -> return null
        }
        return VideoFormat(projection, if (is3d == false) StereoLayout.MONO else stereo, fov, source = FormatSource.PROVIDER)
    }

    /**
     * What ffprobe found inside the file: the "spherical" side data's projection ("equirectangular", "fisheye", "cubemap")
     * with its bounds, and the "stereo3d" side data's type ("side by side", "top and bottom"). The 180/360 split comes from
     * the projection's left/right bounds: equirectangular cropped to half its width is 180. Null when there is none.
     */
    fun fromEmbedded(spherical: String?, boundsLeft: Double?, boundsRight: Double?, stereo3d: String?): VideoFormat? {
        val stereo = when (stereo3d?.lowercase()?.trim()) {
            "side by side", "sidebyside", "side_by_side" -> StereoLayout.SIDE_BY_SIDE
            "top and bottom", "topbottom", "top_bottom" -> StereoLayout.TOP_BOTTOM
            "2d", "mono" -> StereoLayout.MONO
            else -> null
        }
        val projection = when (spherical?.lowercase()?.trim()) {
            "equirectangular" -> {
                // Bounds are fractions (0..1) of the width cut off each side; 0.25 + 0.25 leaves 180 degrees.
                val cut = (boundsLeft ?: 0.0) + (boundsRight ?: 0.0)
                if (cut >= 0.4) Projection.EQUIRECT_180 else Projection.EQUIRECT_360
            }
            "fisheye" -> Projection.FISHEYE
            null, "" -> if (stereo != null) Projection.FLAT else return null
            else -> return null   // cubemap and mesh projections are not supported
        }
        return VideoFormat(projection, stereo ?: StereoLayout.MONO, if (projection == Projection.FISHEYE) 180 else null, source = FormatSource.EMBEDDED)
    }

    /** Jellyfin's Video3DFormat for a flat 3D film. Jellyfin has no field for 180/360. */
    fun fromJellyfin3d(video3dFormat: String?): StereoLayout? = when (video3dFormat) {
        "HalfSideBySide", "FullSideBySide" -> StereoLayout.SIDE_BY_SIDE
        "HalfTopAndBottom", "FullTopAndBottom" -> StereoLayout.TOP_BOTTOM
        else -> null
    }
}
