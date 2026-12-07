package com.danielportelabyrne.cinema.data.vr

/**
 * What the TV and the headset both do with an experience: ask the server to keep a copy, or get an address to stream.
 * Both apps call these so they behave the same. Blocking; nothing here throws.
 */
object VrActions {
    /** Why a copy can't be requested, or null when it can. */
    fun cannotRequest(e: Experience, provider: VrProvider?, client: VrAcquisitionClient?): String? = when {
        client == null -> "Set up the VR download service in Settings first"
        e.inLibrary -> "Already in your VR library"
        provider == null -> "Its provider is switched off"
        !provider.supports(Capability.DOWNLOAD) -> "${provider.name} doesn't offer downloads"
        !e.downloadable -> when (e.access) {
            AccessRequirement.PURCHASE -> "It has to be bought on ${provider.name} first"
            else -> "${provider.name} doesn't allow keeping a copy of this one"
        }
        else -> null
    }

    /**
     * Asks the server to keep a copy of [e], in the best quality that fits [quality] and plays on [decoders]. The address
     * is resolved here and handed straight to the server; it is never stored on this device or shown.
     */
    fun requestCopy(e: Experience, provider: VrProvider?, client: VrAcquisitionClient?, quality: QualityPreference,
                    decoders: List<DecoderCaps> = QuestCompatibility.QUEST2_REFERENCE): VrAcquisitionClient.Outcome<Acquisition> {
        cannotRequest(e, provider, client)?.let { return VrAcquisitionClient.Outcome.Failed(it) }
        val variant = QuestCompatibility.pick(e, quality, decoders) { it.downloadable }
        val media = provider!!.resolve(e, ResolveKind.DOWNLOAD, variant)
            ?: return VrAcquisitionClient.Outcome.Failed("${provider.name} wouldn't give a download for it just now")
        val strategy = when {
            media.kind == "torrent" -> AcquisitionStrategy.TORRENT
            media.kind == "path" -> AcquisitionStrategy.SERVER_PATH
            provider.supports(Capability.LINK_IMPORT) -> AcquisitionStrategy.LINK
            else -> AcquisitionStrategy.HTTP
        }
        val chosen = media.variant ?: variant
        return client!!.request(AcquisitionRequest(e.copy(format = media.format ?: e.format), strategy, media.url,
            chosen?.label, chosen?.sizeBytes))
    }

    /** An address to stream [e] from its provider (not the library copy), or why not. */
    fun streamFromProvider(e: Experience, provider: VrProvider?, quality: QualityPreference,
                           decoders: List<DecoderCaps> = QuestCompatibility.QUEST2_REFERENCE): Pair<ResolvedMedia?, String?> {
        if (provider == null) return null to "Its provider is switched off"
        if (!provider.supports(Capability.STREAM) || !e.streamable) return null to "${provider.name} doesn't stream this one"
        val variant = QuestCompatibility.pick(e, quality, decoders) { it.streamable }
        val media = provider.resolve(e, ResolveKind.STREAM, variant) ?: return null to
            if (e.access == AccessRequirement.PURCHASE) "It has to be bought on ${provider.name} first" else "${provider.name} wouldn't give a stream just now"
        return media to null
    }

    /** The provider's own preview clip, when it has one. */
    fun preview(e: Experience, provider: VrProvider?): ResolvedMedia? =
        if (provider != null && provider.supports(Capability.PREVIEW) && e.hasPreview) provider.resolve(e, ResolveKind.PREVIEW) else null

    /** The download record for [e], if the server has one. */
    fun downloadOf(e: Experience, downloads: List<Acquisition>): Acquisition? =
        downloads.firstOrNull { it.experienceId == e.id } ?: e.jellyfinItemId?.let { id -> downloads.firstOrNull { it.jellyfinItemId == id } }

    /** "2.1 GB of 7.8 GB · 12 MB/s · 9 min left", from what the server reported. */
    fun progressLine(a: Acquisition): String = buildList {
        val total = a.bytesTotal
        add(if (total != null) "${size(a.bytesDone)} of ${size(total)}" else size(a.bytesDone))
        a.speedBps?.takeIf { it > 0 && a.status == AcquisitionStatus.DOWNLOADING }?.let { add("${size(it)}/s") }
        a.etaSec?.takeIf { a.status == AcquisitionStatus.DOWNLOADING }?.let { add(eta(it)) }
    }.joinToString(" · ")

    fun size(bytes: Long): String = when {
        bytes >= 1L shl 40 -> "%.1f TB".format(bytes / (1L shl 40).toDouble())
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.0f MB".format(bytes / (1L shl 20).toDouble())
        else -> "${bytes / 1024} KB"
    }

    fun eta(sec: Long): String = when {
        sec < 60 -> "under a minute left"
        sec < 3600 -> "${sec / 60} min left"
        else -> "${sec / 3600} h ${sec % 3600 / 60} min left"
    }

    fun duration(sec: Int?): String? = sec?.let { if (it >= 3600) "${it / 3600} h ${it % 3600 / 60} min" else "${(it + 30) / 60} min" }
}
