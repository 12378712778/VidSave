#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 androidTest 用的真实 HLS 分片母本。

产出 `app/src/androidTest/assets/sample.ts`：
  * 真 MPEG-TS 容器（188 字节包）
  * H.264 画面轨（Android 的 MediaExtractor / MediaMuxer 都认，能直接重封装成 mp4）
  * 5 秒、640x360、25fps，体积远大于 validateMedia() 的 300 KB 下限
  * 时长 > 4 秒，能过 durationSeconds 那道关

跑法：python tools/make_android_test_assets.py
"""

import os

import av
import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app", "src", "androidTest", "assets", "sample.ts")

W, H, FPS, SECONDS = 640, 360, 25, 5


def build() -> bytes:
    out_path = OUT if os.path.isdir(os.path.dirname(OUT)) else os.path.join(
        os.environ.get("TEMP", "."), "sample.ts"
    )
    container = av.open(out_path, mode="w", format="mpegts")
    stream = container.add_stream("libx264", rate=FPS)
    stream.width = W
    stream.height = H
    stream.pix_fmt = "yuv420p"
    try:
        # 码率/量化都压到「画面细节不会被压没」的程度：
        # 母本要体积够大（> 300 KB），才模拟得出真实分片
        stream.options = {
            "preset": "veryfast", "profile": "main", "g": "25",
            "crf": "16", "b": "2500k", "minrate": "2500k",
            "maxrate": "2500k", "bufsize": "2500k",
        }
    except Exception:
        pass

    rng = np.random.default_rng(20261210)
    total = FPS * SECONDS
    for i in range(total):
        # 底噪 + 渐变 + 移动亮块：既有细节又有运动，压缩比不会高得离谱
        img = rng.integers(0, 90, size=(H, W, 3), dtype=np.uint8)
        img[:, :, 1] = np.clip(img[:, :, 1].astype(np.int16) + 60, 0, 255)
        x = (i * 12) % (W - 200)
        img[100:260, x:x + 200, :] = 235
        frame = av.VideoFrame.from_ndarray(img, format="rgb24")
        for pkt in stream.encode(frame):
            container.mux(pkt)
    for pkt in stream.encode():
        container.mux(pkt)
    container.close()

    with open(out_path, "rb") as f:
        data = f.read()
    return data, out_path


def main():
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    data, path = build()
    size = len(data)
    print(f"写出 {path}（{size / 1024:.1f} KB，{SECONDS} 秒 H.264/MPEG-TS）")
    assert size > 300_000, f"体积不足 300 KB：{size}"
    # 用 av 回读校验：必须是 mpegts，且有视频轨
    with av.open(path) as c:
        assert c.format.name == "mpegts", c.format.name
        streams = [(s.type, s.codec_context.name) for s in c.streams]
    print("回读校验：", streams)
    assert any(t == "video" for t, _ in streams), streams


if __name__ == "__main__":
    main()
