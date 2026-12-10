"""End-to-end tests: real server, real FFmpeg and cdrdao, pretend CD drive.  Run: python3 tests/test_server.py"""
import json, os, shutil, socket, subprocess, sys, tempfile, time, unittest, uuid
from http.client import HTTPConnection
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVER = HERE.parent / 'config/includes.chroot/opt/discforge/server.py'


class Server(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        (cls.tmp / 'bin').mkdir(); (cls.tmp / 'dev').mkdir(); (cls.tmp / 'dev/sr0').touch()
        fake = cls.tmp / 'bin/cdrdao'
        shutil.copy(HERE / 'fake_cdrdao.sh', fake); fake.chmod(0o755)
        with socket.socket() as s:
            s.bind(('127.0.0.1', 0)); cls.port = s.getsockname()[1]
        cls.state = cls.tmp / 'drive'
        cls.env = dict(os.environ, PATH=f'{cls.tmp}/bin:{os.environ["PATH"]}', DISCFORGE_DATA=str(cls.tmp / 'data'),
                       DISCFORGE_DEV_DIR=str(cls.tmp / 'dev'), DISCFORGE_PORT=str(cls.port),
                       REAL_CDRDAO=shutil.which('cdrdao'), FAKE_STATE=str(cls.state))
        cls.start()
        for name, secs in (('long', 6), ('short', 1)):
            subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', f'sine=d={secs}', str(cls.tmp / f'{name}.mp3')], check=True)

    @classmethod
    def start(cls):
        cls.proc = subprocess.Popen([sys.executable, str(SERVER)], env=cls.env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(100):
            try:
                socket.create_connection(('127.0.0.1', cls.port), 1).close(); break
            except OSError:
                time.sleep(0.1)
        cls.token = (cls.tmp / 'data/pairing.token').read_text().strip()

    @classmethod
    def tearDownClass(cls):
        cls.proc.kill(); shutil.rmtree(cls.tmp)

    def setUp(self):
        self.state.write_text('blank')

    def call(self, method, path, body=None, token=None, headers=None, chunked=False):
        c = HTTPConnection('127.0.0.1', self.port, timeout=30)
        h = {'Authorization': 'Bearer ' + (self.token if token is None else token), **(headers or {})}
        if isinstance(body, dict):
            body, h['Content-Type'] = json.dumps(body).encode(), 'application/json'
        c.request(method, path, body, h, encode_chunked=chunked)
        r = c.getresponse(); data = r.read(); c.close()
        return r.status, (json.loads(data) if r.headers.get_content_type() == 'application/json' else data)

    def upload(self, files, fields=None, cover=None, chunked=False):
        boundary = uuid.uuid4().hex
        parts = []
        for k, v in {'album': 'Night Drive', 'artist': 'Test Band', **(fields or {})}.items():
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode())
        for field, name, data in [('tracks', n, d) for n, d in files] + ([('cover', *cover)] if cover else []):
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"; filename="{name}"\r\n\r\n'.encode() + data + b'\r\n')
        parts.append(f'--{boundary}--\r\n'.encode())
        headers = {'Content-Type': f'multipart/form-data; boundary={boundary}'}
        if chunked:
            headers['Transfer-Encoding'] = 'chunked'
            return self.call('POST', '/api/upload', iter(parts), headers=headers, chunked=True)
        return self.call('POST', '/api/upload', b''.join(parts), headers=headers)

    def audio(self, name='long'):
        return (self.tmp / f'{name}.mp3').read_bytes()

    def album(self, **kw):
        code, r = self.upload([('one.mp3', self.audio()), ('two.mp3', self.audio('short'))], **kw)
        self.assertEqual(code, 201, r)
        return r['job']

    def burn(self, jid, **extra):
        code, r = self.call('POST', f'/api/burn/{jid}', {'confirm': 'BURN AUDIO CD', **extra})
        self.assertEqual(code, 202, r)
        for _ in range(150):
            state = self.call('GET', '/api/burn')[1]['burn']
            if state['state'] in ('done', 'failed', 'cancelled'):
                return state
            time.sleep(0.1)
        self.fail('burn never finished')

    def test_auth(self):
        for path in ('/api/info', '/api/jobs', '/api/drives'):
            self.assertEqual(self.call('GET', path, token='')[0], 401, path)
        self.assertEqual(self.call('GET', '/api/jobs', token=self.token.lower().replace('-', ''))[0], 200)
        code, page = self.call('GET', '/', token='')
        self.assertEqual(code, 200)
        self.assertNotIn(self.token.encode(), page)
        self.assertEqual(self.call('GET', '/health', token='')[1]['status'], 'ok')

    def test_info_reports_disc(self):
        for mode, state in (('blank', 'blank'), ('used', 'used'), ('nodisc', 'none')):
            self.state.write_text(mode)
            self.assertEqual(self.call('GET', '/api/info')[1]['drives'][0]['disc']['state'], state)

    def test_upload_names_order_cover_and_chunked(self):
        files = [('日本の歌.mp3', self.audio()), ('My Song (live).mp3', self.audio('short'))]
        code, r = self.upload(files, {'artist_2': 'Guest', 'year': '2026'}, ('art.png', b'\x89PNG fake'), chunked=True)
        self.assertEqual(code, 201, r)
        tracks = r['job']['tracks']
        self.assertEqual([t['title'] for t in tracks], ['日本の歌', 'My Song (live)'])
        self.assertEqual([t['artist'] for t in tracks], ['Test Band', 'Guest'])
        self.assertAlmostEqual(tracks[0]['seconds'], 6, delta=0.2)
        self.assertEqual(self.call('GET', f'/api/jobs/{r["job"]["id"]}/cover')[1], b'\x89PNG fake')

    def test_bad_uploads_are_rejected_whole(self):
        before = len(self.call('GET', '/api/jobs')[1]['jobs'])
        for files in ([('a.mp3', self.audio()), ('notes.txt', b'hi')], [('broken.mp3', b'not audio' * 99)], []):
            code, r = self.upload(files)
            self.assertEqual(code, 400, r)
        self.assertEqual(len(self.call('GET', '/api/jobs')[1]['jobs']), before)
        self.assertEqual(len(list((self.tmp / 'data/uploads').iterdir())), before)

    def test_burn_writes_valid_disc_layout(self):
        job = self.album(fields={'album': 'Café "Noir" – 夜', 'title_1': 'Back\\slash ’quote’'})
        state = self.burn(job['id'])
        self.assertEqual(state['state'], 'done', state)
        toc = (self.tmp / 'drive.toc').read_text('ascii')
        self.assertIn(r'TITLE "Caf\351 \"Noir\" - ?"', toc)
        self.assertIn('TITLE "Back/slash \'quote\'"', toc)
        self.assertEqual(toc.count('TRACK AUDIO'), 2)
        shown = (self.tmp / 'drive.shown').read_text()
        self.assertNotIn('shorter than 4 seconds', shown)  # the 1 s track was padded
        args = (self.tmp / 'drive.args').read_text()
        self.assertTrue(args.startswith('write ') and '-n' in args.split() and '--eject' in args, args)
        self.assertEqual(self.call('GET', f'/api/jobs/{job["id"]}')[1]['job']['status'], 'burned')
        self.assertEqual(list((self.tmp / 'data/work').iterdir()), [])

    def test_full_length_album_fits_cd_text(self):
        code, r = self.upload([(f'{"very long title " * 6}{n}.mp3', self.audio('short')) for n in range(99)])
        self.assertEqual(code, 201, r)
        self.assertEqual(self.burn(r['job']['id'])['state'], 'done')
        toc = (self.tmp / 'drive.toc').read_text()
        self.assertLess(sum(len(l.split('"', 1)[1]) for l in toc.splitlines() if 'TITLE' in l or 'PERFORMER' in l), 3000)

    def test_simulate_failure_and_bad_disc(self):
        job = self.album()
        self.assertIn('Nothing was written', self.burn(job['id'], simulate=True)['message'])
        self.assertTrue((self.tmp / 'drive.args').read_text().startswith('simulate '))
        for mode, words in (('used', 'not blank'), ('nodisc', 'No disc'), ('writefail', 'could not finish')):
            self.state.write_text(mode)
            state = self.burn(job['id'])
            self.assertEqual(state['state'], 'failed', state)
            self.assertIn(words, state['message'])

    def test_busy_drive_is_protected(self):
        job = self.album()
        self.call('POST', f'/api/burn/{job["id"]}', {'confirm': 'BURN AUDIO CD'})
        for _ in range(100):
            if self.call('GET', '/api/burn')[1]['burn']['state'] == 'writing':
                break
            time.sleep(0.05)
        self.assertEqual(self.call('POST', '/api/burn/cancel', {})[0], 409)
        self.assertEqual(self.call('POST', f'/api/burn/{job["id"]}', {'confirm': 'BURN AUDIO CD'})[0], 409)
        self.assertEqual(self.call('DELETE', f'/api/jobs/{job["id"]}')[0], 409)
        self.assertEqual(self.call('POST', '/api/eject', {})[0], 409)
        while self.call('GET', '/api/burn')[1]['burn']['state'] == 'writing':
            time.sleep(0.1)

    def test_edit_and_delete(self):
        job = self.album()
        a, b = job['tracks']
        code, r = self.call('PATCH', f'/api/jobs/{job["id"]}', {'album': 'Renamed', 'tracks': [{**b, 'title': 'First now'}]})
        self.assertEqual(code, 200, r)
        self.assertEqual([(t['order'], t['title']) for t in r['job']['tracks']], [(1, 'First now')])
        self.assertFalse((self.tmp / 'data/uploads' / job['id'] / a['filename']).exists())
        self.assertEqual(self.call('PATCH', f'/api/jobs/{job["id"]}', {'album': ' '})[0], 400)
        self.assertEqual(self.call('DELETE', f'/api/jobs/{job["id"]}')[0], 200)
        self.assertEqual(self.call('GET', f'/api/jobs/{job["id"]}')[0], 404)

    def test_confirmation_and_bad_input(self):
        job = self.album()
        self.assertEqual(self.call('POST', f'/api/burn/{job["id"]}', {'confirm': 'yes'})[0], 400)
        self.assertEqual(self.call('POST', f'/api/burn/{job["id"]}', {'confirm': 'BURN AUDIO CD', 'device': '/etc/passwd'})[0], 400)
        self.assertEqual(self.call('POST', '/api/burn/..', {'confirm': 'BURN AUDIO CD'})[0], 404)
        self.assertEqual(self.call('GET', '/api/nothing')[0], 404)

    def test_restart_marks_interrupted_burn_and_keeps_token(self):
        job = self.album()
        path = self.tmp / 'data/jobs' / f'{job["id"]}.json'
        path.write_text(json.dumps({**json.loads(path.read_text()), 'status': 'burning'}))
        old = self.token
        type(self).proc.kill(); type(self).proc.wait(); type(self).start()
        self.assertEqual(self.token, old)
        self.assertEqual(self.call('GET', f'/api/jobs/{job["id"]}')[1]['job']['status'], 'interrupted')

    def test_zz_rate_limit(self):
        codes = [self.call('GET', '/api/jobs', token='nope')[0] for _ in range(25)]
        self.assertEqual(codes[-1], 429)


if __name__ == '__main__':
    unittest.main()
