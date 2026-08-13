#!/usr/bin/env python3
"""SVG → 原生 Canvas 绘制代码转换器（Clawd 像素螃蟹专用）

提取所有 <rect>，处理 fill 继承（父 <g fill=...> 继承给子 rect），
翻译成 Android Canvas 的 drawRect 调用。
"""
import re, os, glob

SVG_DIR = "assets/svg"
OUT_JAVA = "src/com/clawd/canvaspet/SpriteStates.java"

def attr(tag, name):
    m = re.search(name + r'="([^"]*)"', tag)
    return m.group(1) if m else None

def parse_rects(svg_text):
    """解析 rect，处理 <g> 嵌套的 fill 继承"""
    rects = []
    # 用栈追踪 fill 继承
    # 简化：先找所有 <g ...> 和 <rect .../>，逐行处理
    fill_stack = []
    for line in svg_text.split('\n'):
        line = line.strip()
        # <g ...> 开标签
        if line.startswith('<g'):
            f = attr(line, 'fill')
            if f and f != 'none':
                fill_stack.append(f)
            else:
                fill_stack.append(fill_stack[-1] if fill_stack else None)
            continue
        # </g> 闭合
        if line.startswith('</g'):
            if fill_stack:
                fill_stack.pop()
            continue
        # <rect ...>
        if '<rect' in line:
            x = attr(line, 'x'); y = attr(line, 'y')
            w = attr(line, 'width'); h = attr(line, 'height')
            fill = attr(line, 'fill')
            op = attr(line, 'opacity')
            if None in (x, y, w, h):
                continue
            # fill 继承
            if not fill or fill == 'none':
                fill = fill_stack[-1] if fill_stack else '#000000'
            # 只接受 #hex 颜色（stroke/circle/其他形状跳过）
            if not fill or not re.match(r'^#[0-9a-fA-F]{3,8}$', fill):
                continue
            fill = fill.upper()
            # 3 位缩写展开成 6 位（统一格式）
            core = fill.lstrip('#')
            if len(core) == 3:
                fill = '#' + core[0]*2 + core[1]*2 + core[2]*2
            rects.append({
                'x': float(x), 'y': float(y), 'w': float(w), 'h': float(h),
                'color': fill,
                'opacity': float(op) if op else None,
            })
    return rects

def parse_viewbox(svg_text):
    m = re.search(r'viewBox="([-\d.]+)\s+([-\d.]+)\s+([\d.]+)\s+([\d.]+)', svg_text)
    if m:
        return tuple(map(float, m.groups()))
    return (-15, -25, 45, 45)

def main():
    files = sorted(glob.glob(os.path.join(SVG_DIR, "*.svg")))
    states = {}
    all_colors = set()
    for f in files:
        name = os.path.basename(f)[:-4]
        txt = open(f).read()
        rects = parse_rects(txt)
        vb = parse_viewbox(txt)
        states[name] = {"viewBox": vb, "rects": rects}
        for r in rects:
            all_colors.add((r['color'], r['opacity']))
        n = len(rects)
        if n == 0:
            print(f"⚠️  {name}: 0 rects (可能被 <path>/<circle> 等非 rect 形状构成)")
        else:
            print(f"✅ {name}: {n} rects")

    # 分配颜色 → Paint 索引
    color_list = sorted(all_colors, key=lambda c: (c[0] or '', c[1] or 0))
    color_idx = {c: i for i, c in enumerate(color_list)}

    lines = _gen_java(states, color_idx)
    os.makedirs(os.path.dirname(OUT_JAVA), exist_ok=True)
    open(OUT_JAVA, "w").write(lines)
    print(f"\n✅ 生成 {OUT_JAVA}（{len(states)} 状态，{len(color_list)} 种颜色）")

def _gen_java(states, color_idx):
    L = []
    L.append("package com.clawd.canvaspet;")
    L.append("")
    L.append("import android.graphics.Canvas;")
    L.append("import android.graphics.Paint;")
    L.append("")
    L.append("/**")
    L.append(" * 自动生成：Clawd SVG → Canvas 绘制（svg2canvas.py 转换）")
    L.append(" */")
    L.append("public class SpriteStates {")
    L.append("    private final Paint[] paints = new Paint[" + str(len(color_idx)) + "];")
    L.append("")
    L.append("    public SpriteStates() {")
    for (color, op), idx in color_idx.items():
        c = color.lstrip('#')
        # 3 位缩写展开成 6 位（#000 → #000000）
        if len(c) == 3:
            c = c[0]*2 + c[1]*2 + c[2]*2
        r = int(c[0:2], 16); g = int(c[2:4], 16); b = int(c[4:6], 16)
        a = int(round(op * 255)) if op else 255
        argb = f"0x{a:02X}{r:02X}{g:02X}{b:02X}"
        L.append(f"        paints[{idx}] = new Paint();")
        L.append(f"        paints[{idx}].setColor({argb});")
        L.append(f"        paints[{idx}].setStyle(Paint.Style.FILL);")
        L.append(f"        paints[{idx}].setAntiAlias(false);")
    L.append("    }")
    L.append("")

    for name in sorted(states.keys()):
        st = states[name]
        vb = st['viewBox']
        rects = st['rects']
        if not rects:
            continue
        method = 'draw_' + name.replace('-', '_')
        L.append(f"    public void {method}(Canvas c, float s, float ox, float oy) {{")
        for r in rects:
            idx = color_idx[(r['color'], r['opacity'])]
            x = r['x'] - vb[0]
            y = r['y'] - vb[1]
            # 所有浮点字面量都带 f 后缀，避免 double/float 混合运算报错
            xf = f"{x}f" if isinstance(x, float) or '.' in str(x) else f"{x}.0f"
            yf = f"{y}f" if isinstance(y, float) or '.' in str(y) else f"{y}.0f"
            wf = f"{r['w']}f"
            hf = f"{r['h']}f"
            L.append(f"        c.drawRect(ox + {xf} * s, oy + {yf} * s, "
                     f"ox + ({xf} + {wf}) * s, oy + ({yf} + {hf}) * s, paints[{idx}]);")
        L.append("    }")
        L.append("")
    L.append("")
    L.append("    /** 返回某状态名的 viewBox 尺寸 [minX, minY, width, height]，供外部按正确比例缩放 */")
    L.append("    public static float[] viewBoxFor(String stateName) {")
    L.append("        switch (stateName) {")
    for name in sorted(states.keys()):
        vb = states[name]['viewBox']
        L.append(f"            case \"{name}\": return new float[]{{{vb[0]}f, {vb[1]}f, {vb[2]}f, {vb[3]}f}};")
    L.append("            default: return new float[]{-15f, -25f, 45f, 45f};")
    L.append("        }")
    L.append("    }")
    L.append("}")
    return "\n".join(L)

if __name__ == "__main__":
    main()
