"""VTLo_unrestrict3d for Windows.

A local chat window over the LiteRT-LM Python runtime. Everything runs on this PC; the network is only
used by the web_fetch tool (when you turn tools on) and by Hugging Face downloads you start yourself.

Structure: Core (engine, conversation, settings) -> tiny local HTTP server (JSON + SSE) -> the UI in
ui/index.html, shown in a native window (pywebview / WebView2) or, if that is missing, in the browser.
"""
from __future__ import annotations

import gzip
import http.cookiejar
import json
import os
import queue
import random
import re
import shutil
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
DATA = Path(os.environ.get("LOCALAPPDATA") or (Path.home() / ".local" / "share")) / "VTLo_unrestrict3d"
MODELS = DATA / "models"
CACHE = DATA / "cache"
CFG = DATA / "settings.json"
CTX_CHOICES = [2048, 4096, 8192, 16384, 32768]
APP_TITLE = "VTLo_unrestrict3d"


# --------------------------------------------------------------------------------------------
# web_fetch: gakido-style in-app web access (browser header profiles, cookies, redirects, retries)
# --------------------------------------------------------------------------------------------
PROFILES = {
    "chrome": {
        "sec-ch-ua": '"Chromium";v="131", "Not_A Brand";v="24", "Google Chrome";v="131"',
        "sec-ch-ua-mobile": "?0", "sec-ch-ua-platform": '"Windows"',
        "upgrade-insecure-requests": "1",
        "user-agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "sec-fetch-site": "none", "sec-fetch-mode": "navigate", "sec-fetch-user": "?1", "sec-fetch-dest": "document",
        "accept-encoding": "gzip, deflate", "accept-language": "en-US,en;q=0.9",
    },
    "firefox": {
        "user-agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0",
        "accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "accept-language": "en-US,en;q=0.5", "accept-encoding": "gzip, deflate",
        "upgrade-insecure-requests": "1", "sec-fetch-dest": "document", "sec-fetch-mode": "navigate", "sec-fetch-site": "none",
    },
    "safari": {
        "user-agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15",
        "accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "accept-language": "en-US,en;q=0.9", "accept-encoding": "gzip, deflate",
    },
}
_JAR = http.cookiejar.CookieJar()


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):  # we follow redirects ourselves to keep headers and method rules
        return None


_OPENER = urllib.request.build_opener(_NoRedirect, urllib.request.HTTPCookieProcessor(_JAR))


def html_to_text(html: str) -> str:
    m = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
    title = m.group(1).strip() if m else ""
    t = re.sub(r"<(script|style|noscript|svg)[\s\S]*?</\1>", " ", html, flags=re.I)
    t = re.sub(r"<br\s*/?>|</(p|div|li|h[1-6]|tr)>", "\n", t, flags=re.I)
    t = re.sub(r"<[^>]+>", " ", t)
    for a, b in (("&nbsp;", " "), ("&amp;", "&"), ("&lt;", "<"), ("&gt;", ">"), ("&quot;", '"'), ("&#39;", "'")):
        t = t.replace(a, b)
    t = re.sub(r"[ \t]+", " ", t)
    t = re.sub(r"\n\s*\n+", "\n", t).strip()
    return f"# {title}\n{t}" if title else t


def _read(resp) -> bytes:
    raw = resp.read(2_000_000)
    enc = (resp.headers.get("Content-Encoding") or "").lower()
    if enc == "gzip":
        return gzip.decompress(raw)
    if enc == "deflate":
        try:
            return zlib.decompress(raw)
        except zlib.error:
            return zlib.decompress(raw, -zlib.MAX_WBITS)
    return raw


def fetch_once(url: str, method: str, headers: dict, body: str | None, profile: dict):
    for _ in range(9):
        hdrs = dict(profile)
        hdrs.update({k.lower(): v for k, v in headers.items()})
        data = body.encode() if body and method != "GET" else None
        req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
        try:
            resp = _OPENER.open(req, timeout=25)
        except urllib.error.HTTPError as e:
            resp = e
        code = resp.status if hasattr(resp, "status") else resp.code
        loc = resp.headers.get("Location")
        if 300 <= code < 400 and loc:
            url = urllib.parse.urljoin(url, loc)
            if code not in (307, 308):
                method, body = "GET", None
            continue
        raw = _read(resp)
        ctype = resp.headers.get("Content-Type", "")
        charset = re.search(r"charset=([\w-]+)", ctype)
        return code, url, ctype, raw.decode(charset.group(1) if charset else "utf-8", "replace")
    return 310, url, "", "too many redirects"


def web_fetch_impl(url: str, method: str = "GET", headers: str = "", body: str = "", profile: str = "chrome") -> str:
    if not url.startswith("http"):
        url = "https://" + url
    prof = PROFILES.get(profile or "chrome", PROFILES["chrome"])
    try:
        extra = json.loads(headers) if headers.strip().startswith("{") else {}
    except ValueError:
        extra = {}
    last = "request failed"
    for attempt in range(4):
        try:
            code, final, ctype, txt = fetch_once(url, (method or "GET").upper(), extra, body or None, prof)
            if code == 429 or code >= 500:
                last = f"HTTP {code}"
                raise RuntimeError(last)
            text = html_to_text(txt) if ("html" in ctype.lower() or txt.lstrip().startswith("<")) else txt
            return json.dumps({"status": code, "url": final, "content_type": ctype,
                               "text": text[:6000], "truncated": len(text) > 6000})
        except Exception as e:  # noqa: BLE001
            last = str(e) or type(e).__name__
            if attempt < 3:
                time.sleep((0.5 * 2 ** attempt) + random.random() * 0.3)
    return json.dumps({"error": last})


# --------------------------------------------------------------------------------------------
# Hugging Face
# --------------------------------------------------------------------------------------------
def _hf_headers(token: str) -> dict:
    return {"Authorization": f"Bearer {token}"} if token else {}


def hf_list(repo: str, token: str) -> list[dict]:
    req = urllib.request.Request(f"https://huggingface.co/api/models/{repo}?blobs=true", headers=_hf_headers(token))
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            info = json.load(r)
    except urllib.error.HTTPError as e:
        raise RuntimeError({401: "Token refused (401).", 403: "Access denied (403): accept the licence on the repo page or use a token with access.",
                            404: "Repo not found (404)."}.get(e.code, f"HTTP {e.code}"))
    return [{"name": s["rfilename"], "size": s.get("size") or 0} for s in info.get("siblings", []) if s["rfilename"].endswith(".litertlm")]


class _HfRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        r = super().redirect_request(req, fp, code, msg, headers, newurl)
        if r is not None and not urllib.parse.urlparse(newurl).hostname.endswith("huggingface.co"):
            r.headers.pop("Authorization", None)  # the token only ever goes to huggingface.co
            r.unredirected_hdrs.pop("Authorization", None)
        return r


# --------------------------------------------------------------------------------------------
# Core
# --------------------------------------------------------------------------------------------
class Core:
    def __init__(self, engine_factory=None):
        DATA.mkdir(parents=True, exist_ok=True)
        MODELS.mkdir(parents=True, exist_ok=True)
        CACHE.mkdir(parents=True, exist_ok=True)
        self.cfg = {"active": "", "ctx": 4096, "auto_reset": True, "tools": False, "hf_repo": "", "hf_token": ""}
        try:
            self.cfg.update(json.loads(CFG.read_text("utf-8")))
        except Exception:  # noqa: BLE001
            pass
        self.lock = threading.RLock()
        self.engine = None
        self.conv = None
        self.status = "Starting"
        self.error = ""
        self.ready = False
        self.backend = ""
        self.generating = False
        self.messages: list[dict] = []
        self.ctx_from = 0
        self.dl = {"name": "", "mb": 0, "total": 0, "msg": "", "cancel": False}
        self.hf_files: list[dict] = []
        self.hf_msg = ""
        self._events: queue.Queue | None = None
        self._engine_factory = engine_factory
        self._load_id = 0

    # settings ------------------------------------------------------------------------------
    def save(self):
        CFG.write_text(json.dumps(self.cfg, indent=1), "utf-8")

    def models(self) -> list[dict]:
        return [{"name": p.name, "mb": p.stat().st_size >> 20} for p in sorted(MODELS.glob("*.litertlm"))]

    def active_path(self) -> Path | None:
        names = [m["name"] for m in self.models()]
        if not names:
            return None
        if self.cfg["active"] not in names:
            self.cfg["active"] = names[0]
            self.save()
        return MODELS / self.cfg["active"]

    # engine --------------------------------------------------------------------------------
    def _close(self):
        for o in (self.conv, self.engine):
            try:
                if o is not None:
                    o.close()
            except Exception:  # noqa: BLE001
                pass
        self.conv = self.engine = None
        self.ready = False

    def _make_engine(self, path: Path):
        if self._engine_factory:
            return self._engine_factory(path, self.cfg["ctx"])
        import litert_lm
        litert_lm.set_min_log_severity(litert_lm.LogSeverity.ERROR)
        tries = [("GPU", True), ("GPU", False), ("CPU", False)]
        last = None
        for name, mtp in tries:
            try:
                kw = dict(backend=getattr(litert_lm.Backend, name)(), max_num_tokens=self.cfg["ctx"], cache_dir=str(CACHE))
                if mtp:
                    kw["enable_speculative_decoding"] = True
                eng = litert_lm.Engine(str(path), **kw)
                return eng, name + (" + MTP" if mtp else "")
            except Exception as e:  # noqa: BLE001
                last = e
        raise RuntimeError(f"Could not start the model: {last}")

    def _new_conv(self):
        import litert_lm
        kw = {"sampler_config": litert_lm.SamplerConfig(top_k=64, top_p=0.95, temperature=1.0)}
        if self.cfg["tools"]:
            kw["tools"] = [self._tool_web_fetch()]
            kw["system_message"] = ("You are a helpful assistant with tools. To read a web page call web_fetch "
                                    "(it works inside the app; never ask the user to open a browser). Otherwise answer directly.")
        return self.engine.create_conversation(**kw)

    def _tool_web_fetch(self):
        def web_fetch(url: str, method: str = "GET", headers: str = "", body: str = "", profile: str = "chrome") -> str:
            """Opens a web page or calls an HTTP endpoint inside the app (no browser is launched) and returns the page as plain text.

            Args:
                url: The URL to open.
                method: GET (default), POST, PUT or DELETE.
                headers: Optional JSON object with extra request headers.
                body: Optional request body.
                profile: Browser profile to present: chrome (default), firefox or safari.
            """
            q = self._events
            if q:
                q.put({"t": "tool", "text": f"⚙ web_fetch {url}"})
                if getattr(self, "_cur", None) is not None:
                    self._cur["tools"] += f"⚙ web_fetch {url}\n"
            return web_fetch_impl(url, method, headers, body, profile)
        return web_fetch

    def load(self, clear_chat: bool = True, note: str = ""):
        with self.lock:
            self._load_id += 1
            my = self._load_id
        threading.Thread(target=self._load, args=(my, clear_chat, note), daemon=True).start()

    def _load(self, my: int, clear_chat: bool, note: str):
        with self.lock:
            self._close()
            self.error = ""
            if clear_chat:
                self.messages, self.ctx_from = [], 0
            path = self.active_path()
            if path is None:
                self.status, self.error = "No model", "Load a model from your PC or download one from Hugging Face (MODEL button)."
                return
            self.status = "Loading model"
        try:
            eng, backend = self._make_engine(path)
            if my != self._load_id:
                eng.close()
                return
            with self.lock:
                self.engine, self.backend = eng, backend
                self.conv = self._new_conv()
                self.ready, self.status = True, "Ready"
                if note:
                    self.messages.append({"role": "note", "text": note})
        except Exception as e:  # noqa: BLE001
            with self.lock:
                self.status, self.error = "Model failed", str(e)

    def reset_context(self, note: str = ""):
        with self.lock:
            if not self.ready or self.generating:
                return
            try:
                self.conv.close()
            except Exception:  # noqa: BLE001
                pass
            self.conv = self._new_conv()
            if note:
                self.messages.append({"role": "note", "text": note})
                self.ctx_from = len(self.messages)
            else:
                self.messages, self.ctx_from = [], 0

    def used_tokens(self) -> int:
        return int(sum(len(m.get("text", "")) + len(m.get("tools", "")) for m in self.messages[self.ctx_from:] if m["role"] != "note") / 3.6)

    # chat ----------------------------------------------------------------------------------
    def send(self, text: str, events: queue.Queue):
        """Runs one turn in a worker thread, pushing {t: text|tool|note|done|error} events."""
        def run():
            try:
                with self.lock:
                    if not self.ready or self.generating:
                        events.put({"t": "error", "text": "Model not ready."})
                        return
                    self.generating = True
                    ctx = self.cfg["ctx"]
                    if self.cfg["auto_reset"] and self.used_tokens() + len(text) / 3.6 + 600 > ctx * 0.85:
                        try:
                            self.conv.close()
                        except Exception:  # noqa: BLE001
                            pass
                        self.conv = self._new_conv()
                        self.messages.append({"role": "note", "text": "Context was full: started a fresh context."})
                        self.ctx_from = len(self.messages)
                        events.put({"t": "note", "text": "Context was full: started a fresh context."})
                    self.messages.append({"role": "user", "text": text})
                    msg = {"role": "model", "text": "", "tools": ""}
                    self.messages.append(msg)
                    self._events = events
                    self._cur = msg
                    conv = self.conv
                for chunk in conv.send_message_async(text):
                    piece = "".join(c.get("text", "") for c in chunk.get("content", []) if c.get("type") == "text")
                    if piece:
                        msg["text"] += piece
                        events.put({"t": "text", "text": piece})
                events.put({"t": "done"})
            except Exception as e:  # noqa: BLE001
                events.put({"t": "error", "text": str(e)})
            finally:
                self._events = None
                with self.lock:
                    self.generating = False
        threading.Thread(target=run, daemon=True).start()

    def stop(self):
        try:
            if self.conv is not None and self.generating:
                self.conv.cancel_process()
        except Exception:  # noqa: BLE001
            pass

    # models --------------------------------------------------------------------------------
    def import_model(self, src: str):
        p = Path(src)
        if not p.is_file():
            raise RuntimeError("File not found.")
        dest = MODELS / (p.stem + ".litertlm")
        if p.resolve() != dest.resolve():
            shutil.copyfile(p, dest)
        self.cfg["active"] = dest.name
        self.save()
        self.load(True, "")

    def select(self, name: str):
        if name in [m["name"] for m in self.models()]:
            self.cfg["active"] = name
            self.save()
            self.load(True, "")

    def delete(self, name: str):
        if self.generating:
            return
        was = name == self.cfg["active"]
        (MODELS / Path(name).name).unlink(missing_ok=True)
        if was:
            self.cfg["active"] = ""
            self.save()
            self.load(True, "")

    def set_ctx(self, n: int):
        if n in CTX_CHOICES and n != self.cfg["ctx"] and not self.generating:
            self.cfg["ctx"] = n
            self.save()
            self.load(False, f"Context window set to {n} tokens.")

    def hf_find(self, repo: str, token: str):
        self.cfg["hf_repo"], self.cfg["hf_token"] = repo, token
        self.save()
        try:
            self.hf_files = hf_list(repo, token)
            self.hf_msg = "" if self.hf_files else "No .litertlm file in this repo."
        except Exception as e:  # noqa: BLE001
            self.hf_files, self.hf_msg = [], str(e)

    def hf_download(self, repo: str, name: str, token: str):
        if self.dl["name"]:
            return
        self.cfg["hf_repo"], self.cfg["hf_token"] = repo, token
        self.save()
        threading.Thread(target=self._download, args=(repo, name, token), daemon=True).start()

    def _download(self, repo: str, name: str, token: str):
        dl = self.dl
        dl.update(name=name, mb=0, total=0, msg="", cancel=False)
        dest = MODELS / (Path(name).name)
        part = dest.with_suffix(dest.suffix + ".part")
        url = f"https://huggingface.co/{repo}/resolve/main/{urllib.parse.quote(name)}"
        opener = urllib.request.build_opener(_HfRedirect)
        try:
            for attempt in range(6):
                have = part.stat().st_size if part.exists() else 0
                req = urllib.request.Request(url, headers={**_hf_headers(token), **({"Range": f"bytes={have}-"} if have else {})})
                try:
                    with opener.open(req, timeout=60) as r:
                        total = have + int(r.headers.get("Content-Length") or 0)
                        free = shutil.disk_usage(MODELS).free
                        if total - have > free:
                            raise RuntimeError("Not enough free disk space.")
                        dl["total"] = total >> 20
                        with open(part, "ab" if have and r.status == 206 else "wb") as f:
                            done = have if r.status == 206 else 0
                            while True:
                                if dl["cancel"]:
                                    raise RuntimeError("Cancelled.")
                                buf = r.read(1 << 20)
                                if not buf:
                                    break
                                f.write(buf)
                                done += len(buf)
                                dl["mb"] = done >> 20
                    break
                except urllib.error.HTTPError as e:
                    raise RuntimeError({401: "Token refused (401).", 403: "Access denied (403): accept the licence on the repo page or use a token with access.",
                                        404: "File not found (404)."}.get(e.code, f"HTTP {e.code}"))
                except (urllib.error.URLError, OSError, TimeoutError):
                    if attempt == 5:
                        raise
                    time.sleep(2 * (attempt + 1))
            part.replace(dest)
            self.cfg["active"] = dest.name
            self.save()
            self.load(True, "")
            dl["msg"] = "Downloaded."
        except Exception as e:  # noqa: BLE001
            dl["msg"] = str(e)
        finally:
            dl["name"] = ""

    # state ---------------------------------------------------------------------------------
    def state(self) -> dict:
        return {
            "title": APP_TITLE, "status": self.status, "error": self.error, "ready": self.ready, "backend": self.backend,
            "generating": self.generating, "messages": self.messages, "ctx": self.cfg["ctx"], "ctx_choices": CTX_CHOICES,
            "used": self.used_tokens(), "auto_reset": self.cfg["auto_reset"], "tools": self.cfg["tools"],
            "models": self.models(), "active": self.cfg["active"], "hf_repo": self.cfg["hf_repo"], "hf_token": self.cfg["hf_token"],
            "hf_files": self.hf_files, "hf_msg": self.hf_msg, "dl": self.dl,
        }


# --------------------------------------------------------------------------------------------
# HTTP + window
# --------------------------------------------------------------------------------------------
def make_handler(core: Core, pick):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):  # silence
            pass

        def _json(self, obj, code=200):
            b = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)

        def do_GET(self):
            if self.path.startswith("/api/state"):
                return self._json(core.state())
            f = {"/": "index.html", "/index.html": "index.html", "/icon.png": "icon.png"}.get(self.path.split("?")[0])
            if not f:
                return self._json({"error": "not found"}, 404)
            p = ROOT / "ui" / f if f == "index.html" else ROOT / f
            b = p.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8" if f.endswith(".html") else "image/png")
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)

        def do_POST(self):
            n = int(self.headers.get("Content-Length") or 0)
            try:
                a = json.loads(self.rfile.read(n) or b"{}")
            except ValueError:
                a = {}
            path = self.path
            try:
                if path == "/api/send":
                    q: queue.Queue = queue.Queue()
                    core.send(a.get("text", ""), q)
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.close_connection = True
                    while True:
                        ev = q.get()
                        self.wfile.write(b"data: " + json.dumps(ev).encode() + b"\n\n")
                        self.wfile.flush()
                        if ev["t"] in ("done", "error"):
                            return
                elif path == "/api/stop":
                    core.stop()
                elif path == "/api/reset":
                    core.reset_context()
                elif path == "/api/ctx":
                    core.set_ctx(int(a["n"]))
                elif path == "/api/autoreset":
                    core.cfg["auto_reset"] = bool(a["on"]); core.save()
                elif path == "/api/tools":
                    core.cfg["tools"] = bool(a["on"]); core.save()
                    core.reset_context("Tools " + ("on" if a["on"] else "off") + ": started a fresh context.")
                elif path == "/api/select":
                    core.select(a["name"])
                elif path == "/api/delete":
                    core.delete(a["name"])
                elif path == "/api/pick":
                    f = pick()
                    if f:
                        threading.Thread(target=core.import_model, args=(f,), daemon=True).start()
                    return self._json({"picked": bool(f)})
                elif path == "/api/hf/find":
                    core.hf_find(a["repo"].strip(), a.get("token", "").strip())
                elif path == "/api/hf/download":
                    core.hf_download(a["repo"].strip(), a["file"].strip(), a.get("token", "").strip())
                elif path == "/api/hf/cancel":
                    core.dl["cancel"] = True
                else:
                    return self._json({"error": "not found"}, 404)
                self._json({"ok": True})
            except (BrokenPipeError, ConnectionResetError):
                pass
            except Exception as e:  # noqa: BLE001
                self._json({"error": str(e)}, 400)

    return H


def main():
    core = Core()
    window = {"w": None}

    def pick():
        w = window["w"]
        if w is not None:
            import webview
            r = w.create_file_dialog(webview.OPEN_DIALOG, file_types=("LiteRT-LM model (*.litertlm)", "All files (*.*)"))
            return r[0] if r else None
        import tkinter
        from tkinter import filedialog
        root = tkinter.Tk(); root.withdraw(); root.attributes("-topmost", True)
        f = filedialog.askopenfilename(filetypes=[("LiteRT-LM model", "*.litertlm"), ("All files", "*.*")])
        root.destroy()
        return f or None

    srv = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(core, pick))
    srv.daemon_threads = True
    url = f"http://127.0.0.1:{srv.server_address[1]}/"
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    core.load()
    try:
        import webview
        window["w"] = webview.create_window(APP_TITLE, url, width=460, height=860, min_size=(380, 600), background_color="#181818")
        webview.start()
    except Exception:  # noqa: BLE001  (no WebView2 / pywebview: fall back to the default browser)
        import webbrowser
        webbrowser.open(url)
        print(f"{APP_TITLE} is running at {url}  (Ctrl+C to quit)")
        try:
            while True:
                time.sleep(3600)
        except KeyboardInterrupt:
            pass
    core._close()


if __name__ == "__main__":
    main()
