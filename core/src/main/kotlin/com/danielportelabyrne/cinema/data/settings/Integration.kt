package com.danielportelabyrne.cinema.data.settings

/**
 * An optional service Cinema can add to the menu and the title pages, switched on or off under Settings,
 * Integrations. Add one here and it gets its row on that page; each app decides what it shows while it is on.
 */
enum class Integration(val label: String, val summary: String, val onByDefault: Boolean) {
    LETTERBOXD("Letterboxd", "Friends' diaries, lists and stars on film pages", onByDefault = true),

    /** On by default, but Music only appears once a server is set up. */
    MUSIC("Music", "Your music from a Subsonic server such as Navidrome", onByDefault = true),

    /** On by default; its menu item offers to link the owner's Stremio account and then lists their saved films. */
    STREMIO("Stremio", "Your saved films from Stremio, as a section in the menu", onByDefault = true),

    /** Off by default; while on, a suggestashow server works out Picked for you in place of this device. */
    SUGGESTASHOW("Suggestashow", "Picked for you from your own suggestashow server", onByDefault = false),

    /**
     * Off by default, so nobody who updates sees it or causes a single extra request. While on, the menu gains
     * Experiences: immersive VR videos to preview here, keep on the server, and watch in the Cinema VR headset app.
     */
    VR_EXPERIENCES("VR Experiences", "Immersive 180° and 360° videos: preview here, keep on your server, watch in Cinema VR", onByDefault = false);

    /** The preferences key; stable, so a rename of the entry does not lose the setting. */
    val key: String get() = "integration_" + name.lowercase()
}
