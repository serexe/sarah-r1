"""Default Linux STT: Cohere Transcribe 2 Nano via CrispASR v0.8.57.

Set R1_NANO_STT_ASSETS to a trusted absolute directory with the pinned model and
CrispASR/CPU libraries below. Provision them separately under their respective
licenses; this module does not fetch or distribute them. Use a service Python
with NumPy and a Linux host with FFmpeg and permission for unshare --net.

For a pre-bind readiness check, launch python -m bridge.nano_stt with the usual
bridge.server arguments. Supply your own synthetic readiness-synthetic.wav in
the asset directory, plus R1_NANO_PROBE_SHA256 and R1_NANO_PROBE_TEXT (normalized
lowercase English words) to pin its bytes and exact transcript. Nothing from
the probe is sent to the bridge request or tool pipeline.
"""
import ctypes as C
import hashlib
import io
import json
import os
import re
import signal
import shutil
import subprocess
import sys
import wave
from functools import lru_cache
from pathlib import Path

MODEL = 'cohere-transcribe-2-nano-q8_0.gguf'
MODEL_SHA256 = '190d17c4cc5eb57cea55d4b8dae41ec1c033c6f7e8a7bd1efcd526d0cc4e9037'
LIBS = {
    'libcrispasr.so': '6dcf25b534c8b4d094be2de389593d0fb6ddc0c5133ef5b4e1d3811ba324d3af',
    'libggml.so': 'a2ca5bd2d2e846066b6095580aaecae77a38b1556892670558c8b27b7ade575d',
    'libggml-base.so': 'b7b7be2a7e661dd508af6ff7ea6acb24925ec917a022c615b66566a23619de56',
    'libggml-cpu.so': '36d0cc48defbfc819ad15904dc1086f47cefa2a5d40ff23991ed68cc5a234d74',
    'libgomp.so.1': '4427bcbbc6faac6eaa4e8906ea4668e1615c9cfdff442549a8f5b49c3639217f',
    'libblas.so.3': '3c6c6a97e7aafe31de18cde8bd5066860d08591e71e6f2b6f750ef488df61c6d',
}
MAX_WAV, MAX_TEXT, TIMEOUT = 4 * 1024 * 1024, 8000, 12
THREADS = 4
PROBE = 'readiness-synthetic.wav'


class InvalidAudio(ValueError):
    pass


class Params(C.Structure):
    _fields_ = [('threads', C.c_int), ('verbosity', C.c_int), ('use_gpu', C.c_bool),
                ('max_new_tokens', C.c_int), ('word_timestamps', C.c_bool),
                ('timestamp_mode', C.c_int), ('beam_size', C.c_int)]


class Result(C.Structure):
    _fields_ = [('text', C.c_char_p), ('language', C.c_char * 16), ('n_tokens', C.c_int),
                ('tokens', C.c_void_p), ('token_logprobs', C.c_void_p), ('n_words', C.c_int),
                ('words', C.c_void_p), ('align_error', C.c_char_p)]


def verify_assets(root):
    for name, digest in {MODEL: MODEL_SHA256, **LIBS}.items():
        path = root / name
        try:
            if path.is_symlink() or not path.is_file():
                raise RuntimeError(f'nano_asset_missing: {name}')
            with path.open('rb') as f:
                if hashlib.file_digest(f, 'sha256').hexdigest() != digest:
                    raise RuntimeError(f'nano_asset_hash_mismatch: {name}')
        except OSError:
            raise RuntimeError(f'nano_asset_unreadable: {name}') from None


@lru_cache(maxsize=1)
def _checked_assets(root):
    verify_assets(root)
    return root


def asset_root():
    root = Path(os.environ.get('R1_NANO_STT_ASSETS', ''))
    if not root.is_absolute():
        raise RuntimeError('nano_assets_not_configured')
    return root


def check_assets():
    return _checked_assets(asset_root())


def _system_tool(name):
    tool = shutil.which(name, path=os.defpath)
    if tool is None:
        raise RuntimeError('nano_worker_unavailable')
    return tool


def pcm16(data):
    if not 44 <= len(data) <= MAX_WAV:
        raise InvalidAudio('invalid_nano_wav')
    try:
        with wave.open(io.BytesIO(data), 'rb') as w:
            rate, channels, frames = w.getframerate(), w.getnchannels(), w.getnframes()
            if (w.getcomptype() != 'NONE' or w.getsampwidth() != 2 or channels not in (1, 2)
                    or rate not in (16000, 44100, 48000) or not rate // 4 <= frames <= rate * 30):
                raise InvalidAudio('invalid_nano_wav')
            pcm = w.readframes(frames)
    except (wave.Error, EOFError):
        raise InvalidAudio('invalid_nano_wav') from None
    if len(pcm) != frames * channels * 2:
        raise InvalidAudio('invalid_nano_wav')
    if (rate, channels) != (16000, 1):
        # Raw PCM in/out only: no file name, autodetection, network or private export.
        p = subprocess.run([_system_tool('ffmpeg'), '-nostdin', '-v', 'error', '-threads', '1',
                            '-filter_threads', '1', '-f', 's16le', '-ar', str(rate), '-ac', str(channels),
                            '-i', 'pipe:0', '-ac', '1', '-ar', '16000', '-f', 's16le', 'pipe:1'],
                           input=pcm, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=4)
        if p.returncode or not 8000 <= len(p.stdout) <= 960000 or len(p.stdout) % 2:
            raise RuntimeError('nano_conversion_failed')
        pcm = p.stdout
    return pcm


def clean_transcript(text):
    text = text.strip()
    # Never forward decoder placeholders, control bytes, or punctuation-only results.
    if (not 0 < len(text) <= MAX_TEXT or '<unk>' in text.casefold()
            or not any(c.isalnum() for c in text) or any(not c.isprintable() for c in text)):
        raise ValueError('empty_or_oversize_transcript')
    return text


def decode(data, root):
    import numpy as np

    pcm = np.frombuffer(pcm16(data), dtype='<i2').astype(np.float32) / np.float32(32768)
    # Conservative level/DC gate, not a speech/noise classifier. Require 60 ms
    # of activity in aggregate; avoid asking a generative decoder about silence.
    frames = pcm[:len(pcm) // 320 * 320].reshape(-1, 320)
    if np.count_nonzero(frames.std(axis=1) >= 0.0015) < 3:
        return ''

    lib = C.CDLL(str(root / 'libcrispasr.so'))

    def api(name, ret, *args):
        fn = getattr(lib, 'cohere_v2_' + name)
        fn.argtypes, fn.restype = args, ret
        return fn

    init = api('init_from_file', C.c_void_p, C.c_char_p, Params)
    free = api('free', None, C.c_void_p)
    transfer = api('transcribe_ex', C.POINTER(Result), C.c_void_p, C.POINTER(C.c_float), C.c_int,
                   C.c_char_p, C.c_char_p)
    free_result = api('result_free', None, C.POINTER(Result))
    ctx = init(os.fsencode(root / MODEL), Params(THREADS, 1, False, 0, False, 0, 1))
    if not ctx:
        raise RuntimeError('nano_init_failed')
    try:
        arch = tuple(api(n, C.c_int, C.c_void_p)(ctx) for n in ('n_enc_layers', 'n_mels', 'd_enc', 'd_dec', 'vocab_size'))
        if arch != (24, 128, 768, 1024, 16384):
            raise RuntimeError('nano_wrong_architecture')
        result = transfer(ctx, pcm.ctypes.data_as(C.POINTER(C.c_float)), len(pcm), b'en', b'verbatim')
        if not result:
            raise RuntimeError('nano_decode_failed')
        try:
            if result.contents.language != b'en' or result.contents.n_words != 0:
                raise RuntimeError('nano_wrong_decode_mode')
            return clean_transcript((result.contents.text or b'').decode('utf-8'))
        finally:
            free_result(result)
    finally:
        free(ctx)


def worker(root):
    # Only this fd may carry a JSON string. Never expose native banners, paths,
    # decoder diagnostics, or audio to journal/stderr, even on failure.
    with os.fdopen(os.dup(1), 'w', encoding='utf-8') as protocol, open(os.devnull, 'wb') as null:
        os.dup2(null.fileno(), 1)
        os.dup2(null.fileno(), 2)
        try:
            interfaces = {s.split(':', 1)[0].strip() for s in Path('/proc/net/dev').read_text().splitlines()[2:]}
            if interfaces != {'lo'}:
                return 3
            text = decode(sys.stdin.buffer.read(MAX_WAV + 1), root)
        except InvalidAudio:
            return 4
        except ValueError:
            return 2
        except Exception:
            return 3
        json.dump(text, protocol, ensure_ascii=False)
    return 0


def _launch(command, audio):
    env = {'LANG': 'C.UTF-8', 'OMP_NUM_THREADS': str(THREADS), 'OMP_DYNAMIC': 'FALSE',
           'OMP_WAIT_POLICY': 'PASSIVE', 'OPENBLAS_NUM_THREADS': '1', 'MKL_NUM_THREADS': '1',
           'NUMEXPR_NUM_THREADS': '1', 'CUDA_VISIBLE_DEVICES': ''}
    try:
        with subprocess.Popen(command, env=env, start_new_session=True, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
            try:
                out, _ = proc.communicate(audio, timeout=TIMEOUT)
            finally:
                if proc.returncode is None:
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    proc.wait()
            code = proc.returncode
    except subprocess.TimeoutExpired:
        raise RuntimeError('nano_worker_timeout') from None
    except OSError:
        raise RuntimeError('nano_worker_unavailable') from None
    if code == 2:
        raise ValueError('empty_or_oversize_transcript')
    if code == 4:
        raise InvalidAudio('invalid_nano_wav')
    if code or len(out) > 6 * MAX_TEXT + 2:
        raise RuntimeError('nano_worker_failed')
    try:
        text = json.loads(out)
    except (ValueError, RecursionError):
        raise RuntimeError('nano_worker_protocol') from None
    if not isinstance(text, str):
        raise RuntimeError('nano_worker_protocol')
    return clean_transcript(text)


def transcribe(path, root=None):
    root = check_assets() if root is None else root
    with Path(path).open('rb') as f:
        audio = f.read(MAX_WAV + 1)
    if not 44 <= len(audio) <= MAX_WAV:
        raise InvalidAudio('invalid_nano_wav')
    return _launch([_system_tool('unshare'), '--net', '--', sys.executable, '-I', '-B', __file__, 'worker', str(root)], audio)


def serve():
    # Exact production STT callable, with only a fixed synthetic fixture and no
    # route/admission, ACP, TTS, or database interaction. Do not bind until ready.
    from .runtime import VoiceRuntime, stt_backend
    if stt_backend() != 'cohere-nano':
        raise RuntimeError('nano_backend_not_selected')
    digest = os.environ.get('R1_NANO_PROBE_SHA256', '')
    expected = os.environ.get('R1_NANO_PROBE_TEXT', '')
    if not re.fullmatch(r'[a-f0-9]{64}', digest) or not re.fullmatch(r'[a-z]+(?: [a-z]+)*', expected):
        raise RuntimeError('nano_probe_not_configured')
    probe = asset_root() / PROBE
    if probe.is_symlink() or not probe.is_file():
        raise RuntimeError('nano_probe_missing')
    with probe.open('rb') as f:
        if hashlib.file_digest(f, 'sha256').hexdigest() != digest:
            raise RuntimeError('nano_probe_hash_mismatch')
    text = VoiceRuntime().transcribe(probe)
    if re.sub(r'[^a-z ]', '', text.lower()) != expected:
        raise RuntimeError('nano_startup_phrase_mismatch')
    print('SARAH_STT_READY backend=cohere_v2 model=cohere-transcribe-2-nano-q8_0'
          f' runtime=crispasr-v0.8.57 device=cpu threads={THREADS} sha256={MODEL_SHA256}'
          ' synthetic_match=true dispatch=false', flush=True)
    from .server import main
    main()


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == 'worker':
        sys.exit(worker(Path(sys.argv[2])))
    if __package__ == 'bridge':
        serve()
    else:
        sys.exit(3)
