# -*- coding: utf-8 -*-
"""生成 README 用的数据通路示意图（纯 PIL 绘制，不依赖 graphviz）。"""
from PIL import Image, ImageDraw, ImageFont
import math

W, H = 1440, 742
BG = (14, 17, 22)
CARD = (23, 27, 33)
SUB = (30, 36, 44)
BORDER = (46, 54, 64)
TEXT = (232, 237, 243)
MUTED = (140, 150, 163)
GREEN = (58, 204, 128)
GREEN_DIM = (32, 96, 66)
MONO = (170, 200, 180)

F = "C:/Windows/Fonts/msyh.ttc"
FB = "C:/Windows/Fonts/msyhbd.ttc"
FM = "C:/Windows/Fonts/consola.ttf"

def f(size, bold=False):
    return ImageFont.truetype(FB if bold else F, size)

def m(size):
    return ImageFont.truetype(FM, size)

img = Image.new("RGB", (W, H), BG)
d = ImageDraw.Draw(img)

def rrect(box, r, fill, outline=None, width=1):
    d.rounded_rectangle(box, radius=r, fill=fill, outline=outline, width=width)

def text(x, y, s, font, color=TEXT, anchor="la"):
    d.text((x, y), s, font=font, fill=color, anchor=anchor)

def arrow(p1, p2, color, double=False, width=2):
    d.line([p1, p2], fill=color, width=width)
    for a, b in ([(p1, p2)] + ([(p2, p1)] if double else [])):
        ang = math.atan2(b[1] - a[1], b[0] - a[0])
        L, s = 11, 5.5
        tip = b
        left = (tip[0] - L * math.cos(ang) + s * math.sin(ang),
                tip[1] - L * math.sin(ang) - s * math.cos(ang))
        right = (tip[0] - L * math.cos(ang) - s * math.sin(ang),
                 tip[1] - L * math.sin(ang) + s * math.cos(ang))
        d.polygon([tip, left, right], fill=color)

def label(cx, cy, s, color=MUTED, size=13, mono=False):
    ascii_only = all(ord(c) < 128 for c in s)
    font = m(size) if (mono and ascii_only) else f(size, not ascii_only)
    b = d.textbbox((0, 0), s, font=font)
    w, h = b[2] - b[0], b[3] - b[1]
    pad = 6
    box = [cx - w / 2 - pad, cy - h / 2 - pad - 1, cx + w / 2 + pad, cy + h / 2 + pad - 1]
    rrect(box, 7, BG)
    d.text((cx, cy + 1), s, font=font, fill=color, anchor="mm")

# ---------------- 标题 ----------------
text(48, 40, "MoreLife 数据通路", f(30, True))
text(48, 84, "控制走 PXC（手机与仪表之间），画面和声音走本机回环的 CarLife 通道（发送端 App 与本机之间）",
     f(15), MUTED)
d.line([48, 118, 48 + 64, 118], fill=GREEN, width=3)

# ---------------- 三列 ----------------
LEFT = (48, 145, 378, 664)
MID = (508, 145, 892, 664)
RIGHT = (1108, 145, 1408, 664)

for box in (LEFT, MID, RIGHT):
    rrect(box, 18, CARD, BORDER, 1)

text(72, 168, "手机 · Xiaomi 14", f(17, True))
text(354, 172, "Android 15", f(12), MUTED, "ra")

text(532, 168, "MoreLife · 前台服务", f(17, True))
text(868, 172, "Arm64", f(12), MUTED, "ra")

text(1132, 168, "春风仪表 · MotoPlay", f(17, True))
text(1384, 172, "1024×515", f(12), MUTED, "ra")

def sub(box, title, hint, accent=False):
    x1, y1, x2, y2 = box
    rrect(box, 12, SUB, GREEN_DIM if accent else BORDER, 1)
    d.rounded_rectangle([x1, y1 + 10, x1 + 3, y1 + 26], radius=2,
                        fill=GREEN if accent else (70, 80, 92))
    text(x1 + 16, y1 + 12, title, f(15, True), TEXT)
    text(x1 + 16, y1 + 40, hint, f(12), MUTED)

# 左列
sub((68, 208, 358, 300), "CarWith / CarLife+", "无线连接页 · 内置发送端")
sub((68, 318, 358, 428), "系统回环 127.0.0.1", "7240 命令 · 8240 视频")
text(84, 388, "9240 音频 · 9340 触控", f(12), MUTED)
sub((68, 446, 358, 528), "本机预览 · 截图 · 全屏", "合成后同时回显一份")
sub((68, 548, 358, 630), "车机热点 CFMOTO-xxxx", "WifiNetworkSpecifier 自动重连")

# 中列
sub((528, 208, 872, 300), "仪表会话 DashSession", "PXC · 监听 10920–10922 · 探测 10930", accent=True)
sub((528, 318, 872, 420), "视频中枢 VideoEngine", "解码 → GL 合成 → 直通 / 转码", accent=True)
sub((528, 438, 872, 518), "音频 AudioOut", "AAC / PCM → 扬声器或已连蓝牙")
sub((528, 536, 872, 612), "诊断 Diag", "权限 · 网络 · 端口 · 链路快照")

# 右列
sub((1128, 208, 1388, 300), "PXC 控制通道", "10920 / 10921 / 10922")
sub((1128, 318, 1388, 420), "投屏画布", "1024×515（编码 514 高）")
sub((1128, 438, 1388, 518), "无喇叭", "声音回到手机播放")
sub((1128, 536, 1388, 616), "CarWith 投屏页", "看仪表上的实时画面", accent=True)

# ---------------- 连线 ----------------
G = GREEN
arrow((378, 268), (508, 256), G)
label(443, 240, "H.264", MONO, 12, True)
label(443, 292, "8240", MONO, 11, True)

arrow((378, 372), (508, 470), G)
label(430, 400, "AAC", MONO, 12, True)
label(430, 428, "9240", MONO, 11, True)


arrow((872, 250), (1108, 250), G, double=True)
label(990, 226, "PXC 会话", MONO, 12, True)

arrow((872, 368), (1108, 368), G)
label(990, 344, "H.264 直通 / 转码", MONO, 12, True)

# 底部说明
text(48, 688, "尺寸接近（±8px）走直通，零重编码；差得多才转码，等比 FIT 到车机画布。", f(13), MUTED)
text(48, 712, "预览 Surface 的销毁 / 重建不影响解码与投送 —— 这是上一代实现“仪表正常、手机黑屏”的根因。", f(13), MUTED)

img.save("docs/architecture.png")
print("ok", img.size)
