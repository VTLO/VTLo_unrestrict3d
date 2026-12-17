<p align="center"><img src="docs/banner.gif" alt="VTLo_unrestrict3d — ONE / TWO" width="100%"></p>

# VTLo_unrestrict3d

Two Android builds of the same idea: a private chat that runs a model on your phone. Choose a build:

| | **ONE** — minimal | **TWO** — full suite |
| --- | --- | --- |
| Engine | LiteRT-LM (`.litertlm`) | llama.cpp (GGUF) + Whisper + on-device TTS |
| Focus | Crash-free, plain dark chat | Models, voices, tools, benchmark |
| GPU / NPU | GPU with MTP, CPU fallback | OpenCL/Adreno GPU, Qualcomm Hexagon NPU |
| Skills & MCP | Agent Skills + MCP servers | Tool use |
| Languages | English | 16 |
| Android | 12+ · arm64 | 7+ · arm64 |
| **APK** | [`VTLo_unrestrict3d-arm64.apk`](https://github.com/VTLO/VTLo_unrestrict3d/releases/latest/download/VTLo_unrestrict3d-arm64.apk) | [`VTLo_unrestrict3d-arm64TWO.apk`](https://github.com/VTLO/VTLo_unrestrict3d/releases/latest/download/VTLo_unrestrict3d-arm64TWO.apk) |
| Source | [repo root](.) | [`two/`](two) |

Direct download of ONE from the repo: [`releases/VTLo_unrestrict3d-arm64.apk`](https://github.com/VTLO/VTLo_unrestrict3d/raw/main/releases/VTLo_unrestrict3d-arm64.apk).

Both APKs are debug-signed. ONE and TWO use different app ids and install side by side; installing over a build signed with another key requires uninstalling first.


### Windows

ONE also runs on Windows 10/11 (x64): same chat, model manager (load from your PC or Hugging Face with a token), context reset / size / auto-reset, and the built-in `web_fetch` tool. It uses the LiteRT-LM Python runtime (GPU with MTP, CPU fallback) and shows the same UI in a native window.

| | |
| --- | --- |
| **Portable app (.exe)** | [`VTLo_unrestrict3d-windows.zip`](https://github.com/VTLO/VTLo_unrestrict3d/releases/latest/download/VTLo_unrestrict3d-windows.zip) — unzip, run `VTLo_unrestrict3d.exe` (built by GitHub Actions on each push to `windows/`) |
| **Source, runs right away** | [`VTLo_unrestrict3d-windows-source.zip`](https://github.com/VTLO/VTLo_unrestrict3d/raw/main/releases/VTLo_unrestrict3d-windows-source.zip) — unzip, double-click `run.bat` (needs Python 3.10+; installs its parts once) |
| Source | [`windows/`](windows) |

Skills / MCP servers are not in the Windows build yet. Models and settings live in `%LOCALAPPDATA%\VTLo_unrestrict3d`.

---

## ONE — minimal LiteRT-LM chat

Offline inference. The internet is only used by skills and MCP tool calls, and only when you turn them on.

- **Install** — open the APK (allow unknown apps), tap **IMPORT MODEL**, pick your `.litertlm`.
- **Model** — tap **MODEL**: load from storage, or search a Hugging Face repo (`owner/name`, optional token) and download a `.litertlm` (resumable). Context window 2k–32k tokens; **RESET** clears it, **Auto-reset** does it at about 85% full.
- **Skills & tools** — tap **SKILLS** (off by default). Skills use the AI Edge Gallery format (`SKILL.md` + optional `scripts/index.html`); the model gets `load_skill`, `run_js`, `run_intent` and `web_fetch`. `web_fetch` is built in (gakido-style: browser header profiles, cookies, redirects, retries, optional JavaScript render in a hidden WebView), so pages are read inside the app and no browser is ever launched. Streamable-HTTP MCP servers expose all their tools.
- **Build** — `flake.nix` pins JDK 21, Gradle 9, Android SDK 37, AGP 9.2.1:

```
nix develop --command bash -c 'export GRADLE_USER_HOME=$PWD/.gradle-home && gradle :app:assembleDebug'
```

---

## TWO — full on-device suite

Chat with GGUF models, voice in and out, tool use and a built-in benchmark, all on the phone. No account, no cloud.

- **Install** — open the APK, then **Models** → download or add a GGUF (Hugging Face or local file).
- **Build** — Node per `two/.nvmrc`, Yarn, JDK 17+, Android SDK 37, NDK 27.3:

```
cd two
yarn install
cd android && ./gradlew assembleProdRelease
```

Output: `two/android/app/build/outputs/apk/prod/release/`.

---

<sub>VTLO · TWO keeps its MIT licence file in <a href="two/LICENSE">two/LICENSE</a></sub>
