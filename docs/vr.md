# VR Experiences and Cinema VR

Cinema can find immersive 180° and 360° videos, keep them on your server, preview them on the TV and play them properly
on a Meta Quest. There are three parts:

| Part | Where | What it does |
|---|---|---|
| **Experiences** on the TV | `app/` (`MoviesPanel` Experiences pages, `ui/vr/VrPreviewActivity`) | Browse, search, details, keep a copy on the server, and a flat preview. Off by default. |
| **Cinema VR** | `vr/` (its own APK, `com.danielportelabyrne.cinema.vr`) | The Quest app: an immersive browser and a native OpenXR video player. |
| **VR acquisition service** | `server/vr-acquisition/` | Downloads, checks and files videos into a Jellyfin library. See its [README](../server/vr-acquisition/README.md). |

The shared rules (providers, catalogue, format detection, projection maths, Quest compatibility, the update checks)
live in `core/.../data/vr/` and are unit-tested without Android.

## Turning it on (TV)

**Settings → Integrations → VR Experiences.** While it is off, the Experiences item is hidden and Cinema makes no
VR request of any kind. Its **Settings** page has the menu switch, the download service (address and token, with a
**Test** that shows health and free space), a check for the Jellyfin VR library, the quality preference, each
provider (test, turn on or off, remove), **Add a DeoVR catalogue**, the studios' policies, and whether the server may
convert video in real time (off by default).

The Experiences page has a featured experience, then **Continue watching**, **Active downloads**, **Trending** (only
when a provider really ranks), **Recently added**, **Recommended for you**, one shelf per category, **My VR library**,
**Recently watched**, **Favourites**, and any provider section that fits none of those. Providers are asked in
parallel with a time limit. One that fails only loses its own rows, and the page says which. **Search experiences**
searches every provider with filters for category, format, 3D, length, resolution, frame rate, free, streams, can keep,
in my library, plays on Quest and provider.

### The TV preview

A TV can't show VR, so the preview shows what one eye would see:

- **A provider's own trailer**, when it has one.
- **Side-by-side or top-and-bottom 3D**: one eye only, at its own shape.
- **180°, 360° and fisheye**: an ordinary camera view into the sphere that you turn with the D-pad (within the video's
  own field, so 180° never shows the black back half). OK pauses; fast-forward and rewind jump 15 s.
- **Unknown format**: the frame as it is, with a note.

It asks Jellyfin or the provider only for a version the TV's own decoders can play (read from `MediaCodecList`), so an
8K file is never sent to a TV that can't decode it. The file is never changed. The page always says that full immersive
playback is in Cinema VR.

## Providers

| Provider | Browse | Search | Stream | Preview | Keep a copy | Notes |
|---|---|---|---|---|---|---|
| **My VR library** (Jellyfin) | ✓ | ✓ | ✓ | | (already kept) | The Home videos library the service files into. Direct Play first, then a remux. |
| **DeoVR catalogue** (any site publishing DeoVR JSON) | ✓ | ✓ (in the catalogue) | ✓ | ✓ | only if you say the site allows it | Works with any public or signed-in DeoVR JSON feed, so this is the provider that works out of the box. Sign-in is a login and password, kept in the SecretStore. |
| **My links** | ✓ | ✓ | files, HLS, DASH | | files, torrents, server files | Your own links: user-owned or openly licensed files, purchase-email links, authorised torrents. The address is a secret. |
| **X RAVE** | – | – | – | on its own site | by pasting your purchase link | No public catalogue or feed, and its terms forbid scraping or re-hosting previews. Cinema links to the site and imports the private link you were sent. Links must start within 7 days and finish within 24 hours. |
| **Slice of Life VR** | – | – | – | – | by pasting a link or putting the file on the server | Members' downloads only, no catalogue. |
| **YouTube** | – | – | – | – | – | A YouTube link opens on YouTube. Cinema never extracts a YouTube stream or downloads one. |

Every provider says what it can do (`Capability`), and the apps offer only that. Each has a **Test** (diagnostics).
Resolved addresses carry their own expiry and are never put in the catalogue, logs or the UI. A link that has expired is
fetched afresh from the provider when you press **Retry**. Nothing is ever bought.

Adding a provider means implementing `VrProvider` (see `DeoVrProvider` for a full example) and listing it in
`VrSettings.providers`.

## Formats

The format is resolved in this order: what the provider says, metadata embedded in the file (spherical/stereo boxes,
read by the service with `ffprobe`), a sidecar `.vr.json`, the file name (`_180_LR`, `_360_TB`, `_FISHEYE190`, `_SBS`…),
then your choice. **It is never guessed from the aspect ratio.** On the headset you can set projection, stereo
layout, swapped eyes and size by hand; that choice is kept for the experience.

Supported: flat 2D, flat 3D (SBS, TB), 180° and 360° equirectangular (mono, SBS, TB), and fisheye 180°/190°/200°
(mono or SBS).

## Cinema VR on a Meta Quest

Cinema VR is a native Android app built for Quest 2, Quest Pro and Quest 3/3S (ARM64, OpenXR 1.0 through the Khronos
loader). It is a calm immersive browser: Home, Search, My library, Downloads and Settings on a curved panel in a dark
room, which you point at with either controller. Playing **from your library** and **streaming from a provider** are
separate buttons, and the player always says which copy is playing.

Controls: trigger to select, thumbstick to scroll; while a video plays, A plays/pauses, the stick seeks ±10 s with the
controls hidden, B hides the controls and then stops, X recenters (or hold the Meta button). The **Playback details**
panel shows Direct Play / Direct Stream / Transcoding and why, resolution, codec, decoder, bitrate, dropped frames,
buffer and the headset frame rate.

**Quest 2 and 8K.** The headset's decoders are read from the device. Jellyfin gets a device profile built from them,
with HEVC first and AV1 only where there is a hardware decoder. Direct Play comes first, then Direct Stream (a remux),
and transcoding the video of an 8K-class file is refused unless you turn it on. Videos beyond the headset are marked,
and the Downloads page offers a smaller HEVC copy (2880, 2048 or 1440 lines), made once by the service at low priority
beside the untouched original.

### Installing

Cinema VR is not in the Meta Store. Install the APK as an unknown source:

1. **Developer mode.** In the Meta Horizon phone app: Menu → Devices → your headset → Headset settings → Developer
   mode → on. (This needs a free Meta developer account.)
2. **Get the APK.** Each release on the repository's Releases page has `cinema-vr.apk`, and the same file as
   `cinema-vr-vX.Y.apk`.
3. Pick one:
   - **On the headset.** In the Quest Browser, open the release and download `cinema-vr.apk`. Open it from Files →
     Downloads and allow the browser to install unknown apps when asked.
   - **SideQuest** (Windows, macOS, Linux). Connect the headset by USB, allow USB debugging in the headset, and drag the
     APK onto SideQuest.
   - **adb.** `adb install -r cinema-vr.apk`
4. **Launch.** Library → the filter at the top right → **Unknown sources** → Cinema VR.
5. **First run.** Cinema VR finds Jellyfin servers on your network. Pick one, then sign in with Quick Connect (enter the
   code in another Jellyfin app) or a password on the panel keyboard. Optionally add the download service's address and
   token, and DeoVR catalogues, in Settings. Remote servers work too: type the full address.

### Updates

**Settings → Updates** checks the repository's releases for `cinema-vr.apk` (stable, or experimental for pre-releases).
Before installing, Cinema VR checks that the download's SHA-256 matches what GitHub published, that it is Cinema VR,
that it is signed by the same key as the installed copy, and that its build is newer than the one installed. Android's
package installer then asks you to confirm. No GitHub token is in the app; it reads public release data only.

Every APK (TV, phone and headset) is signed with the same persistent release key in CI, so updates install over the
existing copy. Releases carry `cinema-tv.apk`, `cinema-mobile.apk` and `cinema-vr.apk` (the names the updaters look
for) and the versioned `cinema-tv-vX.Y.apk`, `cinema-mobile-vX.Y.apk` and `cinema-vr-vX.Y.apk`.

### Building

```bash
./gradlew :vr:assembleDebug        # needs NDK 27.1.12297006 and CMake 3.22.1 from the SDK manager
```

The native part (`vr/src/main/cpp/cinema_vr.cpp`) does only the OpenXR work: the instance, session, spaces, controller
actions, swapchains and frame timing. Kotlin does the rest: Media3 ExoPlayer decodes into an external texture, shaders
from `core` map it onto a sphere or a screen per eye, and the Compose menu is drawn into a virtual display shown as a
panel, with controller rays turned into touch events.

## How the choices were made

- **Immivio, JellyVR and JellyfinVR** were looked at for ideas only (how a VR browser lays out a library, how Jellyfin
  playback is negotiated from a headset). No code was copied from any of them.
- **Native OpenXR rather than a game engine.** Cinema is a Kotlin codebase; OpenXR through the Khronos loader keeps the
  headset app in the same language and build, with a small C++ shim, no engine runtime, and the same Media3 player as
  the TV. It targets OpenXR 1.0 core features, so it runs on every Quest runtime without vendor extensions.
- **Format by evidence.** Players that guess 180/360 from a 2:1 or 1:1 frame get many videos wrong (a 2:1 frame can be
  360 mono or 180 SBS). Cinema only uses what the provider, the file or its name says, and otherwise asks.
- **Downloads on the server**, not on the headset: one queue for both apps, downloads continue with everything off,
  and the original is kept for Jellyfin to Direct Play.

## Known limitations

- Cinema VR has been built and its maths unit-tested, but **not yet run on real Quest hardware** in this repository's
  CI. Controller mapping, panel input and frame pacing need checking on a headset.
- **3DoF only**: the picture follows head rotation, not position, which is right for 180/360 video.
- **X RAVE and Slice of Life** have no catalogue Cinema may use, so their films appear only once you paste a link or
  import a file.
- **Trending** appears only when a provider ranks its own catalogue; none is made up.
- Search inside a DeoVR catalogue is local to what the catalogue lists.
- Spatial (Ambisonic) audio is played as ordinary stereo.
