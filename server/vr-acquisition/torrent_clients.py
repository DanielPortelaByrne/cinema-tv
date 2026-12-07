"""Torrent clients for VR acquisitions: the same three Cinema already supports (qBittorrent, Transmission, Deluge).

Each adapter only touches torrents it added itself, in the 'cinema-vr' category or label. None of them log a magnet
or a torrent address. Every method raises TorrentError with a plain reason; the service turns that into a failed state.
"""
import base64
import http.cookiejar
import json
import re
import urllib.parse
import urllib.request

CATEGORY = 'cinema-vr'


class TorrentError(Exception):
    pass


def info_hash(source):
    """The btih of a magnet link, lower-case hex, or None (a .torrent address has none until the client reads it)."""
    m = re.search(r'xt=urn:btih:([0-9a-zA-Z]+)', source or '')
    if not m:
        return None
    h = m.group(1)
    if len(h) == 32:  # base32
        h = base64.b32decode(h.upper()).hex()
    return h.lower()


class Status:
    """A torrent's progress: fraction done, bytes, speed, whether finished, and its files' paths as the client sees them."""

    def __init__(self, progress, done, total, speed, finished, files, error=None):
        self.progress, self.done, self.total, self.speed = progress, done, total, speed
        self.finished, self.files, self.error = finished, files, error


class _Http:
    def __init__(self, base, timeout=20):
        self.base = base.rstrip('/')
        self.timeout = timeout
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def send(self, path, data=None, headers=None, method=None):
        body = None
        if isinstance(data, dict):
            body = urllib.parse.urlencode(data).encode()
        elif isinstance(data, (bytes, str)):
            body = data.encode() if isinstance(data, str) else data
        req = urllib.request.Request(self.base + path, data=body, headers=headers or {}, method=method)
        try:
            with self.opener.open(req, timeout=self.timeout) as r:
                return r.status, r.read().decode('utf-8', 'replace'), dict(r.headers)
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode('utf-8', 'replace'), dict(e.headers)
        except (urllib.error.URLError, OSError) as e:
            raise TorrentError(f'could not reach the torrent client ({type(e).__name__})') from None


class QBittorrent:
    name = 'qbittorrent'

    def __init__(self, url, username, password, save_path):
        self.http, self.username, self.password, self.save_path = _Http(url), username, password, save_path
        self.logged_in = False

    def _call(self, path, form=None):
        for attempt in range(2):
            if not self.logged_in:
                code, body, _ = self.http.send('/api/v2/auth/login', {'username': self.username, 'password': self.password},
                                               {'Referer': self.http.base})
                if code != 200 or body.strip() != 'Ok.':
                    raise TorrentError('qBittorrent refused the login')
                self.logged_in = True
            code, body, _ = self.http.send(path, form, {'Referer': self.http.base})
            if code == 403 and attempt == 0:
                self.logged_in = False
                continue
            if code >= 400:
                raise TorrentError(f'qBittorrent answered {code}')
            return body
        raise TorrentError('qBittorrent refused the login')

    def add(self, source):
        try:
            self._call('/api/v2/torrents/createCategory', {'category': CATEGORY})
        except TorrentError:
            pass  # it already exists
        before = {t['hash'] for t in self._info()}
        self._call('/api/v2/torrents/add', {'urls': source, 'category': CATEGORY, 'savepath': self.save_path, 'paused': 'false'})
        h = info_hash(source)
        if h:
            return h
        after = [t['hash'] for t in self._info() if t['hash'] not in before]
        if not after:
            raise TorrentError('qBittorrent did not take the torrent')
        return after[0]

    def _info(self):
        return json.loads(self._call('/api/v2/torrents/info?category=' + CATEGORY) or '[]')

    def status(self, h):
        rows = [t for t in self._info() if t['hash'] == h]
        if not rows:
            raise TorrentError('the torrent is no longer in qBittorrent')
        t = rows[0]
        files = json.loads(self._call('/api/v2/torrents/files?hash=' + h) or '[]')
        root = t.get('save_path') or self.save_path
        paths = [(root.rstrip('/') + '/' + f['name'], f.get('size', 0)) for f in files]
        state = t.get('state', '')
        return Status(t.get('progress', 0.0), t.get('downloaded', 0), t.get('total_size') or t.get('size'), t.get('dlspeed', 0),
                      t.get('progress', 0) >= 1.0, paths, 'the torrent has an error' if state in ('error', 'missingFiles') else None)

    def pause(self, h):
        try:
            self._call('/api/v2/torrents/stop', {'hashes': h})
        except TorrentError:
            self._call('/api/v2/torrents/pause', {'hashes': h})

    def resume(self, h):
        try:
            self._call('/api/v2/torrents/start', {'hashes': h})
        except TorrentError:
            self._call('/api/v2/torrents/resume', {'hashes': h})

    def remove(self, h, delete_files):
        self._call('/api/v2/torrents/delete', {'hashes': h, 'deleteFiles': 'true' if delete_files else 'false'})


class Transmission:
    name = 'transmission'

    def __init__(self, url, username, password, save_path):
        self.http, self.save_path = _Http(url), save_path
        self.session = ''
        self.auth = 'Basic ' + base64.b64encode(f'{username}:{password}'.encode()).decode() if username else None

    def _rpc(self, method, arguments):
        for _ in range(2):
            headers = {'X-Transmission-Session-Id': self.session, 'Content-Type': 'application/json'}
            if self.auth:
                headers['Authorization'] = self.auth
            code, body, h = self.http.send('/transmission/rpc', json.dumps({'method': method, 'arguments': arguments}), headers)
            if code == 409:
                self.session = h.get('X-Transmission-Session-Id', '')
                continue
            if code == 401:
                raise TorrentError('Transmission refused the login')
            if code >= 400:
                raise TorrentError(f'Transmission answered {code}')
            reply = json.loads(body)
            if reply.get('result') != 'success':
                raise TorrentError('Transmission: ' + str(reply.get('result'))[:80])
            return reply.get('arguments', {})
        raise TorrentError('Transmission kept changing its session')

    def add(self, source):
        args = self._rpc('torrent-add', {'filename': source, 'download-dir': self.save_path, 'labels': [CATEGORY], 'paused': False})
        t = args.get('torrent-added') or args.get('torrent-duplicate') or {}
        if not t.get('hashString'):
            raise TorrentError('Transmission did not take the torrent')
        return t['hashString'].lower()

    def status(self, h):
        got = self._rpc('torrent-get', {'ids': [h], 'fields': ['percentDone', 'downloadedEver', 'totalSize', 'rateDownload',
                                                                'downloadDir', 'files', 'error', 'errorString', 'isFinished', 'leftUntilDone']})
        rows = got.get('torrents') or []
        if not rows:
            raise TorrentError('the torrent is no longer in Transmission')
        t = rows[0]
        paths = [(t['downloadDir'].rstrip('/') + '/' + f['name'], f.get('length', 0)) for f in t.get('files', [])]
        return Status(t.get('percentDone', 0.0), t.get('downloadedEver', 0), t.get('totalSize'), t.get('rateDownload', 0),
                      t.get('leftUntilDone', 1) == 0 and t.get('percentDone', 0) >= 1.0, paths,
                      'the torrent has an error' if t.get('error') else None)

    def pause(self, h):
        self._rpc('torrent-stop', {'ids': [h]})

    def resume(self, h):
        self._rpc('torrent-start', {'ids': [h]})

    def remove(self, h, delete_files):
        self._rpc('torrent-remove', {'ids': [h], 'delete-local-data': bool(delete_files)})


class Deluge:
    name = 'deluge'

    def __init__(self, url, username, password, save_path):
        self.http, self.password, self.save_path = _Http(url), password, save_path
        self.counter = 0
        self.logged_in = False

    def _rpc(self, method, params):
        if not self.logged_in and method != 'auth.login':
            if not self._rpc('auth.login', [self.password]):
                raise TorrentError('Deluge refused the login')
            self.logged_in = True
        self.counter += 1
        code, body, _ = self.http.send('/json', json.dumps({'method': method, 'params': params, 'id': self.counter}),
                                       {'Content-Type': 'application/json'})
        if code >= 400:
            raise TorrentError(f'Deluge answered {code}')
        reply = json.loads(body)
        if reply.get('error'):
            raise TorrentError('Deluge: ' + str((reply['error'] or {}).get('message', 'error'))[:80])
        return reply.get('result')

    def add(self, source):
        options = {'download_location': self.save_path, 'add_paused': False}
        if source.startswith('magnet:'):
            h = self._rpc('core.add_torrent_magnet', [source, options])
        else:
            h = self._rpc('core.add_torrent_url', [source, options])
        if not h:
            raise TorrentError('Deluge did not take the torrent')
        try:
            self._rpc('label.add', [CATEGORY])
        except TorrentError:
            pass
        try:
            self._rpc('label.set_torrent', [h, CATEGORY])
        except TorrentError:
            pass  # the Label plugin is optional
        return h.lower()

    def status(self, h):
        t = self._rpc('core.get_torrent_status', [h, ['progress', 'total_done', 'total_wanted', 'download_payload_rate',
                                                       'save_path', 'files', 'state', 'is_finished']])
        if not t:
            raise TorrentError('the torrent is no longer in Deluge')
        paths = [(t['save_path'].rstrip('/') + '/' + f['path'], f.get('size', 0)) for f in t.get('files', [])]
        return Status(t.get('progress', 0) / 100.0, t.get('total_done', 0), t.get('total_wanted'), t.get('download_payload_rate', 0),
                      bool(t.get('is_finished')), paths, 'the torrent has an error' if t.get('state') == 'Error' else None)

    def pause(self, h):
        self._rpc('core.pause_torrent', [[h]])

    def resume(self, h):
        self._rpc('core.resume_torrent', [[h]])

    def remove(self, h, delete_files):
        self._rpc('core.remove_torrent', [h, bool(delete_files)])


CLIENTS = {'qbittorrent': QBittorrent, 'transmission': Transmission, 'deluge': Deluge}


def make(kind, url, username, password, save_path):
    if not kind or kind == 'none':
        return None
    if kind not in CLIENTS:
        raise ValueError(f'TORRENT_CLIENT must be one of {", ".join(CLIENTS)} or none')
    return CLIENTS[kind](url, username, password, save_path)
