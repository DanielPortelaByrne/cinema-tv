#!/usr/bin/env python3
"""Cinema VR acquisition service.

Keeps VR experiences on the server: downloads them (authorised direct links, private links from a purchase, authorised
torrents through the torrent client already in use, or files already on the server), checks each is a real video with
ffprobe, files it in the VR library with its provider metadata, and waits until Jellyfin has it before calling it
available. Cinema TV and Cinema VR both read the same queue, so a request made on the headset shows on the TV.

Standard library only (Python 3.11+), like the stream service. Configuration is environment variables; see README.md.
Source addresses are secrets: they are stored only in the state database, never logged, never returned by the API,
and forgotten once the video is in the library.
"""
import argparse
import hashlib
import hmac
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import torrent_clients

VERSION = '1.0'

# The lifecycle. Clients show these names.
DISCOVERED, REQUESTED, QUEUED, DOWNLOADING, PAUSED, VERIFYING, IMPORTING, AVAILABLE = (
    'discovered', 'requested', 'queued', 'downloading', 'paused', 'verifying', 'importing', 'available')
FAILED, CANCELLED, EXPIRED, MANUAL = 'failed', 'cancelled', 'expired', 'manual_action_required'
TERMINAL_RETRYABLE = {FAILED, CANCELLED, EXPIRED}
WORKING = {QUEUED, DOWNLOADING, VERIFYING, IMPORTING}
STRATEGIES = {'http', 'link', 'torrent', 'path', 'manual'}
VIDEO_EXTENSIONS = {'.mp4', '.m4v', '.mkv', '.mov', '.webm', '.ts', '.m2ts', '.avi'}


def log(msg):
    print(time.strftime('%Y-%m-%d %H:%M:%S'), msg, flush=True)


def secret(env, name):
    value, file = env.get(name, ''), env.get(name + '_FILE', '')
    if value and file:
        raise ValueError(f'Set only {name} or {name}_FILE')
    if file:
        try:
            return Path(file).read_text(encoding='utf-8').strip()
        except OSError:
            raise ValueError(f'Cannot read {name}_FILE') from None
    return value


def host_of(source):
    """The host a source came from, safe to show: never the path or query, which can carry a token."""
    if not source:
        return None
    if source.startswith('magnet:'):
        return 'magnet link'
    if os.path.isabs(source):
        return 'this server'
    return urllib.parse.urlsplit(source).hostname


@dataclass(frozen=True)
class Settings:
    media_root: Path
    state_root: Path
    token: str = field(repr=False)
    listen_host: str = '127.0.0.1'
    port: int = 5058
    jellyfin_url: str = ''
    jellyfin_key: str = field(default='', repr=False)
    library_name: str = 'VR Experiences'
    torrent_client: str = 'none'
    torrent_url: str = ''
    torrent_username: str = field(default='', repr=False)
    torrent_password: str = field(default='', repr=False)
    torrent_save_path: str = ''      # the download folder as the torrent client sees it
    torrent_local_path: str = ''     # the same folder as this service sees it
    import_roots: tuple = ()
    min_free_gb: float = 20.0
    ffprobe: str = 'ffprobe'
    ffmpeg: str = 'ffmpeg'
    jellyfin_wait_s: int = 600

    @classmethod
    def from_env(cls, env=None):
        env = os.environ if env is None else env
        token = secret(env, 'VR_API_TOKEN')
        if len(token) < 16:
            raise ValueError('VR_API_TOKEN (or VR_API_TOKEN_FILE) must be at least 16 characters')
        media = env.get('VR_MEDIA_ROOT', '').strip()
        if not media:
            raise ValueError('VR_MEDIA_ROOT must be set to the VR library folder')
        roots = tuple(str(Path(p).expanduser().resolve()) for p in env.get('VR_IMPORT_ROOTS', '').split(':') if p.strip())
        return cls(
            media_root=Path(media).expanduser(), state_root=Path(env.get('VR_STATE_ROOT', './vr-state')).expanduser(), token=token,
            listen_host=env.get('LISTEN_HOST', '127.0.0.1'), port=int(env.get('VR_PORT', '5058')),
            jellyfin_url=env.get('JELLYFIN_URL', '').rstrip('/'), jellyfin_key=secret(env, 'JELLYFIN_API_KEY'),
            library_name=env.get('VR_LIBRARY_NAME', 'VR Experiences'),
            torrent_client=env.get('TORRENT_CLIENT', 'none').lower(), torrent_url=env.get('TORRENT_URL', '').rstrip('/'),
            torrent_username=secret(env, 'TORRENT_USERNAME'), torrent_password=secret(env, 'TORRENT_PASSWORD'),
            torrent_save_path=env.get('TORRENT_SAVE_PATH', ''), torrent_local_path=env.get('TORRENT_LOCAL_PATH', ''),
            import_roots=roots, min_free_gb=float(env.get('VR_MIN_FREE_GB', '20')),
            ffprobe=env.get('FFPROBE', 'ffprobe'), ffmpeg=env.get('FFMPEG', 'ffmpeg'),
            jellyfin_wait_s=int(env.get('VR_JELLYFIN_WAIT_S', '600')))


# --- State ---------------------------------------------------------------------------------------------------------

SCHEMA = """
create table if not exists acquisitions (
  id text primary key, experience_id text not null, provider_id text, content_id text, title text not null,
  status text not null, strategy text not null, source text, source_host text, quality text,
  expected_size integer, sha256 text, format text, metadata text, reserve_bytes integer default 0,
  bytes_done integer default 0, bytes_total integer, speed_bps integer, eta_sec integer, error text,
  partial_path text, final_path text, torrent_hash text, probe text, jellyfin_item_id text,
  attempts integer default 0, pause_requested integer default 0, cancel_requested integer default 0,
  rendition_status text, rendition_path text,
  created_at real not null, updated_at real not null);
create index if not exists acquisitions_experience on acquisitions(experience_id);
create table if not exists compat (
  experience_id text not null, quality text, ok integer, dropped_frames integer, decoder text, note text, at real);
"""

PUBLIC_FIELDS = ('id', 'experience_id', 'provider_id', 'content_id', 'title', 'status', 'strategy', 'source_host', 'quality',
                 'bytes_done', 'bytes_total', 'speed_bps', 'eta_sec', 'error', 'jellyfin_item_id', 'created_at', 'updated_at',
                 'rendition_status')


class Store:
    def __init__(self, path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(str(path), check_same_thread=False, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        self.db.execute('pragma journal_mode=wal')
        self.db.executescript(SCHEMA)
        self.lock = threading.RLock()

    def get(self, id_):
        with self.lock:
            r = self.db.execute('select * from acquisitions where id=?', (id_,)).fetchone()
            return dict(r) if r else None

    def all(self):
        with self.lock:
            return [dict(r) for r in self.db.execute('select * from acquisitions order by created_at desc')]

    def by_experience(self, experience_id):
        with self.lock:
            return [dict(r) for r in self.db.execute('select * from acquisitions where experience_id=? order by created_at desc', (experience_id,))]

    def insert(self, row):
        with self.lock:
            keys = list(row)
            self.db.execute(f'insert into acquisitions ({",".join(keys)}) values ({",".join("?" * len(keys))})', [row[k] for k in keys])

    def update(self, id_, **values):
        values['updated_at'] = time.time()
        with self.lock:
            self.db.execute(f'update acquisitions set {",".join(k + "=?" for k in values)} where id=?', [*values.values(), id_])

    def delete(self, id_):
        with self.lock:
            self.db.execute('delete from acquisitions where id=?', (id_,))

    def next_queued(self):
        with self.lock:
            r = self.db.execute('select * from acquisitions where status=? and pause_requested=0 order by created_at limit 1', (QUEUED,)).fetchone()
            return dict(r) if r else None

    def add_compat(self, report):
        with self.lock:
            self.db.execute('insert into compat values (?,?,?,?,?,?,?)', (report.get('experience_id'), report.get('quality'),
                            1 if report.get('ok') else 0, report.get('dropped_frames'), str(report.get('decoder') or '')[:80],
                            str(report.get('note') or '')[:200], time.time()))

    def compat(self, experience_id):
        with self.lock:
            return [dict(r) for r in self.db.execute('select * from compat where experience_id=? order by at desc limit 20', (experience_id,))]


def public(row):
    out = {k: row.get(k) for k in PUBLIC_FIELDS}
    total = row.get('bytes_total') or 0
    out['progress'] = round(row['bytes_done'] / total, 4) if total else (1.0 if row['status'] == AVAILABLE else None)
    out['format'] = json.loads(row['format']) if row.get('format') else None
    out['probe'] = json.loads(row['probe']) if row.get('probe') else None
    out['can_pause'] = row['strategy'] in ('http', 'link', 'torrent') and row['status'] in (QUEUED, DOWNLOADING, PAUSED)
    return out


# --- Media checks ------------------------------------------------------------------------------------------------

def probe(path, ffprobe='ffprobe'):
    """What ffprobe finds, or raises ValueError when it is not a playable video."""
    try:
        out = subprocess.run([ffprobe, '-v', 'error', '-print_format', 'json', '-show_format', '-show_streams', str(path)],
                             capture_output=True, timeout=120, check=False)
    except FileNotFoundError:
        raise ValueError('ffprobe is not installed on the server') from None
    except subprocess.TimeoutExpired:
        raise ValueError('ffprobe took too long reading the file') from None
    if out.returncode != 0:
        raise ValueError('the file is not a readable video')
    return summarise_probe(json.loads(out.stdout or b'{}'))


def summarise_probe(data):
    streams = data.get('streams') or []
    video = next((s for s in streams if s.get('codec_type') == 'video' and not (s.get('disposition') or {}).get('attached_pic')), None)
    if not video:
        raise ValueError('the file has no video in it')
    fmt = data.get('format') or {}
    duration = float(fmt.get('duration') or video.get('duration') or 0)
    if duration <= 0:
        raise ValueError('the video has no length (it may be incomplete)')
    fps = None
    rate = video.get('avg_frame_rate') or video.get('r_frame_rate') or ''
    if '/' in rate:
        n, d = rate.split('/')
        if float(d or 0):
            fps = round(float(n) / float(d), 3)
    audio = next((s for s in streams if s.get('codec_type') == 'audio'), None)
    spherical = stereo = None
    left = right = None
    for side in video.get('side_data_list') or []:
        kind = (side.get('side_data_type') or '').lower()
        if 'spherical' in kind:
            spherical = (side.get('projection') or '').lower()
            left, right = side.get('bound_left'), side.get('bound_right')
        if 'stereo 3d' in kind or 'stereo3d' in kind:
            stereo = (side.get('type') or '').lower()
    tags = {k.lower(): v for k, v in (fmt.get('tags') or {}).items()}
    return {
        'codec': video.get('codec_name'), 'profile': video.get('profile'),
        'width': video.get('width'), 'height': video.get('height'), 'fps': fps,
        'bitrate_kbps': int(int(fmt.get('bit_rate') or 0) / 1000) or None, 'duration_sec': int(duration),
        'container': (fmt.get('format_name') or '').split(',')[0] or None,
        'audio': ' '.join(x for x in [(audio or {}).get('codec_name', '').upper(), f"{audio.get('channels')}ch" if audio and audio.get('channels') else ''] if x) or None,
        'size_bytes': int(fmt.get('size') or 0) or None,
        'pix_fmt': video.get('pix_fmt'),
        'embedded': {'spherical': spherical, 'bound_left': _fraction(left), 'bound_right': _fraction(right), 'stereo3d': stereo,
                     'stereo_mode_tag': tags.get('stereo_mode')},
    }


def _fraction(bound):
    # ffprobe gives equirect bounds as 0.32 fixed point of the frame (0..2^32). Turn them into a fraction of the width.
    if bound is None:
        return None
    try:
        b = float(bound)
    except (TypeError, ValueError):
        return None
    return b / 4294967296.0 if b > 1 else b


def embedded_format(probe_info):
    """The format the file itself carries (spherical/stereo side data, Matroska StereoMode), or None."""
    e = (probe_info or {}).get('embedded') or {}
    stereo = None
    s3d = (e.get('stereo3d') or '').replace('_', ' ')
    if 'side by side' in s3d:
        stereo = 'SIDE_BY_SIDE'
    elif 'top and bottom' in s3d or 'top bottom' in s3d:
        stereo = 'TOP_BOTTOM'
    elif e.get('stereo_mode_tag') in ('left_right', 'right_left'):
        stereo = 'SIDE_BY_SIDE'
    elif e.get('stereo_mode_tag') in ('top_bottom', 'bottom_top'):
        stereo = 'TOP_BOTTOM'
    sph = e.get('spherical')
    if sph == 'equirectangular':
        cut = (e.get('bound_left') or 0) + (e.get('bound_right') or 0)
        projection = 'EQUIRECT_180' if cut >= 0.4 else 'EQUIRECT_360'
    elif sph == 'fisheye':
        projection = 'FISHEYE'
    elif stereo:
        projection = 'FLAT'
    else:
        return None
    return {'projection': projection, 'stereo': stereo or 'MONO', 'fov': 180 if projection == 'FISHEYE' else None,
            'swap': False, 'source': 'EMBEDDED'}


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for block in iter(lambda: f.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def safe_name(title, limit=120):
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]+', ' ', title or 'Untitled')
    name = re.sub(r'\s+', ' ', name).strip(' .')
    return (name or 'Untitled')[:limit]


def format_flags(fmt):
    """DeoVR filename flags, so any VR player (and Cinema's own fallback) recognises the file by name."""
    if not fmt:
        return ''
    flags = []
    p = fmt.get('projection')
    if p == 'EQUIRECT_180':
        flags.append('180')
    elif p == 'EQUIRECT_360':
        flags.append('360')
    elif p == 'FISHEYE':
        flags.append({190: 'fisheye190', 200: 'MKX200', 220: 'VRCA220'}.get(fmt.get('fov'), 'fisheye'))
    s = fmt.get('stereo')
    if s == 'SIDE_BY_SIDE':
        flags.append('LR')
    elif s == 'TOP_BOTTOM':
        flags.append('TB')
    return ('_' + '_'.join(flags)) if flags else ''


def nfo(meta, title, fmt, probe_info):
    """A Jellyfin NFO: title, description, tags and studio, so the library shows what the provider said."""
    from xml.sax.saxutils import escape
    tags = [t for t in (meta.get('tags') or []) if isinstance(t, str)]
    lines = ['<?xml version="1.0" encoding="utf-8" standalone="yes"?>', '<movie>', f'  <title>{escape(title)}</title>']
    if meta.get('description'):
        lines.append(f'  <plot>{escape(meta["description"])}</plot>')
    if meta.get('creator'):
        lines.append(f'  <studio>{escape(meta["creator"])}</studio>')
    if meta.get('published'):
        lines.append(f'  <premiered>{escape(meta["published"][:10])}</premiered>')
    for t in tags + ['VR'] + ([fmt_label(fmt)] if fmt else []):
        lines.append(f'  <tag>{escape(t)}</tag>')
    lines.append('</movie>')
    return '\n'.join(lines) + '\n'


def fmt_label(fmt):
    return {'EQUIRECT_180': 'VR180', 'EQUIRECT_360': 'VR360', 'FISHEYE': 'Fisheye', 'FLAT': '3D'}.get(fmt.get('projection'), 'VR')


# --- Jellyfin ----------------------------------------------------------------------------------------------------

class Jellyfin:
    def __init__(self, url, key):
        self.url, self.key = url, key

    @property
    def configured(self):
        return bool(self.url and self.key)

    def call(self, method, path, body=None, timeout=20):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.url + path, data=data, method=method,
                                     headers={'Authorization': f'MediaBrowser Token="{self.key}"', 'Content-Type': 'application/json'})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode('utf-8', 'replace')
            return json.loads(text) if text.strip().startswith(('{', '[')) else text

    def library(self, name):
        for folder in self.call('GET', '/Library/VirtualFolders') or []:
            if (folder.get('Name') or '').lower() == name.lower():
                return folder
        return None

    def ensure_library(self, name, path):
        """Creates the VR library (Home videos type, one folder) if it is missing. Returns (folder, created)."""
        existing = self.library(name)
        if existing:
            return existing, False
        q = urllib.parse.urlencode({'name': name, 'collectionType': 'homevideos', 'paths': str(path), 'refreshLibrary': 'true'})
        self.call('POST', '/Library/VirtualFolders?' + q, {'LibraryOptions': {
            'EnableRealtimeMonitor': True, 'EnableChapterImageExtraction': False, 'ExtractChapterImagesDuringLibraryScan': False,
            'EnableTrickplayImageExtraction': False, 'ExtractTrickplayImagesDuringLibraryScan': False,
            'SaveLocalMetadata': False, 'EnableEmbeddedTitles': False}})
        return self.library(name), True

    def notify(self, path):
        """Tells Jellyfin a file appeared (the supported way to ask for a scan of one path)."""
        self.call('POST', '/Library/Media/Updated', {'Updates': [{'Path': str(path), 'UpdateType': 'Created'}]})

    def find_item(self, library_id, path):
        q = urllib.parse.urlencode({'ParentId': library_id, 'Recursive': 'true', 'Fields': 'Path', 'IncludeItemTypes': 'Video,Movie', 'Limit': 2000})
        data = self.call('GET', '/Items?' + q) or {}
        target = os.path.realpath(str(path))
        for item in data.get('Items') or []:
            if item.get('Path') and os.path.realpath(item['Path']) == target:
                return item['Id']
        return None

    def delete_item(self, item_id):
        self.call('DELETE', '/Items/' + urllib.parse.quote(item_id))


# --- The worker --------------------------------------------------------------------------------------------------

class Expired(Exception):
    pass


class Manual(Exception):
    pass


class Stopped(Exception):
    pass


class Service:
    def __init__(self, settings, store=None, jellyfin=None, torrent=None, opener=None):
        self.s = settings
        settings.media_root.mkdir(parents=True, exist_ok=True)
        self.incoming = settings.media_root / '.incoming'   # same filesystem as the library: the final move is atomic
        self.incoming.mkdir(exist_ok=True)
        self.store = store or Store(settings.state_root / 'vr-acquisition.db')
        self.jellyfin = jellyfin or Jellyfin(settings.jellyfin_url, settings.jellyfin_key)
        self.torrent = torrent if torrent is not None else torrent_clients.make(
            settings.torrent_client, settings.torrent_url, settings.torrent_username, settings.torrent_password, settings.torrent_save_path)
        self.open = opener or urllib.request.urlopen
        self.wake = threading.Event()
        self.stop = threading.Event()
        self.library_id = None
        self.probe = probe

    # Requests from the apps ---------------------------------------------------------------------------------------

    def request(self, body):
        experience_id = str(body.get('experience_id') or '').strip()
        title = str(body.get('title') or '').strip()
        strategy = body.get('strategy') or 'manual'
        if not experience_id or not title:
            return 400, {'error': 'experience_id and title are needed'}
        if strategy not in STRATEGIES:
            return 400, {'error': 'unknown strategy'}
        source = body.get('source') or None
        if strategy in ('http', 'link') and not (isinstance(source, str) and re.match(r'^https?://', source)):
            return 400, {'error': 'a direct download needs an http(s) address'}
        if strategy == 'torrent' and not (isinstance(source, str) and (source.startswith('magnet:?') or re.match(r'^https?://', source))):
            return 400, {'error': 'a torrent needs a magnet link or a .torrent address'}
        if strategy == 'torrent' and not self.torrent:
            return 400, {'error': 'no torrent client is set up on the server'}
        if strategy == 'path':
            problem = self.check_import_path(source)
            if problem:
                return 400, {'error': problem}
        for existing in self.store.by_experience(experience_id):
            if existing['status'] not in TERMINAL_RETRYABLE:
                return 409, {'item': public(existing), 'error': 'already requested'}
        now = time.time()
        row = {
            'id': uuid.uuid4().hex[:12], 'experience_id': experience_id, 'provider_id': body.get('provider_id'),
            'content_id': body.get('content_id'), 'title': title[:200], 'status': MANUAL if strategy == 'manual' else QUEUED,
            'strategy': strategy, 'source': source, 'source_host': host_of(source), 'quality': body.get('quality'),
            'expected_size': body.get('expected_size'), 'sha256': (body.get('sha256') or '').lower() or None,
            'format': json.dumps(body['format']) if body.get('format') else None,
            'metadata': json.dumps(body.get('metadata') or {}), 'reserve_bytes': int(body.get('reserve_bytes') or 0),
            'error': 'Get the file yourself, then import it from the server or paste a link' if strategy == 'manual' else None,
            'created_at': now, 'updated_at': now,
        }
        self.store.insert(row)
        log(f'queued {row["id"]} ({strategy} from {row["source_host"]})')
        self.wake.set()
        return 201, {'item': public(self.store.get(row['id']))}

    def check_import_path(self, source):
        if not isinstance(source, str) or not os.path.isabs(source):
            return 'an import needs a full path on the server'
        if not self.s.import_roots:
            return 'importing server files is off (set VR_IMPORT_ROOTS)'
        real = os.path.realpath(source)
        if not any(real == r or real.startswith(r.rstrip(os.sep) + os.sep) for r in self.s.import_roots):
            return 'that path is outside the folders allowed for import'
        if not os.path.isfile(real):
            return 'there is no file at that path'
        if Path(real).suffix.lower() not in VIDEO_EXTENSIONS:
            return 'that is not a video file'
        return None

    def action(self, id_, verb, body):
        row = self.store.get(id_)
        if not row:
            return 404, {'error': 'no such download'}
        st = row['status']
        if verb == 'pause':
            if st not in (QUEUED, DOWNLOADING) or row['strategy'] not in ('http', 'link', 'torrent'):
                return 409, {'error': 'it can only be paused while downloading'}
            self.store.update(id_, pause_requested=1, status=PAUSED if st == QUEUED else st)
            if row['strategy'] == 'torrent' and row['torrent_hash']:
                self._safely(lambda: self.torrent.pause(row['torrent_hash']))
                self.store.update(id_, status=PAUSED)
        elif verb == 'resume':
            if st != PAUSED:
                return 409, {'error': 'it is not paused'}
            if row['strategy'] == 'torrent' and row['torrent_hash']:
                self._safely(lambda: self.torrent.resume(row['torrent_hash']))
            self.store.update(id_, pause_requested=0, status=QUEUED)
        elif verb == 'cancel':
            if st in (AVAILABLE, CANCELLED):
                return 409, {'error': 'nothing to cancel'}
            if st == IMPORTING:
                return 409, {'error': 'it is already in the library folder; delete it once Jellyfin has it'}
            self.store.update(id_, cancel_requested=1)
            if st not in (DOWNLOADING, VERIFYING, IMPORTING):
                self._cancelled(self.store.get(id_))
        elif verb == 'retry':
            if st not in TERMINAL_RETRYABLE and st != MANUAL:
                return 409, {'error': 'it has not stopped'}
            fresh = body.get('source')
            values = {'status': QUEUED, 'error': None, 'attempts': 0, 'cancel_requested': 0, 'pause_requested': 0}
            if fresh:
                if row['strategy'] in ('http', 'link') and not re.match(r'^https?://', fresh):
                    return 400, {'error': 'a direct download needs an http(s) address'}
                if row['strategy'] == 'manual':
                    values['strategy'] = 'torrent' if fresh.startswith('magnet:') else ('path' if os.path.isabs(fresh) else 'link')
                    if values['strategy'] == 'path' and self.check_import_path(fresh):
                        return 400, {'error': self.check_import_path(fresh)}
                values.update(source=fresh, source_host=host_of(fresh))
                if row['partial_path'] and os.path.exists(row['partial_path']) and row['strategy'] in ('http', 'link'):
                    pass  # keep the partial: a fresh link to the same file resumes it
            elif row['strategy'] in ('http', 'link', 'torrent', 'path') and not row['source']:
                return 409, {'error': 'paste a fresh link to try again'}
            elif row['strategy'] == 'manual':
                return 409, {'error': 'paste a link or a server path to get it'}
            self.store.update(id_, **values)
        else:
            return 404, {'error': 'unknown action'}
        self.wake.set()
        return 200, {'item': public(self.store.get(id_))}

    def remove(self, id_, delete_file, confirm):
        row = self.store.get(id_)
        if not row:
            return 404, {'error': 'no such download'}
        if row['status'] in WORKING:
            return 409, {'error': 'cancel it first'}
        if delete_file:
            if confirm != row['title']:
                return 400, {'error': 'deleting the file needs confirm= with its exact title'}
            if row['jellyfin_item_id'] and self.jellyfin.configured:
                self._safely(lambda: self.jellyfin.delete_item(row['jellyfin_item_id']))
            for p in self._library_files(row):
                try:
                    p.unlink()
                except FileNotFoundError:
                    pass
            log(f'deleted the files of {id_}')
        self._drop_partial(row)
        self.store.delete(id_)
        return 200, {'removed': id_, 'deleted_file': bool(delete_file)}

    def _library_files(self, row):
        files = []
        if row.get('final_path'):
            final = Path(row['final_path'])
            stem = final.with_suffix('')
            files = [final, stem.with_suffix('.nfo'), Path(str(stem) + '.vr.json'), Path(str(stem) + '-poster.jpg')]
        if row.get('rendition_path'):
            files.append(Path(row['rendition_path']))
        root = os.path.realpath(self.s.media_root)
        return [f for f in files if os.path.realpath(f).startswith(root + os.sep)]

    # Storage ----------------------------------------------------------------------------------------------------

    def storage(self):
        usage = shutil.disk_usage(self.s.media_root)
        size, count = 0, 0
        for p in self.s.media_root.rglob('*'):
            if p.is_file() and '.incoming' not in p.parts and p.suffix.lower() in VIDEO_EXTENSIONS:
                size += p.stat().st_size
                count += 1
        return {'free_bytes': usage.free, 'total_bytes': usage.total, 'library_bytes': size, 'library_count': count,
                'path': str(self.s.media_root)}

    def room_for(self, row, remaining):
        free = shutil.disk_usage(self.s.media_root).free
        reserve = max(int(self.s.min_free_gb * 1e9), int(row.get('reserve_bytes') or 0))
        return free - (remaining or 0) >= reserve, free

    # The loop ---------------------------------------------------------------------------------------------------

    def recover(self):
        """After a restart: whatever was mid-way carries on from where its files say it got to."""
        for row in self.store.all():
            if row['status'] == DOWNLOADING:
                self.store.update(row['id'], status=QUEUED, speed_bps=None, eta_sec=None)
            elif row['status'] == VERIFYING:
                if row['partial_path'] and os.path.exists(row['partial_path']):
                    self.store.update(row['id'], status=QUEUED)   # the download step sees it complete and verifies again
                elif row['final_path'] and os.path.exists(row['final_path']):
                    self.store.update(row['id'], status=IMPORTING)
                else:
                    self.store.update(row['id'], status=QUEUED, bytes_done=0)
            elif row['status'] == IMPORTING and not (row['final_path'] and os.path.exists(row['final_path'])):
                self.store.update(row['id'], status=QUEUED)
        # Stray partial files no entry owns are left for a person to look at, never deleted here.

    def run(self):
        self.recover()
        threading.Thread(target=self.import_loop, daemon=True, name='vr-import').start()
        while not self.stop.is_set():
            row = self.store.next_queued()
            if row:
                self.process(row)
            else:
                self.wake.wait(5)
                self.wake.clear()

    def import_loop(self):
        """Files waiting for Jellyfin are checked on their own, so a long download never holds them up."""
        while not self.stop.is_set():
            for row in self.store.all():
                if row['status'] == IMPORTING and row['final_path']:
                    self.finish_import(row)
            self.stop.wait(10)

    def process(self, row):
        id_ = row['id']
        try:
            self.store.update(id_, status=DOWNLOADING, error=None, attempts=(row['attempts'] or 0) + 1)
            strategy = row['strategy']
            if strategy in ('http', 'link'):
                local = self.download_http(self.store.get(id_))
            elif strategy == 'torrent':
                local = self.download_torrent(self.store.get(id_))
            elif strategy == 'path':
                local = Path(os.path.realpath(row['source']))
            else:
                raise Manual('Get the file yourself, then import it from the server or paste a link')
            self.verify_and_place(self.store.get(id_), local)
        except Stopped:
            pass
        except Expired as e:
            self.store.update(id_, status=EXPIRED, error=str(e), speed_bps=None, eta_sec=None)
            log(f'{id_}: link expired')
        except Manual as e:
            self.store.update(id_, status=MANUAL, error=str(e))
        except Exception as e:   # one bad download never stops the queue
            message = str(e) if isinstance(e, (ValueError, torrent_clients.TorrentError)) else f'unexpected error ({type(e).__name__})'
            attempts = (self.store.get(id_) or {}).get('attempts') or 1
            transient = isinstance(e, (urllib.error.URLError, TimeoutError, ConnectionError, OSError)) and not isinstance(e, ValueError)
            if transient and attempts < 4:
                self.store.update(id_, status=QUEUED, error=f'Retrying: {message}', speed_bps=None, eta_sec=None)
                self.stop.wait(min(60, 5 * 2 ** attempts))
            else:
                self.store.update(id_, status=FAILED, error=message, speed_bps=None, eta_sec=None)
            log(f'{id_}: {message}')

    def _check_stop(self, id_):
        row = self.store.get(id_)
        if row is None:
            raise Stopped()
        if row['cancel_requested']:
            self._cancelled(row)
            raise Stopped()
        if row['pause_requested']:
            self.store.update(id_, status=PAUSED, speed_bps=None, eta_sec=None)
            raise Stopped()

    def _cancelled(self, row):
        if row['strategy'] == 'torrent' and row['torrent_hash']:
            self._safely(lambda: self.torrent.remove(row['torrent_hash'], True))
        self._drop_partial(row)
        self.store.update(row['id'], status=CANCELLED, cancel_requested=0, speed_bps=None, eta_sec=None, error=None,
                          partial_path=None, bytes_done=0)
        log(f'cancelled {row["id"]}')

    def _drop_partial(self, row):
        if row.get('partial_path') and Path(row['partial_path']).parent == self.incoming:
            try:
                os.unlink(row['partial_path'])
            except FileNotFoundError:
                pass

    def _safely(self, fn):
        try:
            fn()
        except Exception as e:
            log(f'ignored: {type(e).__name__}')

    def download_http(self, row):
        id_ = row['id']
        part = self.incoming / f'{id_}.part'
        self.store.update(id_, partial_path=str(part))
        have = part.stat().st_size if part.exists() else 0
        expected = row['expected_size']
        if expected and have == expected:
            return part
        ok, free = self.room_for(row, (expected or 0) - have)
        if not ok:
            raise ValueError(f'not enough space on the server ({free // 10**9} GB free)')
        headers = {'User-Agent': 'Cinema-VR-Acquisition/' + VERSION}
        if have:
            headers['Range'] = f'bytes={have}-'
        req = urllib.request.Request(row['source'], headers=headers)
        try:
            resp = self.open(req, timeout=30)
        except urllib.error.HTTPError as e:
            if e.code in (401, 403, 404, 410):
                raise Expired('The link was refused or has expired. Paste a fresh link to carry on.') from None
            if e.code == 416 and have:
                return part   # already complete
            raise ValueError(f'the download server answered {e.code}') from None
        with resp:
            ctype = (resp.headers.get('Content-Type') or '').lower()
            if ctype.startswith('text/html'):
                raise Expired('The link gave a web page instead of the video (it may have expired, or need a sign-in on the site).')
            status = getattr(resp, 'status', 200)
            if have and status != 206:
                have = 0   # the server ignored the range: start again
            length = resp.headers.get('Content-Length')
            total = (have + int(length)) if length and length.isdigit() else expected
            if expected and total and abs(total - expected) > max(1, expected // 1000) and not have:
                log(f'{id_}: size differs from the provider\'s estimate')
            if total:
                ok, free = self.room_for(row, total - have)
                if not ok:
                    raise ValueError(f'not enough space on the server ({free // 10**9} GB free)')
            self.store.update(id_, bytes_total=total, bytes_done=have)
            mode = 'ab' if have else 'wb'
            done, window_at, window_bytes = have, time.time(), 0
            with open(part, mode) as out:
                while True:
                    chunk = resp.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
                    done += len(chunk)
                    window_bytes += len(chunk)
                    now = time.time()
                    if now - window_at >= 2:
                        speed = int(window_bytes / (now - window_at))
                        eta = int((total - done) / speed) if total and speed else None
                        self.store.update(id_, bytes_done=done, speed_bps=speed, eta_sec=eta)
                        window_at, window_bytes = now, 0
                        out.flush()
                        self._check_stop(id_)
        self.store.update(id_, bytes_done=done, bytes_total=total or done, speed_bps=None, eta_sec=None)
        if total and done < total:
            raise ConnectionError('the download stopped early')
        return part

    def download_torrent(self, row):
        id_ = row['id']
        h = row['torrent_hash']
        if not h:
            ok, free = self.room_for(row, row['expected_size'] or 0)
            if not ok:
                raise ValueError(f'not enough space on the server ({free // 10**9} GB free)')
            h = self.torrent.add(row['source'])
            self.store.update(id_, torrent_hash=h)
        while True:
            st = self.torrent.status(h)
            if st.error:
                raise ValueError(st.error)
            self.store.update(id_, bytes_done=st.done or 0, bytes_total=st.total, speed_bps=st.speed,
                              eta_sec=int((st.total - st.done) / st.speed) if st.total and st.speed else None)
            if st.finished:
                break
            row = self.store.get(id_)
            if row['cancel_requested'] or row['pause_requested']:
                if row['pause_requested']:
                    self._safely(lambda: self.torrent.pause(h))
                self._check_stop(id_)
            self.stop.wait(5)
            if self.stop.is_set():
                raise Stopped()
        videos = [(p, size) for p, size in st.files if Path(p).suffix.lower() in VIDEO_EXTENSIONS]
        if not videos:
            raise ValueError('the torrent has no video file in it')
        client_path = max(videos, key=lambda v: v[1])[0]
        local = self.to_local(client_path)
        if not os.path.isfile(local):
            raise ValueError('the torrent finished, but its file is not where the server expected (check TORRENT_LOCAL_PATH)')
        return Path(local)

    def to_local(self, client_path):
        a, b = self.s.torrent_save_path.rstrip('/'), self.s.torrent_local_path.rstrip('/')
        if a and b and (client_path == a or client_path.startswith(a + '/')):
            return b + client_path[len(a):]
        return client_path

    def verify_and_place(self, row, local):
        id_ = row['id']
        self.store.update(id_, status=VERIFYING, speed_bps=None, eta_sec=None)
        if row['sha256']:
            if sha256_of(local) != row['sha256']:
                if Path(local).parent == self.incoming:
                    os.unlink(local)
                raise ValueError('the file is damaged: its checksum does not match the provider\'s')
        info = self.probe(local, self.s.ffprobe)
        fmt = json.loads(row['format']) if row['format'] else None
        embedded = embedded_format(info)
        chosen = fmt or embedded   # the trusted provider first, then what the file says
        self._check_stop(id_)
        self.store.update(id_, status=IMPORTING, probe=json.dumps(info), format=json.dumps(chosen) if chosen else row['format'])
        final = self.place(self.store.get(id_), Path(local), info, chosen, embedded)
        self.store.update(id_, final_path=str(final), partial_path=None, bytes_done=final.stat().st_size, bytes_total=final.stat().st_size)
        # A torrent keeps seeding from its own copy; the library has a hard link to it, or a copy.
        self.finish_import(self.store.get(id_))

    def place(self, row, local, info, fmt, embedded):
        """Puts the file in the library under a readable name with DeoVR flags, plus its sidecars. Never overwrites."""
        meta = json.loads(row['metadata'] or '{}')
        ext = local.suffix.lower() if local.suffix.lower() in VIDEO_EXTENSIONS else '.' + (info.get('container') or 'mp4').replace('matroska', 'mkv').replace('mov', 'mp4')
        base = safe_name(row['title']) + format_flags(fmt)
        final = self.s.media_root / (base + ext)
        if row['final_path'] and Path(row['final_path']).exists():
            return Path(row['final_path'])   # a restart after the move: already placed
        n = 2
        while final.exists():
            final = self.s.media_root / f'{base} ({n}){ext}'
            n += 1
        stem = final.with_suffix('')
        sidecar = {'experience_id': row['experience_id'], 'provider_id': row['provider_id'], 'content_id': row['content_id'],
                   'title': row['title'], 'format': fmt, 'embedded_format': embedded, 'probe': info, 'quality': row['quality'],
                   'metadata': meta, 'acquired_at': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}
        self._write(Path(str(stem) + '.vr.json'), json.dumps(sidecar, indent=2))
        self._write(stem.with_suffix('.nfo'), nfo(meta, row['title'], fmt, info))
        art = meta.get('artwork')
        if isinstance(art, str) and art.startswith('https://'):
            self._safely(lambda: self._fetch_poster(art, Path(str(stem) + '-poster.jpg')))
        if local.parent == self.incoming:
            os.replace(local, final)          # atomic: same filesystem
        else:
            # A file the service does not own (a torrent still seeding, a file to import): link it, or copy, never move.
            tmp = self.incoming / f'{row["id"]}.import'
            try:
                os.link(local, tmp)
            except OSError:
                shutil.copyfile(local, tmp)
            os.replace(tmp, final)
        log(f'{row["id"]}: placed in the library')
        return final

    def _write(self, path, text):
        tmp = path.with_name(path.name + '.tmp')
        tmp.write_text(text, encoding='utf-8')
        os.replace(tmp, path)

    def _fetch_poster(self, url, path):
        with self.open(urllib.request.Request(url, headers={'User-Agent': 'Cinema-VR-Acquisition'}), timeout=20) as r:
            if not (r.headers.get('Content-Type') or '').startswith('image/'):
                return
            data = r.read(10 * 1024 * 1024)
        tmp = path.with_name(path.name + '.tmp')
        tmp.write_bytes(data)
        os.replace(tmp, path)

    def finish_import(self, row):
        """Waits for Jellyfin to list the file, then calls it available and forgets the source address."""
        id_ = row['id']
        if not self.jellyfin.configured:
            self.store.update(id_, status=AVAILABLE, source=None, error='Jellyfin is not set up on the service; the file is in the folder')
            return
        try:
            if not self.library_id:
                folder = self.jellyfin.library(self.s.library_name)
                if not folder:
                    self.store.update(id_, error=f'Waiting for a Jellyfin library called "{self.s.library_name}"')
                    return
                self.library_id = folder.get('ItemId')
            item = self.jellyfin.find_item(self.library_id, row['final_path'])
            if item:
                self.store.update(id_, status=AVAILABLE, jellyfin_item_id=item, source=None, error=None)
                log(f'{id_}: available in Jellyfin')
                return
            waited = time.time() - (row['updated_at'] or time.time())
            if not row.get('error') or 'Jellyfin' not in (row.get('error') or ''):
                self.jellyfin.notify(row['final_path'])
                item = self.jellyfin.find_item(self.library_id, row['final_path'])
                if item:
                    self.store.update(id_, status=AVAILABLE, jellyfin_item_id=item, source=None, error=None)
                    log(f'{id_}: available in Jellyfin')
                    return
                self.store.update(id_, error='Waiting for Jellyfin to add it')
            elif waited > self.s.jellyfin_wait_s:
                self.jellyfin.notify(row['final_path'])   # ask again; it stays "importing" until Jellyfin lists it
                self.store.update(id_, error='Still waiting for Jellyfin to add it')
        except Exception as e:
            self.store.update(id_, error=f'Jellyfin: {type(e).__name__}')

    # A smaller copy for the headset, only when asked -------------------------------------------------------------

    def make_rendition(self, id_, max_height):
        row = self.store.get(id_)
        if not row or row['status'] != AVAILABLE or not row['final_path']:
            return 409, {'error': 'only a video in the library can have a smaller copy'}
        if row['rendition_status'] == 'working':
            return 409, {'error': 'already making one'}
        max_height = int(max_height or 2048)
        if max_height not in (1440, 2048, 2880):
            return 400, {'error': 'max_height must be 1440, 2048 or 2880'}
        src = Path(row['final_path'])
        out = src.with_name(f'{src.stem} - Quest {max_height}p{src.suffix if src.suffix == ".mp4" else ".mp4"}')
        if out.exists():
            return 409, {'error': 'that copy already exists'}
        self.store.update(id_, rendition_status='working')
        threading.Thread(target=self._render, args=(id_, src, out, max_height), daemon=True).start()
        return 202, {'item': public(self.store.get(id_))}

    def _render(self, id_, src, out, max_height):
        tmp = self.incoming / f'{id_}.rendition.mp4'
        cmd = ['nice', '-n', '19', self.s.ffmpeg, '-y', '-v', 'error', '-i', str(src), '-map', '0:v:0', '-map', '0:a?',
               '-vf', f'scale=-2:{max_height}', '-c:v', 'libx265', '-preset', 'medium', '-crf', '20', '-tag:v', 'hvc1',
               '-c:a', 'aac', '-b:a', '192k', '-map_metadata', '0', str(tmp)]
        try:
            ok = subprocess.run(cmd, capture_output=True, timeout=12 * 3600).returncode == 0
            if ok:
                os.replace(tmp, out)
                self.store.update(id_, rendition_status='done', rendition_path=str(out))
                self._safely(lambda: self.jellyfin.notify(out))
            else:
                self.store.update(id_, rendition_status='failed')
        except Exception:
            self.store.update(id_, rendition_status='failed')
        finally:
            if tmp.exists():
                tmp.unlink()

    def health(self, authed):
        torrent = self.torrent.name if self.torrent else None
        library = False
        message = 'Ready'
        if self.jellyfin.configured:
            try:
                library = bool(self.jellyfin.library(self.s.library_name))
                if not library:
                    message = f'No Jellyfin library called "{self.s.library_name}" yet'
            except Exception:
                message = 'Jellyfin is not answering'
        else:
            message = 'Jellyfin is not set up on the service'
        out = {'ok': True, 'version': VERSION, 'message': message}
        if authed:
            out.update(storage=self.storage(), torrent_client=torrent, jellyfin_library=library, library_name=self.s.library_name)
        return out


# --- HTTP --------------------------------------------------------------------------------------------------------

def make_handler(service):
    class Handler(BaseHTTPRequestHandler):
        server_version = 'CinemaVR/' + VERSION

        def log_message(self, fmt, *args):
            # Paths only: query strings can hold a confirmation title, and bodies (which hold links) are never logged.
            log(f'{self.command} {self.path.split("?")[0]} {args[1] if len(args) > 1 else ""}')

        def authed(self):
            header = self.headers.get('Authorization') or ''
            return header.startswith('Bearer ') and hmac.compare_digest(header[7:].encode(), service.s.token.encode())

        def send(self, code, body):
            data = json.dumps(body).encode()
            self.send_response(code)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(data)

        def body(self):
            n = int(self.headers.get('Content-Length') or 0)
            if n > 1 << 20:
                raise ValueError('too large')
            try:
                return json.loads(self.rfile.read(n) or b'{}') if n else {}
            except json.JSONDecodeError:
                raise ValueError('not JSON') from None

        def route(self, method):
            url = urllib.parse.urlsplit(self.path)
            parts = [p for p in url.path.split('/') if p]
            query = dict(urllib.parse.parse_qsl(url.query))
            if parts == ['health'] and method == 'GET':
                return self.send(200, service.health(self.authed()))
            if not self.authed():
                return self.send(401, {'error': 'missing or wrong token'})
            try:
                if parts == ['v1', 'acquisitions'] and method == 'GET':
                    return self.send(200, {'items': [public(r) for r in service.store.all()]})
                if parts == ['v1', 'acquisitions'] and method == 'POST':
                    return self.send(*service.request(self.body()))
                if parts == ['v1', 'storage'] and method == 'GET':
                    return self.send(200, service.storage())
                if parts == ['v1', 'compat'] and method == 'POST':
                    service.store.add_compat(self.body())
                    return self.send(201, {'ok': True})
                if parts == ['v1', 'compat'] and method == 'GET':
                    return self.send(200, {'reports': service.store.compat(query.get('experience_id', ''))})
                if len(parts) == 3 and parts[:2] == ['v1', 'acquisitions']:
                    if method == 'GET':
                        row = service.store.get(parts[2])
                        return self.send(200, {'item': public(row)}) if row else self.send(404, {'error': 'no such download'})
                    if method == 'DELETE':
                        return self.send(*service.remove(parts[2], query.get('delete_file') == 'true', query.get('confirm')))
                if len(parts) == 4 and parts[:2] == ['v1', 'acquisitions'] and method == 'POST':
                    if parts[3] == 'rendition':
                        return self.send(*service.make_rendition(parts[2], self.body().get('max_height')))
                    return self.send(*service.action(parts[2], parts[3], self.body()))
                return self.send(404, {'error': 'not found'})
            except ValueError as e:
                return self.send(400, {'error': str(e)})

        def do_GET(self):
            self.route('GET')

        def do_POST(self):
            self.route('POST')

        def do_DELETE(self):
            self.route('DELETE')

    return Handler


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--check-config', action='store_true', help='check the settings and exit')
    parser.add_argument('--setup-library', action='store_true', help='create the Jellyfin VR library if it is missing, then exit')
    args = parser.parse_args(argv)
    try:
        settings = Settings.from_env()
    except ValueError as e:
        print('Configuration error:', e, file=sys.stderr)
        return 2
    service = Service(settings)
    if args.check_config:
        print('Configuration OK:', settings.media_root, '| torrent client:', settings.torrent_client,
              '| Jellyfin:', 'set' if service.jellyfin.configured else 'not set')
        return 0
    if args.setup_library:
        if not service.jellyfin.configured:
            print('Set JELLYFIN_URL and JELLYFIN_API_KEY first', file=sys.stderr)
            return 2
        folder, created = service.jellyfin.ensure_library(settings.library_name, settings.media_root)
        print(('Created' if created else 'Found'), f'the Jellyfin library "{settings.library_name}" at {settings.media_root}')
        return 0
    worker = threading.Thread(target=service.run, daemon=True, name='vr-worker')
    worker.start()
    httpd = ThreadingHTTPServer((settings.listen_host, settings.port), make_handler(service))
    log(f'Cinema VR acquisition service {VERSION} on {settings.listen_host}:{settings.port}, library {settings.media_root}')
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        service.stop.set()
        service.wake.set()
    return 0


if __name__ == '__main__':
    sys.exit(main())
