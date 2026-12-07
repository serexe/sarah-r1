# Build and setup

## Native client

Requires Qt 5.15 development packages for Core, Gui, Qml, Quick, Multimedia and Network, a C++17 compiler, CMake 3.16+, and Lomiri.Components 1.3 at runtime. Ubuntu Touch ARM64 framework is `ubuntu-touch-24.04-1.x` as specified by `clickable.yaml` and `manifest.json`.

```sh
cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build --parallel 2
cmake --install build --prefix "$PWD/package"
```

Use an appropriate Ubuntu Touch ARM64 SDK/Clickable 8.10+ environment for a device package; a normal host build is not a device-compatible package. `clickable build` is the conventional SDK build entry point. No package upload or device installation is automatic. Metadata still uses the generic local package namespace `hermes-touch-voice.local`; choose a publisher-controlled namespace and maintainer contact before publishing. Keep C++ application identity, QML applicationName, package metadata, confinement and private-data paths consistent when changing it. Manifest version 0.2.6 is retained source metadata, not proof of a public release. CMake's 0.1.0 project version is likewise historical.

Optional native probes are retained as C++ source. They require Qt test/runtime libraries, local fixtures and isolated HOME. Historical shell harnesses depended on a private SDK/device layout and are deliberately omitted rather than presented as portable scripts. Native probes are not automatically exercised by pytest.

## Bridge

Use a dedicated unprivileged account and private directory; do not run a public listener as root. Python dependencies are in `requirements.txt`. `requirements-dev.txt` adds pytest. Supply an independently installed, compatible Hermes source tree and server-side authorized provider credentials for your saved global Hermes default. This repository does not include Hermes or its credentials. Verify internal API compatibility before enabling runtime; no tested Hermes release constraint is available.

### Default speech recognition: Cohere Transcribe 2 Nano

The bridge uses local Nano (English, CPU) when `R1_STT_BACKEND` is unset. Provision the [pinned Q8_0 GGUF](https://huggingface.co/cstr/cohere-transcribe-2.0-nano-GGUF/blob/9a191d6b52e9f34aeb69411cb801c0ec4931f857/cohere-transcribe-2-nano-q8_0.gguf) and [CrispASR v0.8.57 Linux x86-64 Python archive](https://github.com/CrispStrobe/CrispASR/releases/tag/v0.8.57) separately. The pinned libraries require Linux x86-64 with glibc 2.35 or newer; other architectures and locally rebuilt libraries do not satisfy these pins. The bridge also needs NumPy (in `requirements.txt`), system `ffmpeg` for WAV conversion, and permission to run `unshare --net -- true` as the bridge account, including under your service manager. Do not run the bridge as root to bypass this requirement.

Example from the repository root, as the bridge account:

```sh
unset R1_STT_BACKEND
export R1_NANO_STT_ASSETS="$PWD/.state/nano-stt"
(
  set -eu
  umask 077
  mkdir -p "$R1_NANO_STT_ASSETS"
  work=$(mktemp -d)
  trap 'rm -rf -- "$work"' 0
  cd "$work"
  curl -fLO https://github.com/CrispStrobe/CrispASR/releases/download/v0.8.57/crispasr-python-linux-x86_64.tar.gz
  printf '%s  %s\n' 86cd4983fafcb89c325d1e455df6293196168f132270e7d627ac378889575fb8 crispasr-python-linux-x86_64.tar.gz | sha256sum -c
  curl -fLO https://huggingface.co/cstr/cohere-transcribe-2.0-nano-GGUF/resolve/9a191d6b52e9f34aeb69411cb801c0ec4931f857/cohere-transcribe-2-nano-q8_0.gguf
  printf '%s  %s\n' 190d17c4cc5eb57cea55d4b8dae41ec1c033c6f7e8a7bd1efcd526d0cc4e9037 cohere-transcribe-2-nano-q8_0.gguf | sha256sum -c
  tar -xzf crispasr-python-linux-x86_64.tar.gz
  for lib in libcrispasr.so libggml.so libggml-base.so libggml-cpu.so libgomp.so.1 libblas.so.3; do
    cp -L "crispasr-python-linux-x86_64/crispasr/$lib" "$R1_NANO_STT_ASSETS/$lib"
  done
  mv cohere-transcribe-2-nano-q8_0.gguf "$R1_NANO_STT_ASSETS/"
)
```

Keep the asset directory trusted and not writable by untrusted users. Persist the absolute path in the bridge environment. Normal startup verifies the files against pinned hashes and exits before binding if configuration or assets are missing or invalid. Nothing downloads or switches to Whisper at runtime. An optional end-to-end pre-bind probe uses `python -m bridge.nano_stt` with the same server arguments, your own synthetic `readiness-synthetic.wav` in the asset directory, and `R1_NANO_PROBE_SHA256` / `R1_NANO_PROBE_TEXT` (normalized lowercase English words).

**Whisper opt-in:** Set `R1_STT_BACKEND=whisper` and explicitly provision the faster-whisper `base` model cache in `R1_WHISPER_MODELS` (default `.build/whisper-models` under the repo). The runtime uses `local_files_only=True`. Nano assets are not required in this mode.

**Optional TTS:** Obtain independently licensed Kokoro ONNX/voice assets, install `kokoro-onnx`, `onnxruntime`, `numpy`, `soundfile` in `R1_KOKORO_ROOT/venv`, and put `kokoro-v1.0.onnx` and `voices-v1.0.bin` in `R1_KOKORO_ROOT` (default `.build/kokoro-audition`). This TTS environment is invoked using its Python with `-I`; OS `ffmpeg` with libmp3lame is needed. Speech assets are not bundled; their license terms apply separately.

### Device and server

Provision locally (creates credentials: never commit or share output files):

```sh
umask 077
python -m bridge.prepare --state .state --origin https://companion.example.invalid:8787 --device example-device
```

Replace that reserved origin with your own hostname. Generate/provision a TLS certificate and private key outside source control whose SAN matches that hostname. For a private CA, put the CA certificate (not private key) into the app's private data directory as `server-ca.pem`. Normal hostname and peer verification remain enabled. Transfer only the generated device settings securely into the app private data directory as `settings.json`, or enter origin/device token in the setup UI. Keep file mode 0600 and directory mode 0700. Never supply Codex or HA credentials to the app.

```sh
python -m bridge.server --db .state/state.db --cert .state/server-ca.pem --key .state/server.key --hermes-source /opt/hermes-agent --backend acp --bind 127.0.0.1 --port 8787
```

Those are explicit generic paths. The server requires real local TLS and Hermes inputs; this command was not run against accounts/services during preparation. Loopback is the default; expose to devices only through an authenticated, appropriately firewalled TLS path. See configuration/security before enabling integrations. No systemd units are included because inherited ones were deployment-specific; use your service manager with private environment files, explicit paths, restrictive umask, no unnecessary privilege and a single bridge process.

## Optional power helper

See `power/README.md`. No helper service is installed automatically.
