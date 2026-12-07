import asyncio
import contextlib
import io
import os
import re
import subprocess
import sys
import tempfile
import threading
import types
import unittest
import wave
from pathlib import Path
from unittest.mock import Mock, patch

from aiohttp.test_utils import TestClient, TestServer
from bridge import nano_stt as nano, server
from bridge.acp_client import ACPConfig
from bridge.acp_runtime import ACPRuntime
from bridge.core import Store
from bridge.server import make_app
from bridge.runtime import VoiceRuntime


# Keep conftest's credential scrub intact; pass only these named test inputs.
NATIVE_ENV = {f'R1_NANO_{key}': os.environ.get(f'SARAH_TEST_NANO_{key}', '')
              for key in ('STT_ASSETS', 'PROBE_TEXT', 'PROBE_SHA256')}
NATIVE = unittest.skipUnless(all(NATIVE_ENV.values()),
                             'separately provisioned Nano runtime and synthetic probe required')


def convert(dst, rate, channels):
    subprocess.run([nano._system_tool('ffmpeg'), '-nostdin', '-v', 'error', '-i', str(nano.asset_root() / nano.PROBE),
                    '-ac', str(channels), '-ar', str(rate), '-c:a', 'pcm_s16le', str(dst)], check=True)
    return dst


def silence(level=0):
    data = io.BytesIO()
    with wave.open(data, 'wb') as w:
        w.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
        w.writeframes(level.to_bytes(2, 'little', signed=True) * 16000)
    return data.getvalue()


def match(text):
    return re.sub(r'[^a-z ]', '', text.lower()) == NATIVE_ENV['R1_NANO_PROBE_TEXT']


class NanoDecode(unittest.TestCase):
    @NATIVE
    def test_three_accepted_capture_formats_native_exact_text(self):
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ, NATIVE_ENV):
            source = nano.asset_root() / nano.PROBE
            for wav in (source, convert(Path(d)/'phone.wav', 16000, 1),
                        convert(Path(d)/'qt.wav', 44100, 2)):
                with self.subTest(wav=wav.name):
                    self.assertTrue(match(nano.transcribe(wav)))

    @NATIVE
    def test_silence_dc_and_truncation_reject(self):
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ, NATIVE_ENV):
            p = Path(d)/'wav'
            for raw in (silence(), silence(60)):
                p.write_bytes(raw)
                with self.assertRaisesRegex(ValueError, 'empty_or_oversize_transcript'):
                    nano.transcribe(p)
            p.write_bytes(silence()[:-2])
            with self.assertRaisesRegex(nano.InvalidAudio, 'invalid_nano_wav'):
                nano.transcribe(p)

    def test_blank_invalid_text_and_truncated_pcm_reject(self):
        with self.assertRaisesRegex(nano.InvalidAudio, 'invalid_nano_wav'):
            nano.pcm16(silence()[:-2])
        for text in ('', ' .. ', 'test <unk>', 'hello\x00world', 'x' * 8001):
            with self.assertRaisesRegex(ValueError, 'empty_or_oversize_transcript'):
                nano.clean_transcript(text)

    def test_missing_native_never_calls_whisper_and_unknown_backend_fails(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / 'sample.wav'
            path.write_bytes(silence())
            runtime = VoiceRuntime()
            for backend, root, error in (
                ('cohere-nano', '', 'nano_assets_not_configured'),
                ('cohere-nano', 'relative-assets', 'nano_assets_not_configured'),
                ('cohere-nano', d, 'nano_asset_missing'),
                ('typo', d, 'unknown_sarah_stt_backend'),
            ):
                with self.subTest(backend=backend, error=error), patch.dict(os.environ, {
                    'R1_STT_BACKEND': backend, 'R1_NANO_STT_ASSETS': root,
                }), self.assertRaisesRegex(RuntimeError, error):
                    runtime.transcribe(path)
                self.assertIsNone(runtime.whisper)

    def test_unset_and_explicit_nano_route_to_native_decoder(self):
        for env in ({}, {'R1_STT_BACKEND': 'cohere-nano'}):
            with self.subTest(env=env), patch.dict(os.environ, env, clear=True), \
                    patch.object(nano, 'transcribe', return_value='hello') as decode:
                self.assertEqual(VoiceRuntime().transcribe('sample.wav'), 'hello')
                decode.assert_called_once_with('sample.wav')

    def test_explicit_whisper_keeps_model_and_local_only_options(self):
        model = Mock()
        model.return_value.transcribe.return_value = ([types.SimpleNamespace(text=' hello ')], None)
        fake = types.SimpleNamespace(WhisperModel=model)
        with patch.dict(sys.modules, {'faster_whisper': fake}), patch.dict(os.environ, {
            'R1_STT_BACKEND': 'whisper', 'R1_WHISPER_MODELS': 'fixture-models',
        }, clear=True), patch.object(nano, 'transcribe') as decode:
            self.assertEqual(VoiceRuntime().transcribe('sample.wav'), 'hello')
            decode.assert_not_called()
        model.assert_called_once_with('base', device='cpu', compute_type='int8',
                                      download_root='fixture-models', local_files_only=True)
        model.return_value.transcribe.assert_called_once_with(
            'sample.wav', beam_size=3, language='en', vad_filter=True)

    def test_normal_startup_checks_default_assets_before_listening(self):
        with tempfile.TemporaryDirectory() as d, patch.object(sys, 'argv', [
            'bridge.server', '--db', str(Path(d) / 'state.db'), '--cert', 'fixture.pem',
            '--key', 'fixture.key', '--hermes-source', d,
        ]), patch('bridge.server.Store'), patch('bridge.server.make_app'), \
                patch('bridge.server.ssl.SSLContext'), patch('bridge.server.web.run_app') as listen:
            invalid = Path(d) / 'invalid'
            invalid.mkdir()
            (invalid / nano.MODEL).write_bytes(b'not the pinned model')
            for env, error in (({}, 'nano_assets_not_configured'),
                               ({'R1_NANO_STT_ASSETS': d}, 'nano_asset_missing'),
                               ({'R1_NANO_STT_ASSETS': str(invalid)}, 'nano_asset_hash_mismatch')):
                with self.subTest(env=env), patch.dict(os.environ, env, clear=True):
                    with self.assertRaisesRegex(SystemExit, error + '.*R1_NANO_STT_ASSETS'):
                        server.main()
            listen.assert_not_called()
            self.addCleanup(nano._checked_assets.cache_clear)
            with patch.dict(os.environ, {'R1_NANO_STT_ASSETS': d}, clear=True), \
                    patch.object(nano, 'verify_assets') as verify:
                server.main()
                verify.assert_called_once_with(Path(d))
                listen.assert_called_once()
            listen.reset_mock()
            with patch.dict(os.environ, {'R1_STT_BACKEND': 'whisper'}, clear=True), \
                    patch.object(nano, 'check_assets') as verify:
                server.main()
                verify.assert_not_called()
                listen.assert_called_once()

    @NATIVE
    def test_startup_gate_checks_operator_probe_before_serving(self):
        with patch.dict(os.environ, NATIVE_ENV, clear=True), \
                patch('bridge.server.main') as main:
            with patch.dict(os.environ, {'R1_NANO_PROBE_SHA256': '0' * 64}):
                with self.assertRaisesRegex(RuntimeError, 'nano_probe_hash_mismatch'):
                    nano.serve()
                main.assert_not_called()
            with contextlib.redirect_stdout(io.StringIO()) as output:
                nano.serve()
            main.assert_called_once_with()
            self.assertIn('synthetic_match=true dispatch=false', output.getvalue())

    def test_timeout_kills_and_reaps_native_child(self):
        with tempfile.TemporaryDirectory() as d, patch.object(nano, 'TIMEOUT', 0.4):
            pidfile = Path(d)/'pid'
            code = 'import os,signal,time,sys;signal.signal(signal.SIGTERM,signal.SIG_IGN);open(sys.argv[1],"w").write(str(os.getpid()));time.sleep(20)'
            with self.assertRaisesRegex(RuntimeError, 'nano_worker_timeout'):
                nano._launch([sys.executable, '-I', '-c', code, str(pidfile)], b'')
            self.assertFalse((Path('/proc') / pidfile.read_text()).exists())


class NanoWire(unittest.IsolatedAsyncioTestCase):
    @NATIVE
    async def test_normal_followup_silence_invalid_and_stop_keep_same_admission(self):
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ, NATIVE_ENV, clear=True):
            p = Path(d)
            raw = convert(p/'phone.wav', 16000, 1).read_bytes()
            store = Store(p/'scratch.db')
            token = 'T'*48  # synthetic local HTTP fixture
            store.provision('fixture', token)
            conv = store.conversation('fixture')
            runtime = ACPRuntime(store, p, config=ACPConfig(cwd=str(p)))
            runtime.ready = True
            seen = []
            begin, release = threading.Event(), threading.Event()
            held = [False]
            actual_transcribe = runtime.transcribe

            def transcribe(path):
                if held[0]:
                    begin.set()
                    if not release.wait(4):
                        raise RuntimeError('fixture_timeout')
                return actual_transcribe(path)

            async def reply(text, history, **kwargs):
                assert match(text)
                seen.append(text)
                return 'Synthetic reply.', len(seen) == 1

            async def speak(*args):
                return

            runtime.transcribe = transcribe
            runtime.reply_turn = reply
            runtime.speak = speak
            async with TestClient(TestServer(make_app(store, runtime))) as client:
                auth = {'Authorization':'Bearer '+token}

                async def submit(key, body=raw, **extra):
                    return await client.post('/v1/turns', data=body, headers={**auth,
                        'Content-Type':'audio/wav','X-Conversation':conv,'Idempotency-Key':key,**extra})

                async def finish(id):
                    for _ in range(250):
                        async with client.get('/v1/turns/'+id, headers=auth) as r:
                            row = await r.json()
                        if row['state'] in ('done','error','cancelled','uncertain'):
                            return row
                        await asyncio.sleep(.02)
                    self.fail('fixture_not_terminal')

                first = await submit('normal')
                self.assertEqual(first.status, 202)
                parent = (await first.json())['turn']
                self.assertTrue((await finish(parent))['reply_expected'])
                follow = await submit('followup', **{'X-Clarification-Parent':parent})
                self.assertEqual(follow.status, 202)
                self.assertEqual((await finish((await follow.json())['turn']))['state'], 'done')
                bad = await submit('bad', body=raw[:-2])
                self.assertEqual((bad.status, (await bad.json())['error']), (403,'truncated_audio'))
                quiet = await submit('silent', body=silence())
                self.assertEqual((await finish((await quiet.json())['turn']))['state'], 'error')
                held[0] = True
                stop = await submit('stop')
                stop_id = (await stop.json())['turn']
                clip = p/'media'/(stop_id + '.wav')
                try:
                    self.assertTrue(await asyncio.to_thread(begin.wait, 2))
                    result = await client.post('/v1/turns/'+stop_id+'/cancel', json={}, headers=auth)
                    self.assertEqual((await result.json())['state'], 'cancelled')
                    blocked = await submit('no-parallel-worker')
                    self.assertEqual((blocked.status, (await blocked.json())['error']), (409,'voice_worker_busy'))
                    self.assertTrue(clip.is_file())
                finally:
                    release.set()
                for _ in range(200):
                    if not clip.exists():
                        break
                    await asyncio.sleep(.02)
                self.assertFalse(clip.exists())
                self.assertEqual(len(seen), 2)
                self.assertEqual(store.db.execute('SELECT count(*) FROM dispatches').fetchone()[0], 0)
            store.close()
