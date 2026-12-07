import hashlib
import json
import os
import tempfile
import threading
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import torrent_clients
import vr_acquisition as vr

VIDEO = bytes(range(256)) * 4096          # 1 MiB of "video"
TOKEN = 'test-token-0123456789'


class FileServer(BaseHTTPRequestHandler):
    """Serves /video.mp4 with Range support, /gone (403), /page (an HTML page), /poster.jpg."""
    requests = []

    def log_message(self, *a):
        pass

    def do_GET(self):
        FileServer.requests.append((self.path, self.headers.get('Range')))
        if self.path.startswith('/gone'):
            self.send_response(403); self.end_headers(); return
        if self.path.startswith('/page'):
            body = b'<html>sign in</html>'
            self.send_response(200); self.send_header('Content-Type', 'text/html'); self.send_header('Content-Length', str(len(body)))
            self.end_headers(); self.wfile.write(body); return
        if self.path.startswith('/poster.jpg'):
            self.send_response(200); self.send_header('Content-Type', 'image/jpeg'); self.send_header('Content-Length', '3')
            self.end_headers(); self.wfile.write(b'jpg'); return
        start = 0
        rng = self.headers.get('Range')
        if rng:
            start = int(rng.split('=')[1].split('-')[0])
            self.send_response(206)
            self.send_header('Content-Range', f'bytes {start}-{len(VIDEO) - 1}/{len(VIDEO)}')
        else:
            self.send_response(200)
        self.send_header('Content-Type', 'video/mp4')
        self.send_header('Content-Length', str(len(VIDEO) - start))
        self.end_headers()
        self.wfile.write(VIDEO[start:])


class FakeJellyfin:
    configured = True

    def __init__(self):
        self.notified, self.items, self.deleted = [], {}, []

    def library(self, name):
        return {'Name': name, 'ItemId': 'lib1'}

    def notify(self, path):
        self.notified.append(str(path))
        self.items[os.path.realpath(str(path))] = 'item-' + str(len(self.items) + 1)

    def find_item(self, library_id, path):
        return self.items.get(os.path.realpath(str(path)))

    def delete_item(self, item_id):
        self.deleted.append(item_id)


class FakeTorrent:
    name = 'qbittorrent'

    def __init__(self, path):
        self.path, self.added, self.removed = path, [], []

    def add(self, source):
        self.added.append(source)
        return 'abc123'

    def status(self, h):
        return torrent_clients.Status(1.0, len(VIDEO), len(VIDEO), 0, True, [('/downloads/vr/Festival.mkv', len(VIDEO)), ('/downloads/vr/info.txt', 10)])

    def pause(self, h):
        pass

    def resume(self, h):
        pass

    def remove(self, h, delete_files):
        self.removed.append(h)


def fake_probe(path, ffprobe):
    data = Path(path).read_bytes()[:16]
    if data != VIDEO[:16]:
        raise ValueError('the file is not a readable video')
    return {'codec': 'hevc', 'width': 8192, 'height': 4096, 'fps': 60.0, 'duration_sec': 600, 'container': 'mov',
            'embedded': {'spherical': 'equirectangular', 'bound_left': 0.25, 'bound_right': 0.25, 'stereo3d': 'side by side'}}


class ServiceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = ThreadingHTTPServer(('127.0.0.1', 0), FileServer)
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()
        cls.base = f'http://127.0.0.1:{cls.httpd.server_port}'

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.media = root / 'Media' / 'VR Experiences'
        self.imports = root / 'imports'
        self.imports.mkdir()
        self.torrent_dir = root / 'torrents'
        self.torrent_dir.mkdir()
        (self.torrent_dir / 'Festival.mkv').write_bytes(VIDEO)
        self.settings = vr.Settings(media_root=self.media, state_root=root / 'state', token=TOKEN, min_free_gb=0,
                                    import_roots=(os.path.realpath(self.imports),), jellyfin_url='http://jf', jellyfin_key='k',
                                    torrent_save_path='/downloads/vr', torrent_local_path=str(self.torrent_dir))
        self.jf = FakeJellyfin()
        self.torrent = FakeTorrent(self.torrent_dir)
        self.svc = vr.Service(self.settings, jellyfin=self.jf, torrent=self.torrent)
        self.svc.probe = fake_probe
        FileServer.requests = []

    def tearDown(self):
        self.svc.store.db.close()
        self.tmp.cleanup()

    def req(self, **kw):
        body = {'experience_id': 'deovr-x:1', 'provider_id': 'deovr-x', 'content_id': '1', 'title': 'Warehouse Night',
                'strategy': 'link', 'source': self.base + '/video.mp4?sig=SECRET', 'quality': '8K',
                'format': {'projection': 'EQUIRECT_180', 'stereo': 'SIDE_BY_SIDE', 'fov': None, 'swap': False, 'source': 'PROVIDER'},
                'metadata': {'description': 'A night out', 'tags': ['techno'], 'creator': 'Studio', 'artwork': None}}
        body.update(kw)
        return self.svc.request(body)

    def run_one(self):
        row = self.svc.store.next_queued()
        self.assertIsNotNone(row)
        self.svc.process(row)
        return self.svc.store.get(row['id'])

    def test_a_link_goes_all_the_way_to_available(self):
        code, out = self.req()
        self.assertEqual(201, code)
        self.assertEqual('queued', out['item']['status'])
        self.assertEqual('127.0.0.1', out['item']['source_host'])
        self.assertNotIn('SECRET', json.dumps(out))
        row = self.run_one()
        self.assertEqual('available', row['status'])
        self.assertEqual('item-1', row['jellyfin_item_id'])
        self.assertIsNone(row['source'], 'the address is forgotten once it is in the library')
        final = Path(row['final_path'])
        self.assertEqual('Warehouse Night_180_LR.mp4', final.name)
        self.assertEqual(VIDEO, final.read_bytes(), 'the original is kept byte for byte')
        sidecar = json.loads(final.with_name('Warehouse Night_180_LR.vr.json').read_text())
        self.assertEqual('EQUIRECT_180', sidecar['format']['projection'])
        self.assertEqual('EQUIRECT_180', sidecar['embedded_format']['projection'])
        self.assertIn('<tag>techno</tag>', final.with_suffix('.nfo').read_text())
        self.assertEqual([], list(self.svc.incoming.iterdir()))
        self.assertEqual(1, vr.public(row)['progress'])

    def test_a_partial_download_resumes_with_a_range(self):
        _, out = self.req()
        part = self.svc.incoming / (out['item']['id'] + '.part')
        part.write_bytes(VIDEO[:300_000])
        row = self.run_one()
        self.assertEqual('available', row['status'])
        self.assertEqual(VIDEO, Path(row['final_path']).read_bytes())
        self.assertEqual('bytes=300000-', FileServer.requests[-1][1])

    def test_an_expired_link_says_so_and_a_fresh_one_carries_on(self):
        _, out = self.req(source=self.base + '/gone?sig=SECRET')
        row = self.run_one()
        self.assertEqual('expired', row['status'])
        self.assertIn('fresh link', row['error'])
        code, _ = self.svc.action(row['id'], 'retry', {})
        self.assertEqual(200, code)   # the old link is still there to retry
        self.svc.store.update(row['id'], status='expired')
        code, out = self.svc.action(row['id'], 'retry', {'source': self.base + '/video.mp4?sig=NEW'})
        self.assertEqual('queued', out['item']['status'])
        self.assertEqual('available', self.run_one()['status'])

    def test_a_web_page_instead_of_a_video_is_an_expired_link(self):
        self.req(source=self.base + '/page')
        self.assertEqual('expired', self.run_one()['status'])

    def test_duplicates_are_refused_until_the_first_fails(self):
        self.req()
        code, out = self.req()
        self.assertEqual(409, code)
        self.assertEqual('Warehouse Night', out['item']['title'])
        self.svc.store.update(out['item']['id'], status='failed')
        self.assertEqual(201, self.req()[0])

    def test_server_files_are_imported_without_moving_the_original(self):
        original = self.imports / 'Club_180_SBS.mp4'
        original.write_bytes(VIDEO)
        self.assertEqual(400, self.req(strategy='path', source='/etc/passwd')[0])
        self.assertEqual(400, self.req(strategy='path', source=str(self.imports / '..' / 'torrents' / 'Festival.mkv'))[0])
        code, _ = self.req(strategy='path', source=str(original))
        self.assertEqual(201, code)
        row = self.run_one()
        self.assertEqual('available', row['status'])
        self.assertTrue(original.exists(), 'the file to import stays where it was')
        self.assertEqual(VIDEO, Path(row['final_path']).read_bytes())

    def test_not_a_video_fails_with_a_reason(self):
        self.svc.probe = lambda p, f: (_ for _ in ()).throw(ValueError('the file has no video in it'))
        self.req()
        row = self.run_one()
        self.assertEqual('failed', row['status'])
        self.assertEqual('the file has no video in it', row['error'])

    def test_a_wrong_checksum_is_damage(self):
        self.req(sha256='0' * 64)
        row = self.run_one()
        self.assertEqual('failed', row['status'])
        self.assertIn('checksum', row['error'])
        self.req(experience_id='deovr-x:2', sha256=hashlib.sha256(VIDEO).hexdigest())
        self.assertEqual('available', self.run_one()['status'])

    def test_no_room_is_refused_before_downloading(self):
        svc = vr.Service(vr.Settings(media_root=self.media, state_root=Path(self.tmp.name) / 's2', token=TOKEN, min_free_gb=10**9),
                         jellyfin=self.jf, torrent=None)
        svc.probe = fake_probe
        svc.request({'experience_id': 'a:1', 'title': 'Big', 'strategy': 'link', 'source': self.base + '/video.mp4'})
        row = svc.store.next_queued()
        svc.process(row)
        self.assertEqual('failed', svc.store.get(row['id'])['status'])
        self.assertIn('not enough space', svc.store.get(row['id'])['error'])
        svc.store.db.close()

    def test_torrents_use_the_existing_client_and_keep_seeding(self):
        code, out = self.req(experience_id='links:t', strategy='torrent', source='magnet:?xt=urn:btih:ABC&dn=x', format=None)
        self.assertEqual('magnet link', out['item']['source_host'])
        row = self.run_one()
        self.assertEqual('available', row['status'])
        self.assertEqual(['magnet:?xt=urn:btih:ABC&dn=x'], self.torrent.added)
        self.assertTrue((self.torrent_dir / 'Festival.mkv').exists(), 'the torrent keeps its own copy')
        self.assertTrue(Path(row['final_path']).name.endswith('_180_LR.mp4') or Path(row['final_path']).name.endswith('_180_LR.mkv'),
                        'the file\'s own metadata named it')

    def test_restart_mid_import_is_idempotent(self):
        self.req()
        row = self.svc.store.next_queued()
        self.svc.download_http(self.svc.store.get(row['id']))
        # Crash while verifying: the partial is still there.
        self.svc.store.update(row['id'], status='verifying')
        self.svc.recover()
        self.assertEqual('queued', self.svc.store.get(row['id'])['status'])
        self.assertEqual('available', self.run_one()['status'])
        n = len(FileServer.requests)
        # Crash after the move, before Jellyfin answered: it waits for Jellyfin, it does not download again.
        self.svc.store.update(row['id'], status='importing', jellyfin_item_id=None)
        self.svc.recover()
        self.assertEqual('importing', self.svc.store.get(row['id'])['status'])
        self.svc.finish_import(self.svc.store.get(row['id']))
        self.assertEqual('available', self.svc.store.get(row['id'])['status'])
        self.assertEqual(n, len(FileServer.requests))

    def test_deleting_a_file_needs_its_title(self):
        self.req()
        row = self.run_one()
        self.assertEqual(400, self.svc.remove(row['id'], True, 'wrong')[0])
        self.assertTrue(Path(row['final_path']).exists())
        code, out = self.svc.remove(row['id'], True, 'Warehouse Night')
        self.assertEqual(200, code)
        self.assertFalse(Path(row['final_path']).exists())
        self.assertFalse(Path(row['final_path']).with_suffix('.nfo').exists())
        self.assertEqual(['item-1'], self.jf.deleted)

    def test_pause_resume_cancel(self):
        _, out = self.req()
        id_ = out['item']['id']
        self.assertEqual('paused', self.svc.action(id_, 'pause', {})[1]['item']['status'])
        self.assertIsNone(self.svc.store.next_queued())
        self.assertEqual('queued', self.svc.action(id_, 'resume', {})[1]['item']['status'])
        self.assertEqual('cancelled', self.svc.action(id_, 'cancel', {})[1]['item']['status'])
        self.assertEqual(409, self.svc.action(id_, 'pause', {})[0])

    def test_manual_needs_a_person(self):
        code, out = self.req(experience_id='xrave:1', strategy='manual', source=None)
        self.assertEqual('manual_action_required', out['item']['status'])
        code, out = self.svc.action(out['item']['id'], 'retry', {'source': self.base + '/video.mp4'})
        self.assertEqual('queued', out['item']['status'])
        self.assertEqual('available', self.run_one()['status'])

    def test_http_api_needs_the_token_and_never_shows_sources(self):
        api = ThreadingHTTPServer(('127.0.0.1', 0), vr.make_handler(self.svc))
        threading.Thread(target=api.serve_forever, daemon=True).start()
        base = f'http://127.0.0.1:{api.server_port}'

        def call(method, path, body=None, token=TOKEN):
            req = urllib.request.Request(base + path, data=json.dumps(body).encode() if body is not None else None, method=method,
                                         headers={'Authorization': 'Bearer ' + token} if token else {})
            try:
                with urllib.request.urlopen(req) as r:
                    return r.status, json.loads(r.read())
            except urllib.error.HTTPError as e:
                return e.code, json.loads(e.read())
        try:
            self.assertEqual(401, call('GET', '/v1/acquisitions', token=None)[0])
            self.assertEqual(401, call('GET', '/v1/acquisitions', token='nope')[0])
            code, health = call('GET', '/health', token=None)
            self.assertEqual(200, code)
            self.assertNotIn('storage', health)
            self.assertIn('storage', call('GET', '/health')[1])
            code, out = call('POST', '/v1/acquisitions', {'experience_id': 'x:1', 'title': 'T', 'strategy': 'link',
                                                         'source': 'https://dl.example.com/a.mp4?token=SECRET'})
            self.assertEqual(201, code)
            listing = call('GET', '/v1/acquisitions')[1]
            self.assertNotIn('SECRET', json.dumps(listing))
            self.assertEqual('dl.example.com', listing['items'][0]['source_host'])
            self.assertEqual(201, call('POST', '/v1/compat', {'experience_id': 'x:1', 'ok': True, 'dropped_frames': 3})[0])
            self.assertEqual(3, call('GET', '/v1/compat?experience_id=x:1')[1]['reports'][0]['dropped_frames'])
        finally:
            api.shutdown()


class ProbeTest(unittest.TestCase):
    def test_spherical_side_data_becomes_a_format(self):
        info = vr.summarise_probe({
            'format': {'duration': '600.0', 'bit_rate': '80000000', 'format_name': 'mov,mp4,m4a', 'size': '6000000000'},
            'streams': [
                {'codec_type': 'video', 'codec_name': 'hevc', 'profile': 'Main 10', 'width': 8192, 'height': 4096, 'avg_frame_rate': '60/1',
                 'side_data_list': [{'side_data_type': 'Spherical Mapping', 'projection': 'equirectangular', 'bound_left': 1073741824, 'bound_right': 1073741824},
                                    {'side_data_type': 'Stereo 3D', 'type': 'side by side'}]},
                {'codec_type': 'audio', 'codec_name': 'aac', 'channels': 2}]})
        self.assertEqual(60.0, info['fps'])
        self.assertEqual('AAC 2ch', info['audio'])
        self.assertEqual({'projection': 'EQUIRECT_180', 'stereo': 'SIDE_BY_SIDE', 'fov': None, 'swap': False, 'source': 'EMBEDDED'},
                         vr.embedded_format(info))

    def test_no_video_or_no_length_is_refused(self):
        with self.assertRaises(ValueError):
            vr.summarise_probe({'format': {'duration': '5'}, 'streams': [{'codec_type': 'audio'}]})
        with self.assertRaises(ValueError):
            vr.summarise_probe({'format': {}, 'streams': [{'codec_type': 'video', 'codec_name': 'h264'}]})

    def test_names_and_flags(self):
        self.assertEqual('a b', vr.safe_name('a/b'))
        self.assertEqual('_fisheye190_LR', vr.format_flags({'projection': 'FISHEYE', 'fov': 190, 'stereo': 'SIDE_BY_SIDE'}))
        self.assertEqual('', vr.format_flags(None))
        self.assertEqual('magnet link', vr.host_of('magnet:?xt=urn:btih:x'))
        self.assertEqual('cdn.example.com', vr.host_of('https://cdn.example.com/a?t=1'))
        self.assertEqual('ab' * 20, torrent_clients.info_hash('magnet:?xt=urn:btih:' + 'AB' * 20))

    def test_settings_need_a_token_and_a_folder(self):
        with self.assertRaises(ValueError):
            vr.Settings.from_env({'VR_MEDIA_ROOT': '/tmp/x', 'VR_API_TOKEN': 'short'})
        with self.assertRaises(ValueError):
            vr.Settings.from_env({'VR_API_TOKEN': TOKEN})
        s = vr.Settings.from_env({'VR_MEDIA_ROOT': '/tmp/x', 'VR_API_TOKEN': TOKEN, 'TORRENT_CLIENT': 'Deluge'})
        self.assertEqual('deluge', s.torrent_client)
        self.assertNotIn(TOKEN, repr(s))


if __name__ == '__main__':
    unittest.main()
