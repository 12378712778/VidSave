#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VidSave L2：真实 Chromium（Playwright）+ 双端口跨域 Mock HLS 服务器端到端验证。

硬要求（AGENTS.md / 计划 4.1）：
  * 本脚本**直接从 Kotlin 源码**里抽 `pullJs` / `GATE_JS` / `HOOK_JS` / `SCAN_JS` / `probeJs`，
    不另写一份「长得像」的 JS。源码改了，这里跑的立刻就是新代码。
  * 双端口：端口 A 是页面站（前置遮罩 / 播放器 / 同源接口），端口 B 是 CDN
    （没有页面 Origin 直接 401 —— 复刻 video.example.com 那条 `not authorized` 的真实行为）。
  * 分片母本是用 `av` 现编的真实 MPEG-TS，AES-128-CBC 用 `cryptography` 真加密。

跑法：python tools/test_js_e2e.py
"""

from __future__ import annotations

import base64
import io
import json
import os
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.join(ROOT, "app", "src", "main", "java", "com", "vidsave", "app")
PAGE_PULLER = os.path.join(MAIN, "util", "PagePuller.kt")
WEBVIEW_EXTRACTOR = os.path.join(MAIN, "util", "WebViewExtractor.kt")
SNIFF_ACTIVITY = os.path.join(MAIN, "SniffActivity.kt")

FAILED: list[str] = []
PASSED: list[str] = []


# --------------------------------------------------------------------------- 断言

def check(cond: bool, name: str, detail: str = "") -> bool:
    if cond:
        PASSED.append(name)
        print(f"  [PASS] {name}")
        return True
    FAILED.append(name if not detail else f"{name} -> {detail}")
    print(f"  [FAIL] {name}" + (f" -> {detail}" if detail else ""))
    return False


# --------------------------------------------------------------------------- 从 Kotlin 抽真实 JS

def read_src(path: str) -> str:
    with open(path, "r", encoding="utf-8") as f:
        return f.read()


def triple_after(src: str, marker: str, occurrence: int = 0) -> str:
    """取 marker 之后第一个 `return \"\"\" ... \"\"\"` 的内容。"""
    idx = -1
    for _ in range(occurrence + 1):
        idx = src.index(marker, idx + 1)
    start = src.index('return """', idx) + len('return """')
    end = src.index('"""', start)
    return src[start:end]


def const_js(src: str, name: str) -> str:
    m = re.search(r'const\s+val\s+' + name + r'\s*=\s*"""(.*?)"""', src, re.S)
    if not m:
        raise RuntimeError(f"源码里找不到 {name}")
    return m.group(1)


def val_js(src: str, name: str) -> str:
    m = re.search(r'(?:private\s+)?val\s+' + name + r'\s*(?::\s*String)?\s*=\s*"""(.*?)"""', src, re.S)
    if not m:
        raise RuntimeError(f"源码里找不到 {name}")
    return m.group(1)


def load_scripts():
    puller = read_src(PAGE_PULLER)
    extractor = read_src(WEBVIEW_EXTRACTOR)
    sniff = read_src(SNIFF_ACTIVITY)

    return {
        "pull": triple_after(puller, "private fun pullJs(urls: List<String>, nonce: String): String"),
        "gate": const_js(extractor, "GATE_JS"),
        "hook": const_js(extractor, "HOOK_JS"),
        "scan": const_js(extractor, "SCAN_JS"),
        "probe": triple_after(extractor, "private fun probeJs(urls: List<String>): String"),
        "sniff_hook": val_js(sniff, "hookJs"),
        "sniff_scroll": val_js(sniff, "scrollJs"),
        "sniff_stop_scroll": val_js(sniff, "stopScrollJs"),
    }


def js_quote(s: str) -> str:
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


TEST_NONCE = "e2e_test_nonce_0123456789abcdef"


def fill_list(js: str, urls: list[str]) -> str:
    """把源码里的 Kotlin 插值占位 `[$arr]` 换成真实 URL 数组。"""
    arr = "[" + ",".join(js_quote(u) for u in urls) + "]"
    if "[$arr]" not in js:
        raise RuntimeError("JS 里没有找到 Kotlin 插值占位 [$arr]")
    return js.replace("[$arr]", arr)


def read_js_max_unacked_msg_bytes() -> int:
    """从 PagePuller.kt 动态解析 JS_MAX_UNACKED_MSG_BYTES（回退 36 MiB）。"""
    default_val = 36 * 1024 * 1024
    try:
        src = read_src(PAGE_PULLER)
        m = re.search(r"JS_MAX_UNACKED_MSG_BYTES\s*=\s*([0-9L_\s*]+)", src)
        if m:
            parts = [int(p.strip().rstrip("Ll").replace("_", "")) for p in m.group(1).split("*") if p.strip()]
            if parts:
                val = 1
                for p in parts:
                    val *= p
                return val
    except Exception:
        pass
    return default_val


def fill_pull(
    js: str,
    urls: list[str],
    nonce: str = TEST_NONCE,
    resume_cache: dict | None = None,
    quality_pref: str | None = None,
) -> str:
    """把源码里的 Kotlin 插值占位 `[$arr]`、`"$nonce"`、`$resumeJson`、`$qualityJs` 与 `$JS_MAX_UNACKED_MSG_BYTES` 换成真实值。"""
    out = fill_list(js, urls)
    if '"$nonce"' not in out:
        raise RuntimeError('pullJs 里没有找到 Kotlin 插值占位 "$nonce"')
    out = out.replace('"$nonce"', js_quote(nonce))
    resume_val = json.dumps(resume_cache, ensure_ascii=False) if resume_cache is not None else "null"
    quality_val = js_quote(quality_pref) if quality_pref else "null"
    out = out.replace("${resumeJson}", resume_val).replace("$resumeJson", resume_val)
    out = out.replace("${qualityJs}", quality_val).replace("$qualityJs", quality_val)
    max_unacked = str(read_js_max_unacked_msg_bytes())
    out = out.replace("${JS_MAX_UNACKED_MSG_BYTES}", max_unacked)
    out = out.replace("$JS_MAX_UNACKED_MSG_BYTES", max_unacked)
    return out


# --------------------------------------------------------------------------- 真实 MPEG-TS 母本

def make_ts(seconds: int = 5, fps: int = 25, width: int = 320, height: int = 240) -> bytes:
    import av
    import numpy as np

    buf = io.BytesIO()
    container = av.open(buf, mode="w", format="mpegts")
    stream = container.add_stream("mpeg2video", rate=fps)
    stream.width = width
    stream.height = height
    stream.pix_fmt = "yuv420p"
    stream.bit_rate = 2_500_000

    total = seconds * fps
    for i in range(total):
        img = np.zeros((height, width, 3), dtype=np.uint8)
        # 画面内容每一帧都不一样，保证是真的「多帧」而不是重复帧
        img[:, :, 0] = (i * 7) % 256
        img[:, :, 1] = (i * 3 + 60) % 256
        img[:, :, 2] = 90
        img[40:120, ((i * 9) % max(1, width - 120)):((i * 9) % max(1, width - 120)) + 120, :] = 220
        frame = av.VideoFrame.from_ndarray(img, format="rgb24")
        for pkt in stream.encode(frame):
            container.mux(pkt)
    for pkt in stream.encode():
        container.mux(pkt)
    container.close()
    return buf.getvalue()


def split_ts(ts: bytes, parts: int) -> list[bytes]:
    """按 188 字节（MPEG-TS 包长）的整数倍切，保证每片仍是合法包的整数个。"""
    pkt = 188
    usable = len(ts) - (len(ts) % pkt)
    chunk = (usable // parts) // pkt * pkt
    out = []
    pos = 0
    for _ in range(parts - 1):
        out.append(ts[pos:pos + chunk])
        pos += chunk
    out.append(ts[pos:])
    return out


# --------------------------------------------------------------------------- AES-128

def aes128_encrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    pad = 16 - (len(data) % 16)
    padded = data + bytes([pad]) * pad
    enc = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
    return enc.update(padded) + enc.finalize()


# --------------------------------------------------------------------------- HTTP

def send(handler: BaseHTTPRequestHandler, status: int, body, ctype="text/plain; charset=utf-8", extra=None):
    if isinstance(body, str):
        body = body.encode("utf-8")
    handler.send_response(status)
    handler.send_header("Content-Type", ctype)
    handler.send_header("Content-Length", str(len(body)))
    handler.send_header("Cache-Control", "no-store")
    for k, v in (extra or {}).items():
        handler.send_header(k, v)
    handler.end_headers()
    try:
        handler.wfile.write(body)
    except (BrokenPipeError, ConnectionResetError):
        pass


class BaseMock:
    def __init__(self, name: str):
        self.name = name
        outer = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):  # noqa: N802
                try:
                    outer.router(self, urlparse(self.path))
                except (BrokenPipeError, ConnectionResetError):
                    pass

            def do_OPTIONS(self):  # noqa: N802
                self.send_response(204)
                self.send_header("Access-Control-Allow-Origin", self.headers.get("Origin", "*"))
                self.send_header("Access-Control-Allow-Credentials", "true")
                self.send_header("Access-Control-Allow-Headers", "*")
                self.end_headers()

            def log_message(self, fmt, *args):
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self.origin = f"http://127.0.0.1:{self.port}"
        self.hits: dict[str, int] = {}
        self.origins_seen: list[str | None] = []

    def start(self):
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        return self

    def stop(self):
        try:
            self.httpd.shutdown()
        except Exception:
            pass

    def count(self, path: str) -> int:
        return self.hits.get(path, 0)

    def router(self, handler: BaseHTTPRequestHandler, url):
        send(handler, 404, "not found")

    def bump(self, path: str) -> int:
        self.hits[path] = self.hits.get(path, 0) + 1
        return self.hits[path]


# --------------------------------------------------------------------------- 桥（页面里替代 @JavascriptInterface）

BRIDGE_JS = r"""
(function(){
  var EXPECTED_NONCE = "__TEST_NONCE__";
  var state = {
    starts: [], segs: [], logs: [], errors: null, nonceRejects: [],
    doneCount: null, chunks: [], expect: null, count: 0, startInfo: null,
    gatePassed: false, postMessages: 0, acksSent: 0,
    cacheResets: [], resumeMode: false
  };
  window.__vs = state;
  function checkNonce(method, nonce){
    if (typeof nonce !== 'string' || nonce !== EXPECTED_NONCE) {
      state.nonceRejects.push({method: method, got: nonce});
      if (state.errors === null) {
        state.errors = 'nonce 校验失败(' + method + ')：期望 ' + EXPECTED_NONCE + ' 实际 ' + String(nonce);
      }
      return false;
    }
    return true;
  }
  function b64ToBytes(s){
    var bin = atob(s), out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  window.VS = {
    onmessage: null,
    postMessage: function(raw){
      state.postMessages++;
      var obj = JSON.parse(String(raw));
      var op = obj.op;
      var nonce = obj.nonce;
      if (op === 'start') {
        window.VS.start(obj.info, nonce);
      } else if (op === 'cacheReset') {
        window.VS.cacheReset(obj.reason, nonce);
      } else if (op === 'key') {
        window.VS.key(obj.key, nonce);
      } else if (op === 'log') {
        window.VS.log(obj.msg, nonce);
      } else if (op === 'total') {
        window.VS.total(obj.n, nonce);
      } else if (op === 'seg') {
        window.VS.seg(obj.index, obj.b64, obj.seq, obj.status, nonce);
        if (state.errors === null && typeof window.VS.onmessage === 'function') {
          var cb = window.VS.onmessage;
          Promise.resolve().then(function(){
            state.acksSent++;
            try { cb({data: 'ack'}); } catch (e) {}
          });
        }
      } else if (op === 'done') {
        window.VS.done(obj.n, nonce);
      } else if (op === 'fail') {
        window.VS.fail(obj.msg, nonce);
      }
    },
    start: function(j, nonce){
      if (!checkNonce('start', nonce)) return;
      var o = JSON.parse(j);
      state.starts.push(o);
      state.startInfo = o;
      state.count = o.count || 0;
      state.resumeMode = !!o.resumeMode;
      state.expect = state.resumeMode ? null : 0;
      if (o.init) state.chunks.push(b64ToBytes(o.init));
    },
    cacheReset: function(reason, nonce){
      if (!checkNonce('cacheReset', nonce)) return;
      state.cacheResets.push(String(reason || ''));
      state.resumeMode = false;
      state.expect = 0;
    },
    key: function(k, nonce){
      if (!checkNonce('key', nonce)) return;
    },
    seg: function(index, b64, seq, status, nonce){
      if (!checkNonce('seg', nonce)) return;
      var diag = state.startInfo && state.startInfo.diag;
      var isSliding = !!(diag ? diag.endlist === false : (state.startInfo && state.startInfo.endlist === false));
      // resumeMode（共享 .hls_cache_* 断点续传）下走真实 Kotlin 的 cache 分支：
      // PagePuller 按 index 落盘并累加 completedIndices，seq 天然带洞，不做连续性强校验。
      if (!state.resumeMode && state.expect !== null && seq !== state.expect) {
        if (isSliding && seq > state.expect) {
          state.logs.push('滑动窗口跳过丢失分片：期望 ' + state.expect + ' 实际 ' + seq);
        } else {
          state.errors = '分片序号不连续：期望 ' + state.expect + ' 实际 ' + seq;
          throw new Error(state.errors);
        }
      }
      if (!state.resumeMode) state.expect = seq + 1;
      var bytes = b64ToBytes(b64);
      state.segs.push({index: index, seq: seq, status: status, size: bytes.length});
      state.chunks.push(bytes);
    },
    log: function(m, nonce){
      if (!checkNonce('log', nonce)) return;
      state.logs.push(String(m));
    },
    total: function(n, nonce){
      if (!checkNonce('total', nonce)) return;
      if (n > state.count) state.count = n;
    },
    done: function(n, nonce){
      if (!checkNonce('done', nonce)) return;
      state.doneCount = n;
      state.doneAt = state.logs.slice();
    },
    fail: function(m, nonce){
      if (!checkNonce('fail', nonce)) return;
      state.errors = String(m);
      state.failedAt = state.logs.slice();
    }
  };
})();
""".replace("__TEST_NONCE__", TEST_NONCE)


def bytes_from_state(page) -> bytes:
    """把页面里攒下来的 Uint8Array 列表拼成一段 bytes。"""
    data = page.evaluate(
        "() => { var out = []; for (var c of window.__vs.chunks) out.push(Array.from(c)); return out; }"
    )
    return b"".join(bytes(x) for x in data)


def wait_settled(page, timeout=90_000):
    page.wait_for_function(
        "() => window.__vs && (window.__vs.doneCount !== null || window.__vs.errors !== null)",
        timeout=timeout,
    )


# --------------------------------------------------------------------------- 场景

def scenario_1(page, cdn, ts: bytes, parts: list[bytes], scripts):
    """Master 多码率选最高 + BOM + 明文分片字节 100% 一致。"""
    print("\n[场景 1] Master 多码率 + BOM 兼容 + 明文分片还原")
    page.goto(cdn.page_origin + "/page/1", wait_until="load")
    page.evaluate(BRIDGE_JS)

    js = fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s1/master.m3u8"])
    page.evaluate(js)
    wait_settled(page)

    logs = page.evaluate("() => window.__vs.logs")
    err = page.evaluate("() => window.__vs.errors")
    check(err is None, "场景1 没有报错", str(err))
    check(any("2 个 variant" in m and "2176000" in m for m in logs),
          "场景1 选中最高码率 variant（BANDWIDTH=2176000）", " | ".join(logs[:6]))
    check(any("主列表" in m for m in logs), "场景1 日志里标出这是主列表")

    got = bytes_from_state(page)
    check(got == ts, "场景1 分片还原字节与母本 100% 一致",
          f"got={len(got)} expect={len(ts)}")
    starts = page.evaluate("() => window.__vs.starts")
    check(len(starts) == 1 and starts[0]["count"] == len(parts),
          "场景1 桥收到的分片数正确", f"starts={starts}")
    check(starts[0]["key"] is None, "场景1 明文播放列表不该上报密钥")
    pm_count = page.evaluate("() => window.__vs.postMessages")
    ack_count = page.evaluate("() => window.__vs.acksSent")
    check(pm_count > 0 and ack_count >= len(parts),
          "场景1 走 WebMessageListener 主通道（postMessage + ack）",
          f"postMessages={pm_count} acksSent={ack_count}")


def scenario_2(page, cdn, scripts):
    """METHOD=NONE 与 AES-128 + EXT-X-MAP 组合，解密校验。"""
    print("\n[场景 2] METHOD=NONE + AES-128 + EXT-X-MAP")
    page.goto(cdn.page_origin + "/page/2", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s2/index.m3u8"]))
    wait_settled(page)

    err = page.evaluate("() => window.__vs.errors")
    check(err is None, "场景2 没有报错（METHOD=NONE 不该顶掉后面的 AES-128）", str(err))

    info = page.evaluate("() => window.__vs.startInfo")
    check(info is not None, "场景2 桥收到了 start 元信息")
    key = (info or {}).get("key") or {}
    check(str(key.get("method", "")).upper() == "AES-128",
          "场景2 密钥方式是 AES-128", str(key.get("method")))
    check((key.get("iv") or "").lower() == cdn.key_iv_hex().lower(),
          "场景2 IV 与播放列表一致", str(key.get("iv")))
    check(bool(info.get("init")), "场景2 收到了 EXT-X-MAP 初始化段")

    # 用页面报上来的密钥 + IV 真解一遍，验证「交给 Kotlin 的密文本身是对的」
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

    k = base64.b64decode(key["b64"])
    iv = bytes.fromhex(key["iv"])
    chunks = page.evaluate(
        "() => { var out = []; for (var c of window.__vs.chunks) out.push(Array.from(c)); return out; }"
    )
    raw = [bytes(c) for c in chunks]
    init_bytes = raw[0]
    check(init_bytes == cdn.s2_init, "场景2 初始化段字节一致")

    plain_all = b""
    for ct in raw[1:]:
        dec = Cipher(algorithms.AES(k), modes.CBC(iv)).decryptor()
        padded = dec.update(ct) + dec.finalize()
        plain_all += padded[:-padded[-1]]

    check(plain_all == cdn.s2_plain, "场景2 解密后与明文分片 100% 一致",
          f"{len(plain_all)} vs {len(cdn.s2_plain)}")


def scenario_3(page, cdn, ts, scripts):
    """无 ENDLIST 滑动窗口：三轮追片 + 按 seq 去重 + 不提前结束。"""
    print("\n[场景 3] 无 #EXT-X-ENDLIST 滑动窗口三轮追片")
    cdn.s3_round = 0
    page.goto(cdn.page_origin + "/page/3", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s3/index.m3u8"]))
    wait_settled(page, timeout=120_000)

    err = page.evaluate("() => window.__vs.errors")
    logs = page.evaluate("() => window.__vs.logs")
    segs = page.evaluate("() => window.__vs.segs")
    done_count = page.evaluate("() => window.__vs.doneCount")
    done_logs = page.evaluate("() => window.__vs.doneAt || []")

    check(err is None, "场景3 没有报错", str(err))
    check([s["seq"] for s in segs] == [0, 1, 2, 3, 4],
          "场景3 按 seq 去重、顺序正确（0,1,2,3,4）", str([s["seq"] for s in segs]))
    check(sum(1 for m in logs if "滑动窗口新增" in m) == 2,
          "场景3 两轮都有新分片（日志 2 次「滑动窗口新增」）",
          str([m for m in logs if "滑动窗口新增" in m]))
    check(any("没有 #EXT-X-ENDLIST" in m for m in logs), "场景3 识别出滑动窗口")
    check(done_count is not None, "场景3 最终 done 了")
    check(any("出现 #EXT-X-ENDLIST" in m for m in done_logs),
          "场景3 是取到 ENDLIST 才结束的，没有提前收工", str(done_logs[-3:]))
    check(cdn.count("/hls/s3/index.m3u8") >= 3,
          "场景3 播放列表被重新取了至少 3 轮",
          str(cdn.count("/hls/s3/index.m3u8")))

    got = bytes_from_state(page)
    check(got == ts, "场景3 五片拼回去等于母本", f"{len(got)} vs {len(ts)}")


def scenario_4a(page, cdn, scripts):
    """滑动窗口里序号前向跳段 → 跳号续录不删片，完成全部可抓分片。"""
    print("\n[场景 4a] 滑动窗口序号前向跳段续录")
    cdn.s4a_round = 0
    page.goto(cdn.page_origin + "/page/4a", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s4a/index.m3u8"]))
    wait_settled(page, timeout=120_000)

    st = page.evaluate("() => window.__vs")
    err = st.get("errors") or ""
    seqs = [s["seq"] for s in st.get("segs", [])]
    logs = "\n".join(st.get("logs", []))
    check(err == "", "场景4a 滑动窗口前向跳号不报错", err)
    check(seqs == [0, 1, 10, 11], "场景4a 跳号续录抓齐 [0, 1, 10, 11]", str(seqs))
    check("期望 2" in logs and "实际 10" in logs, "场景4a 日志记录跳号期望/实际", logs)


def scenario_4b(page, cdn, scripts):
    """播放列表 401 → 必须失败，不能空转。"""
    print("\n[场景 4b] 401 未授权必须失败")
    page.goto(cdn.page_origin + "/page/4b", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s4b/index.m3u8"]))
    wait_settled(page, timeout=120_000)

    err = page.evaluate("() => window.__vs.errors") or ""
    check("HTTP 401" in err, "场景4b 401 被报出来", err)
    check(page.evaluate("() => window.__vs.segs.length") == 0, "场景4b 一个分片都没写")


def scenario_4c(page, cdn, scripts):
    """200 但返回 HTML 拦截页 → 必须失败。"""
    print("\n[场景 4c] 非 #EXTM3U 拦截页必须失败")
    page.goto(cdn.page_origin + "/page/4c", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s4c/index.m3u8"]))
    wait_settled(page, timeout=60_000)

    err = page.evaluate("() => window.__vs.errors") or ""
    check("不是播放列表" in err, "场景4c 拦截页被识破", err)


def scenario_4d(page, cdn, scripts):
    """HLS VOD（含 #EXT-X-ENDLIST）分片断号/缺片必须报错，绝不允许跳号拼残片。"""
    print("\n[场景 4d] HLS VOD 分片断号与缺片拦截")
    page.goto(cdn.page_origin + "/page/4d", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s4d/index.m3u8"]))
    wait_settled(page, timeout=120_000)

    st = page.evaluate("() => window.__vs")
    err = st.get("errors") or ""
    seqs = [s["seq"] for s in st.get("segs", [])]
    check("HTTP 404" in err, "场景4d VOD 中间分片 404 必须报错", err)
    check(st.get("doneCount") is None, "场景4d VOD 缺片时不得触发 done", str(st.get("doneCount")))
    check(2 not in seqs, "场景4d VOD 缺片时后续分片 seg2 不得越过缺口落盘", str(seqs))

    # 再直接验证 VOD 模式下桥层对断号（seq 0 -> 2）的严格拒绝
    page.goto(cdn.page_origin + "/page/4d_gap", wait_until="load")
    page.evaluate(BRIDGE_JS)
    gap_err = page.evaluate(
        """(nonce) => {
            window.VS.postMessage(JSON.stringify({
                op: 'start',
                info: JSON.stringify({count: 3, key: null, init: null, diag: {endlist: true, duration: 12}}),
                nonce: nonce
            }));
            window.VS.postMessage(JSON.stringify({op: 'seg', index: 0, b64: btoa('seg0'), seq: 0, status: 200, nonce: nonce}));
            try {
                window.VS.postMessage(JSON.stringify({op: 'seg', index: 1, b64: btoa('seg2'), seq: 2, status: 200, nonce: nonce}));
            } catch (e) {
                return String(e && e.message ? e.message : e);
            }
            return window.__vs.errors || '';
        }""",
        TEST_NONCE,
    )
    check("分片序号不连续" in gap_err and "期望 1 实际 2" in gap_err,
          "场景4d VOD 模式 seq 0->2 断号必须被桥层严格拦截", gap_err)


def scenario_5(page, cdn, scripts):
    """GATE_JS 点掉前置遮罩 + HOOK_JS 抓到无后缀播放列表 + probeJs + SCAN_JS。"""
    print("\n[场景 5] 前置遮罩 / fetch 钩子 / 页面内探测 / DOM 扫描")
    # 模拟 onPageStarted 的最早期注入
    page.add_init_script(scripts["hook"])
    page.goto(cdn.page_origin + "/page/5", wait_until="load")

    gate_result = page.evaluate(scripts["gate"])
    check(str(gate_result).startswith("clicked:"), "场景5 GATE_JS 点中了前置遮罩", str(gate_result))
    page.wait_for_function("() => window.__gatePassed === true", timeout=10_000)
    check(True, "场景5 点完门之后页面的回调真的跑了（遮罩消失）")

    page.wait_for_function("() => (window.__vsPl || []).length > 0", timeout=15_000)
    hooked = page.evaluate("() => window.__vsPl")
    check(any("api/playlist" in h["u"] for h in hooked),
          "场景5 HOOK_JS 抓到没有 .m3u8 后缀的播放列表", str([h["u"] for h in hooked]))
    check(any(h["b"].startswith("#EXTM3U") for h in hooked),
          "场景5 钩子保存的是播放列表正文")

    probe_url = f"{cdn.origin}/hls/s5/index.m3u8"
    page.evaluate(fill_list(scripts["probe"], [probe_url]))
    page.wait_for_function("() => (window.__vsProbeOk || []).length > 0", timeout=15_000)
    check(probe_url in page.evaluate("() => window.__vsProbeOk"),
          "场景5 probeJs 用页面身份跨域拿到了播放列表")

    scan = page.evaluate(scripts["scan"])
    import json

    data = json.loads(scan)
    check(data["v"] >= 1, "场景5 SCAN_JS 数到了 video 元素", str(data["v"]))
    check(any("hls/s5/seg0.ts" in u for u in data["u"]),
          "场景5 SCAN_JS 从 DOM 里拿到了视频地址", str(data["u"][:4]))
    check(any(probe_url in k for k in data["k"]),
          "场景5 SCAN_JS 带回了页面内探测成功的播放列表", str(data["k"]))
    check(data["t"].startswith("VidSave E2E"), "场景5 标题读对了", data["t"])
    check(data["n"] >= 1, "场景5 钩子请求计数 > 0", str(data["n"]))


def scenario_6(page, cdn, scripts):
    """SniffActivity.kt 真实 hookJs / scrollJs / stopScrollJs 抽取与行为校验。"""
    print("\n[场景 6] SniffActivity.kt JS 抽取与 GraphQL 钩子/自动滚动校验")
    check(len(scripts["sniff_hook"]) > 100 and "VidSaveBridge" in scripts["sniff_hook"],
          "场景6 从 SniffActivity.kt 抽出真实 hookJs")
    check(len(scripts["sniff_scroll"]) > 80 and "__vsScrollState" in scripts["sniff_scroll"],
          "场景6 从 SniffActivity.kt 抽出真实 scrollJs")
    check(len(scripts["sniff_stop_scroll"]) > 30 and "__vsScrollState" in scripts["sniff_stop_scroll"],
          "场景6 从 SniffActivity.kt 抽出真实 stopScrollJs")

    page.goto(cdn.page_origin + "/page/6", wait_until="load")
    page.evaluate(
        """() => {
            window.__sniffMsgs = [];
            window.VidSaveBridge = {
                postMessage: function(raw) {
                    window.__sniffMsgs.push(JSON.parse(String(raw)));
                }
            };
        }"""
    )
    page.evaluate(scripts["sniff_hook"])
    page.evaluate(
        """() => {
            fetch('/i/api/graphql/testOp/TweetResultByRestId');
            fetch('/i/api/graphql/testOp/NoVideo');
            var xhr = new XMLHttpRequest();
            xhr.open('GET', '/i/api/graphql/testOp/TweetResultByRestId?via=xhr');
            xhr.send();
        }"""
    )
    page.wait_for_function("() => (window.__sniffMsgs || []).length >= 2", timeout=15_000)
    # 稍等确认 NoVideo 请求不会误上报
    time.sleep(0.3)
    msgs = page.evaluate("() => window.__sniffMsgs")
    check(len(msgs) == 2, "场景6 hookJs 仅上报含 video_info 的 fetch + XHR 两条 GraphQL 响应", str(len(msgs)))
    check(all(m.get("type") == "payload" and "video_info" in m.get("text", "") for m in msgs),
          "场景6 上报消息格式为 {type:'payload', text:...} 且含 video_info", str([m.get("type") for m in msgs]))

    page.evaluate(scripts["sniff_scroll"])
    running_state = page.evaluate("() => ({state: window.__vsScrollState, active: !!window.__vsScroll})")
    check(running_state["state"] == "running" and running_state["active"] is True,
          "场景6 scrollJs 启动后状态为 running 且定时器已挂起", str(running_state))

    page.evaluate(scripts["sniff_stop_scroll"])
    stopped_state = page.evaluate("() => ({state: window.__vsScrollState, active: !!window.__vsScroll})")
    check(stopped_state["state"] == "stopped" and stopped_state["active"] is False,
          "场景6 stopScrollJs 执行后状态为 stopped 且定时器已清理", str(stopped_state))


def scenario_7(page, cdn, ts: bytes, scripts):
    """credsByOrigin 缓存命中（已锁定 include）后，后续分片遇连接重置不得回退发 omit 请求。"""
    print("\n[场景 7] credsByOrigin 锁定 include 后断连不回退 omit")
    cdn.s7_seg1_hits = 0
    cdn.s7_omit_requests.clear()
    page.context.add_cookies([{"name": "vs_auth", "value": "1", "url": cdn.origin}])
    try:
        page.goto(cdn.page_origin + "/page/7", wait_until="load")
        page.evaluate(BRIDGE_JS)
        page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s7/index.m3u8"]))
        wait_settled(page, timeout=90_000)

        err = page.evaluate("() => window.__vs.errors")
        segs = page.evaluate("() => window.__vs.segs")
        got = bytes_from_state(page)

        check(err is None, "场景7 断连重试后成功收口且无报错", str(err))
        check([s["seq"] for s in segs] == [0, 1, 2],
              "场景7 三片按序落盘 [0, 1, 2]", str([s["seq"] for s in segs]))
        check(got == ts, "场景7 还原字节与母本 100% 一致", f"got={len(got)} expect={len(ts)}")
        check(len(cdn.s7_omit_requests) == 0,
              "场景7 已锁定 include 后断连绝不补发无 Cookie 的 omit 回退请求",
              f"omit_requests={cdn.s7_omit_requests}")
        check(cdn.s7_seg1_hits == 2,
              "场景7 seg1 恰好命中 2 次（第 1 次断连 + 第 2 次 include 重试）",
              f"seg1_hits={cdn.s7_seg1_hits}")
    finally:
        page.context.clear_cookies()


def scenario_8(page, cdn, ts: bytes, scripts):
    """16 片（>=15）并发背压与队头阻塞重试：验证并发 <= 4、窗口背压与按序完整收口。"""
    print("\n[场景 8] 16 片并发背压与队头慢片重试收口")
    with cdn.s8_lock:
        cdn.s8_in_flight = 0
        cdn.s8_max_in_flight = 0
        cdn.s8_seg0_hits = 0
        cdn.s8_seg0_done = False
        cdn.s8_max_idx_before_seg0_done = -1

    page.goto(cdn.page_origin + "/page/8", wait_until="load")
    page.evaluate(BRIDGE_JS)
    page.evaluate(fill_pull(scripts["pull"], [f"{cdn.origin}/hls/s8/index.m3u8"]))
    wait_settled(page, timeout=120_000)

    err = page.evaluate("() => window.__vs.errors")
    segs = page.evaluate("() => window.__vs.segs")
    got = bytes_from_state(page)

    check(err is None, "场景8 16 片队头重试后无报错收口", str(err))
    check([s["seq"] for s in segs] == list(range(16)),
          "场景8 16 片严格按 seq 0..15 顺序落盘", str([s["seq"] for s in segs]))
    check(got == ts, "场景8 16 片拼接字节与母本 100% 一致", f"got={len(got)} expect={len(ts)}")
    check(cdn.s8_seg0_hits == 2,
          "场景8 队头 seg0 触发 1 次重试后成功（共请求 2 次）",
          f"seg0_hits={cdn.s8_seg0_hits}")
    check(2 <= cdn.s8_max_in_flight <= 4,
          "场景8 服务端实测并发峰值在 [2, 4] 之间（未超过 SEG_CONC=4 上限）",
          f"max_in_flight={cdn.s8_max_in_flight}")
    check(cdn.s8_max_idx_before_seg0_done <= 7,
          "场景8 队头阻塞期间受 SEG_CONC*2 背压窗口约束（未提前拉取 seg8..15）",
          f"max_idx_before_seg0_done={cdn.s8_max_idx_before_seg0_done}")


def scenario_9(page, cdn, ts: bytes, scripts):
    """共享 .hls_cache_* 断点续传：带真实 @-1:-1 后缀 + 中间跳号 existing=[0,1,4]，仅拉 seg2/3/5 且不触发 cacheReset。"""
    print("\n[场景 9] 共享 .hls_cache_* 断点续传（@-1:-1 后缀剥离 + 中间跳号 [0,1,4]，仅拉 2/3/5 片）")
    page.goto(cdn.page_origin + "/page/9", wait_until="load")
    page.evaluate(BRIDGE_JS)

    playlist_url = f"{cdn.origin}/hls/s9/index.m3u8"
    resume_cache = {
        "variant": playlist_url,
        "count": 6,
        "firstSeg": f"{cdn.origin}/hls/s9/seg0.ts@-1:-1",
        "lastSeg": f"{cdn.origin}/hls/s9/seg5.ts@-1:-1",
        "byteRange": "none",
        "existing": [0, 1, 4],
        "hasInitMap": False,
    }
    page.evaluate(fill_pull(scripts["pull"], [playlist_url], resume_cache=resume_cache))
    wait_settled(page, timeout=90_000)

    err = page.evaluate("() => window.__vs.errors")
    segs = page.evaluate("() => window.__vs.segs")
    cache_resets = page.evaluate("() => window.__vs.cacheResets")
    got = bytes_from_state(page)
    expected_missing = cdn.s9_segs[2] + cdn.s9_segs[3] + cdn.s9_segs[5]

    check(err is None, "场景9 断点续传无报错收口", str(err))
    check(len(cache_resets) == 0, "场景9 剥离 @-1:-1 后强校验通过未触发 cacheReset", str(cache_resets))
    check(
        cdn.count("/hls/s9/seg0.ts") == 0
        and cdn.count("/hls/s9/seg1.ts") == 0
        and cdn.count("/hls/s9/seg4.ts") == 0,
        "场景9 服务端未收到已缓存分片 seg0/seg1/seg4 的请求（命中计数严格为 0）",
        f"hits={[cdn.count(f'/hls/s9/seg{i}.ts') for i in range(6)]}",
    )
    check(
        cdn.count("/hls/s9/seg2.ts") == 1
        and cdn.count("/hls/s9/seg3.ts") == 1
        and cdn.count("/hls/s9/seg5.ts") == 1,
        "场景9 服务端仅收到缺失分片 seg2/seg3/seg5 各 1 次请求",
        f"hits={[cdn.count(f'/hls/s9/seg{i}.ts') for i in range(6)]}",
    )
    check([s["seq"] for s in segs] == [2, 3, 5],
          "场景9 回传的 seq 精确为 [2, 3, 5]", str([s["seq"] for s in segs]))
    check([s["index"] for s in segs] == [2, 3, 5],
          "场景9 回传的原始 origIdx 精确为 [2, 3, 5]", str([s["index"] for s in segs]))
    check(got == expected_missing,
          "场景9 缺失分片还原字节与母本 seg2/3/5 100% 一致",
          f"got={len(got)} expect={len(expected_missing)}")


def scenario_10(page, cdn, ts: bytes, scripts):
    """多候选 m3u8 回退延迟 cacheReset：前一个候选失败不误清缓存；确认可拉流且首尾不匹配时才触发 1 次 vsCacheReset。"""
    print("\n[场景 10] 多候选 m3u8 延迟 vsCacheReset（坏候选回退 + 确认可拉流后才清缓存）")
    # 10a: 候选 1 首尾不匹配且 key 404，候选 2 匹配 RESUME -> 绝不触发 cacheReset
    page.goto(cdn.page_origin + "/page/10a", wait_until="load")
    page.evaluate(BRIDGE_JS)
    resume_match = {
        "variant": f"{cdn.origin}/hls/s10/good_match.m3u8",
        "count": 6,
        "firstSeg": f"{cdn.origin}/hls/s10/seg0.ts@-1:-1",
        "lastSeg": f"{cdn.origin}/hls/s10/seg5.ts@-1:-1",
        "byteRange": "none",
        "existing": [0, 1, 4],
        "hasInitMap": False,
    }
    page.evaluate(fill_pull(
        scripts["pull"],
        [f"{cdn.origin}/hls/s10/broken_mismatch.m3u8", f"{cdn.origin}/hls/s10/good_match.m3u8"],
        resume_cache=resume_match,
    ))
    wait_settled(page, timeout=90_000)

    err_a = page.evaluate("() => window.__vs.errors")
    segs_a = page.evaluate("() => window.__vs.segs")
    resets_a = page.evaluate("() => window.__vs.cacheResets")
    check(err_a is None, "场景10a 坏候选回退到匹配候选无报错收口", str(err_a))
    check(len(resets_a) == 0, "场景10a 坏候选未过早触发 cacheReset", str(resets_a))
    check([s["index"] for s in segs_a] == [2, 3, 5],
          "场景10a 回退后仅补拉 [2, 3, 5]", str([s["index"] for s in segs_a]))

    # 10b: 候选 1 坏，候选 2 也可拉流但首尾不匹配 -> 确认可拉流后恰好触发 1 次 vsCacheReset 并全量拉取 0..5
    page.goto(cdn.page_origin + "/page/10b", wait_until="load")
    page.evaluate(BRIDGE_JS)
    resume_mismatch = {
        "variant": f"{cdn.origin}/hls/s10/good_match.m3u8",
        "count": 6,
        "firstSeg": f"{cdn.origin}/hls/s10/old0.ts@-1:-1",
        "lastSeg": f"{cdn.origin}/hls/s10/old5.ts@-1:-1",
        "byteRange": "none",
        "existing": [0, 1, 4],
        "hasInitMap": False,
    }
    page.evaluate(fill_pull(
        scripts["pull"],
        [f"{cdn.origin}/hls/s10/broken_mismatch.m3u8", f"{cdn.origin}/hls/s10/good_match.m3u8"],
        resume_cache=resume_mismatch,
    ))
    wait_settled(page, timeout=90_000)

    err_b = page.evaluate("() => window.__vs.errors")
    segs_b = page.evaluate("() => window.__vs.segs")
    resets_b = page.evaluate("() => window.__vs.cacheResets")
    check(err_b is None, "场景10b 首尾不匹配回退全量拉取无报错收口", str(err_b))
    check(len(resets_b) == 1 and "首尾分片地址不一致" in resets_b[0],
          "场景10b 确认可拉流后恰好触发 1 次 cacheReset（原因为首尾分片地址不一致）",
          str(resets_b))
    check([s["index"] for s in segs_b] == [0, 1, 2, 3, 4, 5],
          "场景10b 触发 cacheReset 后全量拉取 0..5", str([s["index"] for s in segs_b]))


# --------------------------------------------------------------------------- 路由

PAGE_HTML = """<!doctype html>
<html><head><meta charset="utf-8"><title>VidSave E2E {tag}</title></head>
<body><div id="app">page {tag}</div></body></html>
"""

PAGE5_HTML = """<!doctype html>
<html><head><meta charset="utf-8"><title>VidSave E2E gate</title></head>
<body>
  <div id="gate" style="position:fixed;inset:0;background:#000;color:#fff;z-index:99">
    <button id="ok">确认继续，进入本站</button>
  </div>
  <video id="v" src="__SEG__" muted preload="none"></video>
  <script>
    document.getElementById('ok').addEventListener('click', function(){
      document.getElementById('gate').style.display = 'none';
      window.__gatePassed = true;
      // 播放器要的是一份「没有 .m3u8 后缀」的播放列表
      fetch('/api/playlist', {credentials: 'include'}).then(function(r){ return r.text(); });
    });
  </script>
</body></html>
"""


class Cdn(BaseMock):
    def __init__(self):
        super().__init__("cdn")
        self.page_origin = ""
        self.ts = b""
        self.s1_low = b""
        self.s1_high = b""
        self.s2_init = b""
        self.s2_plain = b""
        self.s2_key = bytes(range(16))
        self.s2_iv = bytes.fromhex("0123456789abcdef0123456789abcdef")
        self.s2_segs: list[bytes] = []
        self.s3_segs: list[bytes] = []
        self.s3_round = 0
        self.s4a_round = 0
        self.s7_segs: list[bytes] = []
        self.s7_lock = threading.Lock()
        self.s7_seg1_hits = 0
        self.s7_omit_requests: list[str] = []
        self.s8_segs: list[bytes] = []
        self.s8_lock = threading.Lock()
        self.s8_in_flight = 0
        self.s8_max_in_flight = 0
        self.s8_seg0_hits = 0
        self.s8_seg0_done = False
        self.s8_max_idx_before_seg0_done = -1
        self.s9_segs: list[bytes] = []

    def key_iv_hex(self) -> str:
        return self.s2_iv.hex()

    # -- 响应封装 ---------------------------------------------------------
    def cors_headers(self, handler):
        origin = handler.headers.get("Origin")
        self.origins_seen.append(origin)
        return {
            "Access-Control-Allow-Origin": origin or "",
            "Access-Control-Allow-Credentials": "true",
            "Vary": "Origin",
        }

    def serve_media(self, handler, path, body, ctype="video/mp2t"):
        """CDN 行为：没有页面 Origin 一律 401 not authorized。"""
        origin = handler.headers.get("Origin")
        if not origin:
            self.origins_seen.append(None)
            send(handler, 401, "not authorized")
            return
        send(handler, 200, body, ctype, self.cors_headers(handler))

    def router(self, handler, url):
        path = url.path
        self.bump(path)

        # ---------- 场景 1：主列表（带 BOM）+ 两个码率
        if path == "/hls/s1/master.m3u8":
            body = (
                "\ufeff#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n"
                "low/index.m3u8\n"
                "#EXT-X-STREAM-INF:BANDWIDTH=2176000,RESOLUTION=1280x720\n"
                "high/index.m3u8\n"
            )
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s1/low/index.m3u8":
            body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s1/low/seg0.ts":
            self.serve_media(handler, path, self.s1_low)
            return
        if path == "/hls/s1/high/index.m3u8":
            body = (
                "\ufeff#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-TARGETDURATION:3\n"
                "#EXT-X-MEDIA-SEQUENCE:0\n"
                "#EXTINF:3.0,\nseg0.ts\n"
                "#EXTINF:2.0,\nseg1.ts\n"
                "#EXT-X-ENDLIST\n"
            )
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s1/high/seg0.ts":
            self.serve_media(handler, path, self.s1_high[: len(self.s1_high) // 2])
            return
        if path == "/hls/s1/high/seg1.ts":
            self.serve_media(handler, path, self.s1_high[len(self.s1_high) // 2:])
            return

        # ---------- 场景 2：METHOD=NONE + AES-128 + EXT-X-MAP
        if path == "/hls/s2/index.m3u8":
            body = (
                "#EXTM3U\n"
                "#EXT-X-VERSION:6\n"
                "#EXT-X-TARGETDURATION:4\n"
                "#EXT-X-MEDIA-SEQUENCE:0\n"
                "#EXT-X-KEY:METHOD=NONE\n"
                '#EXT-X-MAP:URI="init.mp4"\n'
                '#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x' + self.key_iv_hex() + "\n"
                "#EXTINF:4.0,\nseg0.ts\n"
                "#EXTINF:4.0,\nseg1.ts\n"
                "#EXT-X-ENDLIST\n"
            )
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s2/key.bin":
            self.serve_media(handler, path, self.s2_key, "application/octet-stream")
            return
        if path == "/hls/s2/init.mp4":
            self.serve_media(handler, path, self.s2_init, "video/mp4")
            return
        if path == "/hls/s2/seg0.ts":
            self.serve_media(handler, path, aae(self.s2_key, self.s2_iv, self.s2_segs[0]))
            return
        if path == "/hls/s2/seg1.ts":
            self.serve_media(handler, path, aae(self.s2_key, self.s2_iv, self.s2_segs[1]))
            return

        # ---------- 场景 3：无 ENDLIST 的滑动窗口
        if path == "/hls/s3/index.m3u8":
            self.s3_round += 1
            r = self.s3_round
            if r <= 1:
                seq, n, end = 0, 2, False
            elif r == 2:
                seq, n, end = 1, 3, False
            else:
                seq, n, end = 3, 2, True
            lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:4",
                     f"#EXT-X-MEDIA-SEQUENCE:{seq}"]
            for i in range(n):
                lines.append("#EXTINF:4.0,")
                lines.append(f"seg{seq + i}.ts")
            if end:
                lines.append("#EXT-X-ENDLIST")
            self.serve_media(handler, path, "\n".join(lines) + "\n", "application/vnd.apple.mpegurl")
            return
        if path.startswith("/hls/s3/seg") and path.endswith(".ts"):
            idx = int(re.search(r"seg(\d+)\.ts", path).group(1))
            if idx < len(self.s3_segs):
                self.serve_media(handler, path, self.s3_segs[idx])
            else:
                send(handler, 404, "no such seg")
            return

        # ---------- 场景 4a：第二轮序号直接跳到 10
        if path == "/hls/s4a/index.m3u8":
            self.s4a_round += 1
            if self.s4a_round <= 1:
                lines = ["#EXTM3U", "#EXT-X-TARGETDURATION:4", "#EXT-X-MEDIA-SEQUENCE:0",
                         "#EXTINF:4.0,", "seg0.ts", "#EXTINF:4.0,", "seg1.ts"]
            else:
                lines = ["#EXTM3U", "#EXT-X-TARGETDURATION:4", "#EXT-X-MEDIA-SEQUENCE:10",
                         "#EXTINF:4.0,", "seg10.ts", "#EXTINF:4.0,", "seg11.ts", "#EXT-X-ENDLIST"]
            self.serve_media(handler, path, "\n".join(lines) + "\n", "application/vnd.apple.mpegurl")
            return
        if path.startswith("/hls/s4a/seg") and path.endswith(".ts"):
            self.serve_media(handler, path, self.s3_segs[0])
            return

        # ---------- 场景 4b：永远 401（带 CORS 头，页面才读得到状态码）
        if path == "/hls/s4b/index.m3u8":
            self.origins_seen.append(handler.headers.get("Origin"))
            send(handler, 401, "not authorized", "text/plain", self.cors_headers(handler))
            return

        # ---------- 场景 4c：200 但返回 HTML 拦截页
        if path == "/hls/s4c/index.m3u8":
            send(handler, 200, "<html><body>Just a moment... Cloudflare</body></html>",
                 "text/html", self.cors_headers(handler))
            return

        # ---------- 场景 4d：HLS VOD（含 ENDLIST）中间分片 404 断号
        if path == "/hls/s4d/index.m3u8":
            body = (
                "#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-TARGETDURATION:4\n"
                "#EXT-X-MEDIA-SEQUENCE:0\n"
                "#EXTINF:4.0,\nseg0.ts\n"
                "#EXTINF:4.0,\nseg1.ts\n"
                "#EXTINF:4.0,\nseg2.ts\n"
                "#EXT-X-ENDLIST\n"
            )
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s4d/seg0.ts":
            self.serve_media(handler, path, self.s3_segs[0])
            return
        if path == "/hls/s4d/seg1.ts":
            send(handler, 404, "missing segment", "text/plain", self.cors_headers(handler))
            return
        if path == "/hls/s4d/seg2.ts":
            self.serve_media(handler, path, self.s3_segs[2])
            return

        # ---------- 场景 5：probeJs 用的播放列表
        if path == "/hls/s5/index.m3u8":
            self.serve_media(handler, path, "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n",
                             "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s5/seg0.ts":
            self.serve_media(handler, path, self.ts[:1880])
            return

        # ---------- 场景 7：credsByOrigin 锁定 include 后遇连接重置不回退 omit
        if path.startswith("/hls/s7/"):
            cookie = handler.headers.get("Cookie") or ""
            if "vs_auth=1" not in cookie:
                with self.s7_lock:
                    self.s7_omit_requests.append(path)
            if path == "/hls/s7/index.m3u8":
                body = (
                    "#EXTM3U\n"
                    "#EXT-X-VERSION:3\n"
                    "#EXT-X-TARGETDURATION:4\n"
                    "#EXT-X-MEDIA-SEQUENCE:0\n"
                    "#EXTINF:4.0,\nseg0.ts\n"
                    "#EXTINF:4.0,\nseg1.ts\n"
                    "#EXTINF:4.0,\nseg2.ts\n"
                    "#EXT-X-ENDLIST\n"
                )
                self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
                return
            if path == "/hls/s7/seg0.ts":
                self.serve_media(handler, path, self.s7_segs[0])
                return
            if path == "/hls/s7/seg1.ts":
                with self.s7_lock:
                    self.s7_seg1_hits += 1
                    hit = self.s7_seg1_hits
                if hit == 1:
                    # 模拟非超时网络断连/重置（不回任何字节直接断 TCP）
                    handler.close_connection = True
                    try:
                        handler.connection.close()
                    except Exception:
                        pass
                    return
                self.serve_media(handler, path, self.s7_segs[1])
                return
            if path == "/hls/s7/seg2.ts":
                self.serve_media(handler, path, self.s7_segs[2])
                return

        # ---------- 场景 8：16 片并发背压与队头阻塞重试
        if path == "/hls/s8/index.m3u8":
            lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:4", "#EXT-X-MEDIA-SEQUENCE:0"]
            for i in range(len(self.s8_segs)):
                lines.append("#EXTINF:2.0,")
                lines.append(f"seg{i}.ts")
            lines.append("#EXT-X-ENDLIST")
            self.serve_media(handler, path, "\n".join(lines) + "\n", "application/vnd.apple.mpegurl")
            return
        if path.startswith("/hls/s8/seg") and path.endswith(".ts"):
            m = re.search(r"seg(\d+)\.ts", path)
            idx = int(m.group(1)) if m else -1
            if 0 <= idx < len(self.s8_segs):
                with self.s8_lock:
                    self.s8_in_flight += 1
                    if self.s8_in_flight > self.s8_max_in_flight:
                        self.s8_max_in_flight = self.s8_in_flight
                    if not self.s8_seg0_done and idx > self.s8_max_idx_before_seg0_done:
                        self.s8_max_idx_before_seg0_done = idx
                    if idx == 0:
                        self.s8_seg0_hits += 1
                        seg0_hit = self.s8_seg0_hits
                    else:
                        seg0_hit = 0
                try:
                    if idx == 0 and seg0_hit == 1:
                        time.sleep(0.25)
                        send(handler, 504, "gateway timeout", "text/plain", self.cors_headers(handler))
                        return
                    if idx == 0:
                        time.sleep(0.55)
                        with self.s8_lock:
                            self.s8_seg0_done = True
                        self.serve_media(handler, path, self.s8_segs[0])
                        return
                    time.sleep(0.15)
                    self.serve_media(handler, path, self.s8_segs[idx])
                    return
                finally:
                    with self.s8_lock:
                        self.s8_in_flight -= 1
            send(handler, 404, "no such seg")
            return

        # ---------- 场景 9：共享 .hls_cache_* 断点续传（6 片，模拟已缓存 0/1/4 且带 @-1:-1）
        if path == "/hls/s9/index.m3u8":
            lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:4", "#EXT-X-MEDIA-SEQUENCE:0"]
            for i in range(len(self.s9_segs)):
                lines.append("#EXTINF:3.0,")
                lines.append(f"seg{i}.ts")
            lines.append("#EXT-X-ENDLIST")
            self.serve_media(handler, path, "\n".join(lines) + "\n", "application/vnd.apple.mpegurl")
            return
        if path.startswith("/hls/s9/seg") and path.endswith(".ts"):
            m = re.search(r"seg(\d+)\.ts", path)
            idx = int(m.group(1)) if m else -1
            if 0 <= idx < len(self.s9_segs):
                self.serve_media(handler, path, self.s9_segs[idx])
            else:
                send(handler, 404, "no such seg")
            return

        # ---------- 场景 10：多候选 m3u8 延迟 vsCacheReset
        if path == "/hls/s10/broken_mismatch.m3u8":
            body = (
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n"
                '#EXT-X-KEY:METHOD=AES-128,URI="missing.key"\n'
                "#EXTINF:3.0,\nbad0.ts\n#EXTINF:3.0,\nbad1.ts\n#EXT-X-ENDLIST\n"
            )
            self.serve_media(handler, path, body, "application/vnd.apple.mpegurl")
            return
        if path == "/hls/s10/missing.key":
            send(handler, 404, "missing key", "text/plain", self.cors_headers(handler))
            return
        if path == "/hls/s10/good_match.m3u8":
            lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:4", "#EXT-X-MEDIA-SEQUENCE:0"]
            for i in range(len(self.s9_segs)):
                lines.append("#EXTINF:3.0,")
                lines.append(f"seg{i}.ts")
            lines.append("#EXT-X-ENDLIST")
            self.serve_media(handler, path, "\n".join(lines) + "\n", "application/vnd.apple.mpegurl")
            return
        if path.startswith("/hls/s10/seg") and path.endswith(".ts"):
            m = re.search(r"seg(\d+)\.ts", path)
            idx = int(m.group(1)) if m else -1
            if 0 <= idx < len(self.s9_segs):
                self.serve_media(handler, path, self.s9_segs[idx])
            else:
                send(handler, 404, "no such seg")
            return

        send(handler, 404, "not found")


def aae(key, iv, data):
    return aes128_encrypt(key, iv, data)


class Pages(BaseMock):
    """页面站：前置遮罩页面 + 同源接口。"""

    def __init__(self):
        super().__init__("pages")
        self.cdn: Cdn | None = None

    def router(self, handler, url):
        path = url.path
        self.bump(path)

        if path.startswith("/page/5"):
            body = PAGE5_HTML.replace("__SEG__", self.cdn.origin + "/hls/s5/seg0.ts") if self.cdn else PAGE5_HTML
            send(handler, 200, body, "text/html; charset=utf-8")
            return
        if path.startswith("/page/"):
            tag = path.rsplit("/", 1)[-1]
            send(handler, 200, PAGE_HTML.format(tag=tag), "text/html; charset=utf-8")
            return
        if path == "/api/playlist":
            # 故意没有 .m3u8 后缀，content-type 也只是 text/plain
            send(handler, 200, "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n",
                 "text/plain; charset=utf-8")
            return
        if path == "/i/api/graphql/testOp/TweetResultByRestId":
            send(
                handler,
                200,
                '{"data":{"video_info":{"variants":[{"bitrate":2176000,"url":"https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/demo.mp4"}]}}}',
                "application/json; charset=utf-8",
            )
            return
        if path == "/i/api/graphql/testOp/NoVideo":
            send(handler, 200, '{"data":{"text":"no video here"}}', "application/json; charset=utf-8")
            return
        send(handler, 404, "not found")


# --------------------------------------------------------------------------- main

def main() -> int:
    print("=" * 72)
    print("VidSave L2 · 真实 Chromium + 双端口跨域 Mock HLS 端到端验证")
    print("=" * 72)

    scripts = load_scripts()
    print(f"已从 Kotlin 源码抽出真实 JS：pullJs {len(scripts['pull'])} 字符 / "
          f"GATE_JS {len(scripts['gate'])} / HOOK_JS {len(scripts['hook'])} / "
          f"SCAN_JS {len(scripts['scan'])} / probeJs {len(scripts['probe'])} / "
          f"SniffActivity(hookJs {len(scripts['sniff_hook'])}, scrollJs {len(scripts['sniff_scroll'])}, "
          f"stopScrollJs {len(scripts['sniff_stop_scroll'])})")

    print("正在用 av 现编真实 MPEG-TS 母本…")
    ts = make_ts(seconds=5, fps=25, width=320, height=240)
    parts = split_ts(ts, 2)
    print(f"母本 {len(ts) / 1024:.1f} KB，2 个分片")

    cdn = Cdn()
    pages = Pages()
    cdn.start()
    pages.start()
    pages.cdn = cdn

    cdn.ts = ts
    # 场景 1：low 码率给一份「明显不对」的字节；high 是真实母本
    cdn.s1_low = bytes(188 * 40)
    cdn.s1_high = ts
    # 场景 2：init + 两段明文（真加密下发）
    s2_parts = split_ts(ts, 3)
    cdn.s2_init = s2_parts[0]
    cdn.s2_segs = [s2_parts[1], s2_parts[2]]
    cdn.s2_plain = s2_parts[1] + s2_parts[2]
    # 场景 3：5 片
    cdn.s3_segs = split_ts(ts, 5)
    # 场景 7：3 片
    cdn.s7_segs = split_ts(ts, 3)
    # 场景 8：16 片（>=15 片并发背压与队头重试）
    cdn.s8_segs = split_ts(ts, 16)
    # 场景 9：6 片共享缓存断点续传
    cdn.s9_segs = split_ts(ts, 6)

    cdn.page_origin = pages.origin

    print(f"页面站 {pages.origin} / CDN {cdn.origin}（无 Origin 一律 401）")

    # 先用非浏览器身份敲一下 CDN：必须 401，证明「它只认页面来的请求」这条前提成立
    import urllib.error
    import urllib.request

    try:
        urllib.request.urlopen(cdn.origin + "/hls/s1/master.m3u8", timeout=5)
        check(False, "CDN 对外部请求必须 401", "竟然 200 了")
    except urllib.error.HTTPError as e:
        check(e.code == 401, "CDN 对外部请求返回 401 not authorized", str(e.code))
    except Exception as e:  # noqa: BLE001
        check(False, "CDN 对外部请求必须 401", repr(e))

    from playwright.sync_api import sync_playwright

    ok = True
    with sync_playwright() as p:
        browser = None
        last_err = None
        for kwargs in ({"channel": "chrome"}, {"channel": "msedge"}, {}):
            try:
                browser = p.chromium.launch(headless=True, args=["--no-sandbox"], **kwargs)
                print(f"Chromium 启动方式：{kwargs or '内置'}")
                break
            except Exception as e:  # noqa: BLE001
                last_err = e
        if browser is None:
            print(f"无法启动浏览器：{last_err}")
            return 2

        ctx = browser.new_context()
        page = ctx.new_page()

        try:
            scenario_1(page, cdn, ts, parts, scripts)
            page.close()

            page = ctx.new_page()
            scenario_2(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_3(page, cdn, ts, scripts)
            page.close()

            page = ctx.new_page()
            scenario_4a(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_4b(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_4c(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_4d(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_5(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_6(page, cdn, scripts)
            page.close()

            page = ctx.new_page()
            scenario_7(page, cdn, ts, scripts)
            page.close()

            page = ctx.new_page()
            scenario_8(page, cdn, ts, scripts)
            page.close()

            page = ctx.new_page()
            scenario_9(page, cdn, ts, scripts)
            page.close()

            page = ctx.new_page()
            scenario_10(page, cdn, ts, scripts)
            page.close()
        finally:
            ctx.close()
            browser.close()

    pages.stop()
    cdn.stop()

    print("\n" + "=" * 72)
    print(f"通过 {len(PASSED)} 项，失败 {len(FAILED)} 项")
    if FAILED:
        for f in FAILED:
            print(f"  · {f}")
        print("L2 结果：FAIL")
        ok = False
    else:
        print("L2 结果：PASS")
    print("=" * 72)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
