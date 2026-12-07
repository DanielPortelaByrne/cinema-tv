# Cinema VR acquisition service

Keeps VR experiences on your server, so Cinema TV and Cinema VR can play them from Jellyfin. It runs beside Jellyfin
(on a Steam Deck, for example). Downloads carry on with the TV and headset switched off, and both apps see one queue.
A download requested from the headset shows on the TV.

Standard library Python 3.11+, plus `ffprobe` (and `ffmpeg` only if you ask for a smaller Quest copy). No pip installs.

## What it does with each request

`queued → downloading → verifying → importing → available`, or `failed`, `cancelled`, `expired`, `manual_action_required`
(`paused` while paused).

1. **Gets the file.** It uses an authorised direct link (`http`), a private link you were sent (`link`), an authorised
   torrent through your existing client (`torrent`: qBittorrent, Transmission or Deluge), or a file already on the server
   (`path`, only inside `VR_IMPORT_ROOTS`). Partial files live in `VR_MEDIA_ROOT/.incoming` (Jellyfin ignores dot folders)
   and resume with HTTP ranges after a restart. Before it starts, it checks for space (`VR_MIN_FREE_GB`, or the app's own
   reserve).
2. **Checks it.** It compares the SHA-256 when the provider gave one. It runs `ffprobe`: the file must have a video
   stream and a length. Its codec, size, frame rate, bitrate and audio are recorded. So is the spherical/stereo
   metadata embedded in the file.
3. **Files it.** The original is kept byte for byte, named `Title_180_LR.mp4` (DeoVR flags, so any VR player knows
   the format). Next to it go `Title_180_LR.vr.json` (provider metadata, format, probe), `Title_180_LR.nfo` (title, plot,
   tags and studio for Jellyfin) and `-poster.jpg` when the provider has artwork. The move into the library is atomic.
   A server file or a seeding torrent is hard-linked or copied, never moved.
4. **Waits for Jellyfin.** It tells Jellyfin the file appeared (`/Library/Media/Updated`), then looks the item up by
   path. Only when Jellyfin lists it does the entry become `available`, with its Jellyfin item id. Then the source
   address is forgotten.

A restart at any point carries on from what is on disk: a half-verified file is verified again, and a placed file waits
for Jellyfin. Nothing is downloaded twice.

**Link expiry.** A link that answers 401/403/404/410, or a web page instead of a video, becomes `expired` with a plain
reason. Paste a fresh link in either app to carry on (the partial file is kept).

**Secrets.** Source addresses are stored only in the state database. They are never logged and never returned by the
API: clients see only the host (`source_host`). Logs show method and path only.

**Smaller copies.** Only when you ask (`POST /v1/acquisitions/<id>/rendition` with `max_height` 1440, 2048 or 2880),
and at the lowest CPU priority. The original is never touched. Nothing is transcoded in the background otherwise.

## Set up on a Steam Deck (or any Linux server)

```bash
mkdir -p ~/.local/share/media-stack/vr-acquisition ~/Media/"VR Experiences"
cp vr_acquisition.py torrent_clients.py ~/.local/share/media-stack/vr-acquisition/
cp deploy/vr-acquisition.env.example ~/.config/vr-acquisition.env      # then edit it
cp deploy/vr-acquisition.service ~/.config/systemd/user/
python3 ~/.local/share/media-stack/vr-acquisition/vr_acquisition.py --check-config   # with the env exported
```

Create the Jellyfin library once. It is a **Home videos** library (Jellyfin's personal-video type) for
`VR_MEDIA_ROOT` alone, apart from films and series. You can make it in the Jellyfin dashboard, or:

```bash
set -a; . ~/.config/vr-acquisition.env; set +a
python3 ~/.local/share/media-stack/vr-acquisition/vr_acquisition.py --setup-library
```

Jellyfin run as a Flatpak needs filesystem access to the folder (the Deck's already has `~/Media`).

```bash
systemctl --user daemon-reload && systemctl --user enable --now vr-acquisition
curl http://127.0.0.1:5058/health
```

Then in Cinema: **Settings → Integrations → VR Experiences → Download service**. Enter `http://<server>:5058` and the
token.

## API

Every route except `/health` needs `Authorization: Bearer <VR_API_TOKEN>`.

| Method and path | Purpose |
| --- | --- |
| `GET /health` | Liveness; with the token also storage, torrent client and whether the Jellyfin library exists |
| `GET /v1/acquisitions` | The queue, newest first (no source addresses) |
| `POST /v1/acquisitions` | Request a copy: `experience_id`, `title`, `strategy`, `source`, `quality`, `format`, `metadata`, `sha256`, `expected_size`, `reserve_bytes`. A second request for the same experience returns 409 with the existing entry |
| `POST /v1/acquisitions/<id>/pause` · `resume` · `cancel` · `retry` | `retry` takes `{"source": "<fresh link>"}` for an expired link |
| `DELETE /v1/acquisitions/<id>?delete_file=true&confirm=<exact title>` | Removes the entry; with `delete_file` also the files and the Jellyfin item. Without the exact title nothing is deleted |
| `POST /v1/acquisitions/<id>/rendition` | Make a smaller HEVC copy beside the original |
| `GET /v1/storage` | Free and total space, library size and count |
| `POST /v1/compat` · `GET /v1/compat?experience_id=` | Playback reports from the headset (played well or not, dropped frames) |

## Tests

```bash
python3 -m unittest -v test_vr_acquisition
```

They use a local HTTP file server and fakes for Jellyfin, ffprobe and the torrent client. They never touch a real server.
