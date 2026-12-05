#!/usr/bin/env python3
"""Compare Firefox video playback with and without the Android MediaCodec bridge."""

import argparse
import http.server
import json
import mimetypes
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time


PAGE = b"""<!doctype html><meta charset=utf-8><title>UbuntuVM video benchmark</title>
<style>body{margin:0;background:black}video{display:block;width:100vw;height:100vh}</style>
<video muted playsinline src=/video></video>
<script>
const video = document.querySelector('video');
const post = (path, data) => fetch(path, {method: 'POST', body: JSON.stringify(data)});
const seconds = Number(new URL(location.href).searchParams.get('seconds'));
const gaps = [];
let started, first, previous, sampling, finished = false;
function frame(now) {
    if (finished) return;
    if (previous !== undefined) gaps.push(now - previous);
    previous = now;
    video.requestVideoFrameCallback(frame);
}
async function finish(reason) {
    if (finished) return;
    finished = true;
    const quality = video.getVideoPlaybackQuality();
    gaps.sort((a, b) => a - b);
    const result = {reason, width: video.videoWidth, height: video.videoHeight,
        wall_s: started === undefined ? null : (performance.now() - started) / 1000,
        total_frames: first ? quality.totalVideoFrames - first.totalVideoFrames : 0,
        dropped_frames: first ? quality.droppedVideoFrames - first.droppedVideoFrames : 0,
        frame_gap_p95_ms: gaps.length ? gaps[Math.ceil(gaps.length * 0.95) - 1] : null};
    await sampling;
    await post('/result', result);
}
video.addEventListener('playing', () => {
    first = video.getVideoPlaybackQuality();
    started = performance.now();
    sampling = post('/start', {});
    video.requestVideoFrameCallback(frame);
    setTimeout(() => finish('duration'), seconds * 1000);
}, {once: true});
video.addEventListener('ended', () => finish('clip-ended'));
video.addEventListener('error', () => finish(video.error.message || 'media-error'));
video.play().catch(error => finish(error.message));
</script>"""


def guest_cpu_seconds():
    with open('/proc/stat') as stats:
        user, nice, system, _, _, irq, softirq = map(int, stats.readline().split()[1:8])
    return (user + nice + system + irq + softirq) / os.sysconf('SC_CLK_TCK')


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.split('?', 1)[0] == '/':
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(PAGE)))
            self.end_headers()
            self.wfile.write(PAGE)
        elif self.path == '/video':
            self.serve_video()
        else:
            self.send_error(404)

    def serve_video(self):
        size = self.server.clip.stat().st_size
        start, end = 0, size - 1
        byte_range = self.headers.get('Range')
        if byte_range:
            match = re.fullmatch(r'bytes=(\d+)-(\d*)', byte_range)
            if not match:
                self.send_error(416)
                return
            start = int(match[1])
            end = min(end, int(match[2])) if match[2] else end
            if start > end:
                self.send_error(416)
                return
        self.send_response(206 if byte_range else 200)
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('Content-Type', mimetypes.guess_type(self.server.clip)[0] or 'video/mp4')
        self.send_header('Content-Length', str(end - start + 1))
        if byte_range:
            self.send_header('Content-Range', f'bytes {start}-{end}/{size}')
        self.end_headers()
        with self.server.clip.open('rb') as clip:
            clip.seek(start)
            for offset in range(start, end + 1, 256 * 1024):
                try:
                    self.wfile.write(clip.read(min(256 * 1024, end + 1 - offset)))
                except (BrokenPipeError, ConnectionResetError):
                    break

    def do_POST(self):
        if self.path == '/start':
            self.server.cpu_start = guest_cpu_seconds()
        elif self.path == '/result':
            self.server.result = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            if self.server.cpu_start is not None:
                self.server.result['guest_cpu_s'] = round(guest_cpu_seconds() - self.server.cpu_start, 2)
        else:
            self.send_error(404)
            return
        self.send_response(204)
        self.end_headers()
        if self.path == '/result':
            self.server.finished.set()

    def log_message(self, *args):
        pass


def run(clip, firefox, mode, seconds):
    with tempfile.TemporaryDirectory(prefix='ubuntuvm-firefox-') as profile, \
            http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        server.clip = clip
        server.cpu_start = None
        server.finished = threading.Event()
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            env = os.environ.copy()
            ffmpeg = '/usr/lib/ubuntuvm-ffmpeg'
            previous_libraries = env.get('LD_LIBRARY_PATH')
            env['LD_LIBRARY_PATH'] = f'{ffmpeg}:{previous_libraries}' if previous_libraries else ffmpeg
            env['UBUNTUVM_MEDIACODEC'] = '1' if mode == 'mediacodec' else '0'
            Path(profile, 'user.js').write_text(
                'user_pref("browser.aboutwelcome.enabled", false);\n'
                'user_pref("browser.shell.checkDefaultBrowser", false);\n'
                'user_pref("termsofuse.bypassNotification", true);\n'
                'user_pref("datareporting.healthreport.uploadEnabled", false);\n'
                'user_pref("media.ffvpx.enabled", false);\n', encoding='utf-8')
            url = f'http://127.0.0.1:{server.server_port}/?seconds={seconds}'
            with subprocess.Popen([firefox, '--no-remote', '--profile', profile, '--kiosk', url],
                                  env=env, start_new_session=True) as browser:
                deadline = time.monotonic() + seconds + 60
                try:
                    while not server.finished.wait(0.25):
                        if browser.poll() is not None:
                            raise RuntimeError(f'Firefox exited with status {browser.returncode}')
                        if time.monotonic() >= deadline:
                            raise RuntimeError('Firefox did not report playback results before the timeout')
                finally:
                    try:
                        os.killpg(browser.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                    try:
                        browser.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        os.killpg(browser.pid, signal.SIGKILL)
            return {'requested_mode': mode, **server.result}
        finally:
            server.shutdown()
            worker.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('clip', type=Path, help='local, video-only MP4 or WebM')
    parser.add_argument('--seconds', type=int, default=60, help='playback time per mode (default 60)')
    parser.add_argument('--mode', choices=('both', 'software', 'mediacodec'), default='both')
    args = parser.parse_args()
    firefox = '/usr/bin/firefox'
    if args.seconds <= 0 or not args.clip.is_file() or args.clip.stat().st_size == 0:
        parser.error('provide a nonempty local video and positive playback duration')
    if not shutil.which(firefox) or not Path('/usr/lib/ubuntuvm-ffmpeg/libavcodec.so.60').is_file():
        parser.error('run inside UbuntuVM with Firefox and the bundled FFmpeg installed')
    if args.mode != 'software' and not Path('/dev/dri/ubuntuvm-codec').is_char_device():
        parser.error('the MediaCodec bridge device is unavailable')
    modes = ('software', 'mediacodec') if args.mode == 'both' else (args.mode,)
    for mode in modes:
        print(f'Running {mode} playback in Firefox', file=sys.stderr, flush=True)
        result = run(args.clip.resolve(), firefox, mode, args.seconds)
        print(json.dumps(result), flush=True)
        if result['reason'] not in ('duration', 'clip-ended') or result['total_frames'] <= 0:
            raise SystemExit(1)


if __name__ == '__main__':
    main()
