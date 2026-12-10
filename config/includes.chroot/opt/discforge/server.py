#!/usr/bin/python3
"""DiscForge LAN API and web app. Audio-CD authoring uses FFmpeg + cdrdao DAO."""
from collections import deque
from pathlib import Path
import hmac, json, os, re, secrets, shutil, signal, subprocess, tempfile, threading, time, unicodedata, uuid

from flask import Flask, jsonify, request, send_file, send_from_directory
from werkzeug.exceptions import HTTPException

VERSION = '1.2'
ROOT = Path(os.environ.get('DISCFORGE_DATA', '/var/lib/discforge'))
DEV_DIR = Path(os.environ.get('DISCFORGE_DEV_DIR', '/dev'))  # overridden by the tests
UPLOADS, JOBS, WORK, TMP = (ROOT / n for n in ('uploads', 'jobs', 'work', 'tmp'))
for p in (UPLOADS, JOBS, WORK, TMP):
    p.mkdir(parents=True, exist_ok=True)
tempfile.tempdir = str(TMP)  # keep big uploads out of the small /tmp

ALLOWED = {'.mp3', '.wav', '.flac', '.m4a', '.ogg', '.opus', '.aac', '.aif', '.aiff', '.ape', '.wma'}
COVERS = {'.jpg', '.jpeg', '.png', '.webp'}
CONFIRM = 'BURN AUDIO CD'
MAX_TRACKS = 99
MIN_TRACK_SECONDS = 4          # Red Book minimum; cdrdao refuses shorter tracks
CD_SECONDS = 80 * 60           # a standard 700 MB blank
BUSY = ('converting', 'burning')
# Uploaded albums are deleted this many seconds after upload (0 turns it off).
TTL = int(os.environ.get('DISCFORGE_TTL', '3600'))


# ---------------------------------------------------------------- pairing token
ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'  # no 0/O or 1/I/L look-alikes
# A fixed token baked into the image (see build.sh) survives every reboot.
TOKEN_FILE = Path(os.environ.get('DISCFORGE_TOKEN_FILE') or ROOT / 'pairing.token')


def load_token():
    if not TOKEN_FILE.exists() or not TOKEN_FILE.read_text().strip():
        raw = ''.join(secrets.choice(ALPHABET) for _ in range(12))
        fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, 'w') as f:
            f.write('-'.join(raw[i:i + 4] for i in (0, 4, 8)) + '\n')
    return TOKEN_FILE.read_text().strip()


def normal_token(value):
    return re.sub(r'[\s-]', '', value or '').upper().encode()


TOKEN = load_token()
failures = {}  # client address -> deque of failed-login times


# ---------------------------------------------------------------- app and errors
app = Flask(__name__, static_folder=None)
app.config['MAX_CONTENT_LENGTH'] = 2 * 1024 * 1024 * 1024
STATIC = Path(__file__).resolve().parent / 'static'


class ApiError(Exception):
    def __init__(self, message, code=400, **extra):
        super().__init__(message)
        self.message, self.code, self.extra = message, code, extra


@app.errorhandler(ApiError)
def api_error(e):
    return jsonify(error=e.message, **e.extra), e.code


@app.errorhandler(HTTPException)
def http_error(e):
    message = 'Upload is larger than 2 GB.' if e.code == 413 else e.description
    return jsonify(error=message), e.code


@app.errorhandler(Exception)
def unexpected_error(e):
    app.logger.exception('Unhandled error')
    return jsonify(error=f'Server error: {e}'), 500


@app.before_request
def require_token():
    if not request.path.startswith('/api/'):
        return
    who, now = request.remote_addr or '?', time.time()
    recent = failures.setdefault(who, deque())
    while recent and now - recent[0] > 300:
        recent.popleft()
    if len(recent) >= 20:
        raise ApiError('Too many wrong tokens. Wait five minutes and try again.', 429)
    header = request.headers.get('Authorization', '')
    given = header[7:] if header.startswith('Bearer ') else ''
    if not hmac.compare_digest(normal_token(given), normal_token(TOKEN)):
        if given:
            recent.append(now)
        raise ApiError('Wrong or missing pairing token. Run "discforge-pairing" on the DiscForge PC to see it.', 401)
    recent.clear()


@app.after_request
def headers(response):
    response.headers['X-Content-Type-Options'] = 'nosniff'
    response.headers['Cache-Control'] = 'no-store'
    return response


# ---------------------------------------------------------------- job storage
job_lock = threading.RLock()


def job_path(jid):
    if not re.fullmatch(r'[0-9a-f]{12}', jid):
        raise ApiError('Album not found.', 404)
    return JOBS / f'{jid}.json'


def load_job(jid):
    try:
        job = json.loads(job_path(jid).read_text(encoding='utf-8'))
    except (OSError, ValueError):
        raise ApiError('Album not found.', 404)
    job.setdefault('created', 0)
    job.setdefault('burn_log', '')
    return job


def save_job(job):
    with job_lock:
        path = job_path(job['id'])
        tmp = path.with_suffix('.tmp')
        tmp.write_text(json.dumps(job, indent=2), encoding='utf-8')
        tmp.replace(path)


def read_jobs():
    result = []
    for f in JOBS.glob('*.json'):
        try:
            result.append(load_job(f.stem))
        except ApiError:
            pass
    return sorted(result, key=lambda j: j['created'], reverse=True)


# A power cut or restart mid-burn must not leave an album stuck as "burning".
for stale in read_jobs():
    if stale.get('status') in BUSY:
        stale['status'] = 'interrupted'
        save_job(stale)


def safe_text(value, limit=120):
    return re.sub(r'[\x00-\x1f\x7f]+', ' ', str(value or '')).strip()[:limit]


def probe_seconds(path):
    """Duration of the first audio stream, or None if FFmpeg cannot read it."""
    try:
        proc = subprocess.run(
            ['ffprobe', '-v', 'error', '-protocol_whitelist', 'file', '-select_streams', 'a:0',
             '-show_entries', 'stream=codec_type:format=duration', '-of', 'json', str(path)],
            capture_output=True, text=True, timeout=60)
        data = json.loads(proc.stdout or '{}')
        if proc.returncode or not data.get('streams'):
            return None
        return round(float(data['format']['duration']), 2)
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired):
        return None


# ---------------------------------------------------------------- drives
def run(args, timeout=60):
    try:
        return subprocess.run(args, text=True, errors='replace', stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, timeout=timeout, check=False).stdout
    except Exception as e:
        return str(e)


def drive_paths():
    return [str(p) for p in sorted(DEV_DIR.glob('sr[0-9]*')) if re.fullmatch(r'sr\d+', p.name)]


def parse_disc(info):
    """Turn `cdrdao disk-info` text into something a person can act on."""
    def field(name):
        m = re.search(rf'^{name}\s*:\s*(.+)$', info, re.M)
        return m.group(1).strip() if m else ''
    empty, total, rewritable = field('CD-R empty'), field('Total Capacity'), field('CD-RW')
    cap = re.match(r'(\d+):(\d+):(\d+)', total)
    seconds = int(cap.group(1)) * 60 + int(cap.group(2)) if cap else None
    if empty.startswith('yes'):
        state, message = 'blank', 'Blank disc ready'
    elif empty.startswith('no'):
        state, message = 'used', 'This disc already has data on it'
    else:
        state, message = 'none', 'No disc detected'
    return {'state': state, 'message': message, 'capacity_seconds': seconds,
            'rewritable': rewritable.startswith('yes')}


def probe_drive(device):
    info = run(['cdrdao', 'disk-info', '--device', device], 40) if shutil.which('cdrdao') else 'cdrdao is not installed'
    caps = run(['wodim', '-prcap', f'dev={device}'], 20) if shutil.which('wodim') else ''
    text = re.search(r"Supports writing CD-?TEXT|CD-Text", caps, re.I)
    model = re.search(r"Vendor_info\s*:\s*'([^']*)'.*?Identifi\w*ation\s*:\s*'([^']*)'", caps, re.S)
    return {'device': device, 'name': ' '.join(x.strip() for x in model.groups()) if model else device,
            'disc': parse_disc(info), 'cd_text_reported': bool(text),
            'capabilities': caps[-5000:], 'disc_info': info[-3000:]}


probe_lock = threading.Lock()
drive_cache = []


def drives():
    """Never touch the drive while a burn is running: it can ruin the disc."""
    global drive_cache
    if burn.active():
        return drive_cache
    with probe_lock:
        drive_cache = [probe_drive(d) for d in drive_paths()]
        return drive_cache


# ---------------------------------------------------------------- CD-Text / TOC
PUNCTUATION = str.maketrans({'‘': "'", '’': "'", '“': '"', '”': '"',
                             '–': '-', '—': '-', '…': '...'})


def latin1(text, limit):
    """CD-Text here is ISO-8859-1. Keep what fits, simplify what does not."""
    out = []
    for ch in unicodedata.normalize('NFC', str(text)).translate(PUNCTUATION):
        if 32 <= ord(ch) < 127 or 160 <= ord(ch) < 256:
            out.append(ch)
        else:
            plain = ''.join(c for c in unicodedata.normalize('NFKD', ch) if 32 <= ord(c) < 127)
            out.append(plain or '?')
    return ''.join(out)[:limit]


def q(text, limit=80, fallback='Untitled'):
    """Quote a CD-Text string. Non-ASCII goes in as octal, which cdrdao 1.2.4 and 1.2.5 both accept."""
    out = []
    for ch in latin1(text, limit).strip() or fallback:
        if ch == '"':
            out.append('\\"')
        elif ch == '\\':
            out.append('/')
        elif ord(ch) < 127:
            out.append(ch)
        else:
            out.append('\\%03o' % ord(ch))
    return '"' + ''.join(out) + '"'


def build_toc(job, wav_names):
    # A CD-Text block holds about 3 KB for the whole disc, so long albums get shorter strings.
    limit = max(10, min(80, 2600 // (2 * (len(job['tracks']) + 1))))

    def text_block(title, performer, fallback, extra=()):
        return ['CD_TEXT {', *extra, '  LANGUAGE 0 {',
                f'    TITLE {q(title, limit, fallback)}',
                f'    PERFORMER {q(performer, limit, "Unknown artist")}', '  }', '}']

    lines = ['CD_DA'] + text_block(job['album'], job['artist'], 'Untitled album', ['  LANGUAGE_MAP { 0 : EN }'])
    for n, (track, wav) in enumerate(zip(job['tracks'], wav_names), 1):
        lines += ['', 'TRACK AUDIO'] + text_block(track['title'], track.get('artist') or job['artist'], f'Track {n}')
        lines.append(f'FILE "{wav}" 0')
    return '\n'.join(lines) + '\n'


# ---------------------------------------------------------------- burning
class Cancelled(Exception):
    pass


class Burn:
    """One background burn (or test run) at a time, with progress the apps can poll."""

    def __init__(self):
        self.guard = threading.Lock()
        self.cancel = threading.Event()
        self.state = {'state': 'idle', 'job_id': None, 'percent': 0, 'message': '', 'simulate': False}

    def active(self):
        return self.state['state'] in ('preparing', 'converting', 'writing')

    def update(self, **changes):
        self.state = {**self.state, **changes}

    def start(self, job, device, speed, simulate):
        with self.guard:
            if self.active():
                raise ApiError('A burn is already in progress.', 409)
            self.cancel.clear()
            self.state = {'state': 'preparing', 'job_id': job['id'], 'album': job['album'], 'percent': 0,
                          'message': 'Checking the disc', 'simulate': simulate}
        threading.Thread(target=self.work, args=(job, device, speed, simulate), daemon=True).start()

    def check_cancel(self):
        if self.cancel.is_set():
            raise Cancelled()

    def command(self, args, timeout, on_line=None, cwd=None, cancellable=True):
        """Run a tool, feeding each output line (or \\r progress update) to on_line."""
        proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, cwd=cwd,
                                start_new_session=True)
        timed_out = threading.Event()

        def stop():
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass

        def expire():
            timed_out.set()
            stop()

        def watch_cancel():
            while proc.poll() is None:
                if self.cancel.wait(0.3):
                    stop()
                    return

        timer = threading.Timer(timeout, expire)
        timer.start()
        if cancellable:
            threading.Thread(target=watch_cancel, daemon=True).start()
        log, pending = deque(maxlen=200), b''
        try:
            while True:
                chunk = proc.stdout.read1(4096)
                pending += chunk
                *lines, pending = re.split(rb'[\r\n]', pending)
                if not chunk:
                    lines.append(pending)
                for raw in lines:
                    line = raw.decode('utf-8', 'replace').strip()
                    if line:
                        log.append(line)
                        if on_line:
                            on_line(line)
                if not chunk:
                    break
            proc.wait()
        finally:
            timer.cancel()
        if cancellable:
            self.check_cancel()
        if timed_out.is_set():
            log.append(f'Stopped: no result after {timeout} seconds.')
        return (1 if timed_out.is_set() else proc.returncode), '\n'.join(log)

    def work(self, job, device, speed, simulate):
        work = WORK / job['id']
        log, stage = '', 'conversion_failed'
        try:
            shutil.rmtree(work, ignore_errors=True)
            work.mkdir()
            disc = parse_disc(run(['cdrdao', 'disk-info', '--device', device], 40))
            if disc['state'] == 'none':
                raise ApiError('No disc found. Insert a blank CD-R, wait a few seconds and try again.')
            if disc['state'] == 'used':
                raise ApiError('This disc is not blank. Insert a blank CD-R.')
            total = sum(max(t.get('seconds') or 0, MIN_TRACK_SECONDS) for t in job['tracks'])
            capacity = disc['capacity_seconds'] or CD_SECONDS
            if total > capacity:
                raise ApiError(f'The album is {int(total // 60)} min but this disc holds {capacity // 60} min.')

            job.update(status='converting', burn_log='')
            save_job(job)
            wavs, count = [], len(job['tracks'])
            for n, track in enumerate(job['tracks'], 1):
                self.check_cancel()
                self.update(state='converting', percent=int((n - 1) * 100 / count),
                            message=f'Preparing track {n} of {count}')
                wav = f'track{n:02d}.wav'
                code, log = self.command(
                    ['ffmpeg', '-nostdin', '-v', 'error', '-y', '-protocol_whitelist', 'file',
                     '-i', str(UPLOADS / job['id'] / track['filename']), '-map', '0:a:0', '-vn',
                     '-af', f'apad=whole_dur={MIN_TRACK_SECONDS}', '-ac', '2', '-ar', '44100',
                     '-sample_fmt', 's16', '-c:a', 'pcm_s16le', str(work / wav)], 900)
                if code or not (work / wav).exists():
                    raise ApiError(f'Track {n} ("{track["title"]}") could not be converted.')
                wavs.append(wav)
            (work / 'disc.toc').write_text(build_toc(job, wavs), encoding='ascii')

            stage = 'burn_failed'
            self.check_cancel()
            job['status'] = 'burning'
            save_job(job)
            verb = 'Testing' if simulate else 'Writing'
            self.update(state='writing', percent=0, message=f'{verb}: starting the drive')

            def progress(line):
                m = re.search(r'Wrote (\d+) of (\d+) MB', line)
                t = re.search(r'Writing track (\d+)', line)
                if m and int(m.group(2)):
                    self.update(percent=min(99, int(m.group(1)) * 100 // int(m.group(2))))
                elif t:
                    self.update(message=f'{verb} track {int(t.group(1))} of {count}')
                elif 'Flushing cache' in line:
                    self.update(message='Finishing the disc')

            cmd = ['cdrdao', 'simulate' if simulate else 'write', '--device', device,
                   '--driver', 'generic-mmc:0x10', '--speed', str(speed), '-n']
            if not simulate:
                cmd.append('--eject')
            # Once the laser is on, stopping would only ruin the disc, so writing cannot be cancelled.
            code, log = self.command(cmd + ['disc.toc'], 3600, progress, cwd=work, cancellable=simulate)
            if code:
                raise ApiError('The test run failed.' if simulate else 'The drive could not finish the disc.')
            job.update(status='tested' if simulate else 'burned', burn_log=log[-12000:])
            self.update(state='done', percent=100,
                        message='Test passed. Nothing was written.' if simulate else 'Disc finished.')
        except Cancelled:
            job['status'] = 'uploaded'
            self.update(state='cancelled', message='Cancelled before writing. Your disc is untouched.')
        except Exception as e:
            message = e.message if isinstance(e, ApiError) else f'Unexpected error: {e}'
            job.update(status=stage, burn_log=(message + '\n' + log)[-12000:])
            self.update(state='failed', message=message)
        finally:
            shutil.rmtree(work, ignore_errors=True)
            try:
                save_job(job)
            except Exception:
                app.logger.exception('Could not save the burn result')


burn = Burn()


# ---------------------------------------------------------------- routes
@app.get('/')
def home():
    return send_from_directory(STATIC, 'index.html')


@app.get('/health')
def health():
    return jsonify(status='ok', product='DiscForge OS', api=2, version=VERSION)


@app.get('/api/info')
def info():
    found = drives()
    return jsonify(product='DiscForge OS', api=2, version=VERSION, hostname=os.uname().nodename,
                   drives=found, free_bytes=shutil.disk_usage(ROOT).free, burn=burn.state,
                   formats=sorted(e[1:] for e in ALLOWED), burn_method='cdrdao DAO with CD-TEXT TOC')


@app.get('/api/drives')
def api_drives():
    return jsonify(drives=drives())


def public(job):
    return {**job, 'seconds': sum(t.get('seconds') or 0 for t in job['tracks']),
            'expires_at': (job.get('created') or 0) + TTL if TTL else None}


@app.get('/api/jobs')
def jobs():
    return jsonify(jobs=[public(j) for j in read_jobs()])


@app.get('/api/jobs/<jid>')
def one_job(jid):
    return jsonify(job=public(load_job(jid)))


def store_cover(cover, folder):
    ext = Path(cover.filename or '').suffix.lower()
    if ext not in COVERS:
        raise ApiError('Cover art must be a JPG, PNG or WebP image.')
    for old in folder.glob('cover.*'):
        old.unlink()
    cover.save(folder / ('cover' + ext))
    return 'cover' + ext


@app.post('/api/upload')
def upload():
    if (request.content_length or 0) * 2 > shutil.disk_usage(ROOT).free:
        raise ApiError('The DiscForge PC does not have enough free space. Delete some saved albums.', 507)
    form = request.form
    album, artist = safe_text(form.get('album')), safe_text(form.get('artist'))
    files = [f for f in request.files.getlist('tracks') if f.filename]
    if not album or not artist or not files:
        raise ApiError('Album title, album artist and at least one audio track are required.')
    if len(files) > MAX_TRACKS:
        raise ApiError(f'An audio CD holds at most {MAX_TRACKS} tracks.')
    jid = uuid.uuid4().hex[:12]
    folder = UPLOADS / jid
    folder.mkdir()
    try:
        tracks = []
        for n, f in enumerate(files, 1):
            original = f.filename.replace('\\', '/').rsplit('/', 1)[-1]
            ext = Path(original).suffix.lower()
            if ext not in ALLOWED:
                raise ApiError(f'"{original}" is not a supported audio file.')
            dest = folder / f'{n:02d}{ext}'
            f.save(dest)
            seconds = probe_seconds(dest)
            if seconds is None:
                raise ApiError(f'"{original}" is damaged or contains no audio.')
            tracks.append({'order': n, 'filename': dest.name, 'seconds': seconds,
                           'title': safe_text(form.get(f'title_{n}')) or safe_text(Path(original).stem) or f'Track {n}',
                           'artist': safe_text(form.get(f'artist_{n}')) or artist})
        cover = request.files.get('cover')
        cover_name = store_cover(cover, folder) if cover and cover.filename else None
        job = {'id': jid, 'album': album, 'artist': artist, 'year': safe_text(form.get('year'), 4),
               'genre': safe_text(form.get('genre'), 80), 'cover': cover_name, 'tracks': tracks,
               'created': time.time(), 'status': 'uploaded', 'burn_log': ''}
        save_job(job)
    except Exception:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    return jsonify(job=public(job)), 201


def not_burning(jid):
    if burn.active() and burn.state['job_id'] == jid:
        raise ApiError('This album is being burned right now.', 409)


@app.patch('/api/jobs/<jid>')
def edit(jid):
    not_burning(jid)
    data = request.get_json(silent=True)
    if not isinstance(data, dict):
        raise ApiError('Expected a JSON object.')
    with job_lock:
        job = load_job(jid)
        for key, limit in (('album', 120), ('artist', 120), ('year', 4), ('genre', 80)):
            if key in data:
                value = safe_text(data[key], limit)
                if not value and key in ('album', 'artist'):
                    raise ApiError('Album title and artist cannot be empty.')
                job[key] = value
        if 'tracks' in data:  # reorder, rename or remove; tracks are identified by filename
            known = {t['filename']: t for t in job['tracks']}
            new = []
            for item in data['tracks'] if isinstance(data['tracks'], list) else []:
                name = item.get('filename') if isinstance(item, dict) else None
                if name not in known:
                    raise ApiError('The track list is out of date. Reload and try again.')
                track = known.pop(name)
                track['title'] = safe_text(item.get('title', track['title'])) or track['title']
                track['artist'] = safe_text(item.get('artist', track['artist'])) or job['artist']
                new.append(track)
            if not new:
                raise ApiError('An album needs at least one track.')
            for n, track in enumerate(new, 1):
                track['order'] = n
            for gone in known:
                (UPLOADS / jid / gone).unlink(missing_ok=True)
            job['tracks'] = new
        job['status'] = 'uploaded'
        save_job(job)
    return jsonify(job=public(job))


@app.delete('/api/jobs/<jid>')
def delete(jid):
    not_burning(jid)
    with job_lock:
        load_job(jid)
        job_path(jid).unlink()
        shutil.rmtree(UPLOADS / jid, ignore_errors=True)
    return jsonify(deleted=jid)


@app.get('/api/jobs/<jid>/cover')
def get_cover(jid):
    job = load_job(jid)
    if not job.get('cover') or not (UPLOADS / jid / job['cover']).exists():
        raise ApiError('No cover art.', 404)
    return send_file(UPLOADS / jid / job['cover'])


@app.put('/api/jobs/<jid>/cover')
def put_cover(jid):
    not_burning(jid)
    cover = request.files.get('cover')
    if not cover:
        raise ApiError('No image received.')
    with job_lock:
        job = load_job(jid)
        job['cover'] = store_cover(cover, UPLOADS / jid)
        save_job(job)
    return jsonify(job=public(job))


@app.post('/api/burn/<jid>')
def start_burn(jid):
    data = request.get_json(silent=True)
    if not isinstance(data, dict) or data.get('confirm') != CONFIRM:
        raise ApiError(f'Explicit confirmation required: confirm must equal {CONFIRM}.')
    job = load_job(jid)
    found = drive_paths()
    device = data.get('device') or (found[0] if found else None)
    if device not in found:
        raise ApiError('No optical drive detected. Check the writer is connected.')
    speed = data.get('speed', 8)
    if speed not in (1, 2, 4, 8, 10, 12, 16, 24):
        raise ApiError('Unsupported write speed.')
    if not shutil.which('ffmpeg') or not shutil.which('cdrdao'):
        raise ApiError('ffmpeg or cdrdao is missing on the DiscForge PC.', 500)
    with probe_lock:  # let a running drive check finish first
        burn.start(job, device, speed, bool(data.get('simulate')))
    return jsonify(burn=burn.state), 202


@app.get('/api/burn')
def burn_status():
    return jsonify(burn=burn.state)


@app.post('/api/burn/cancel')
def cancel_burn():
    state = burn.state
    if not burn.active():
        raise ApiError('Nothing is burning.', 409)
    if state['state'] == 'writing' and not state['simulate']:
        raise ApiError('The disc is being written. Stopping now would ruin it.', 409)
    burn.cancel.set()
    return jsonify(burn=burn.state)


@app.post('/api/eject')
def eject():
    if burn.active():
        raise ApiError('Wait for the burn to finish before ejecting.', 409)
    data = request.get_json(silent=True) or {}
    found = drive_paths()
    device = data.get('device') or (found[0] if found else None)
    if device not in found or not shutil.which('eject'):
        raise ApiError('No optical drive to eject.')
    with probe_lock:
        proc = subprocess.run(['eject', device], capture_output=True, text=True, timeout=30)
    if proc.returncode:
        raise ApiError(proc.stderr.strip() or 'The drive did not eject.', 500)
    return jsonify(ejected=device)


def expire_old_albums():
    """Delete albums older than TTL, except one that is being burned right now."""
    if not TTL:
        return
    while True:
        try:
            now = time.time()
            for job in read_jobs():
                if now - (job.get('created') or 0) < TTL:
                    continue
                if burn.active() and burn.state.get('job_id') == job['id']:
                    continue
                if job.get('status') in BUSY:
                    continue
                with job_lock:
                    job_path(job['id']).unlink(missing_ok=True)
                    shutil.rmtree(UPLOADS / job['id'], ignore_errors=True)
        except Exception:
            pass  # never let the sweeper die
        time.sleep(60)


threading.Thread(target=expire_old_albums, daemon=True).start()


if __name__ == '__main__':
    app.run(host='0.0.0.0', port=int(os.environ.get('DISCFORGE_PORT', '8080')), threaded=True)
