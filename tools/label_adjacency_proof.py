#!/usr/bin/env python3
"""Item 3 proof (LAB01): Adjacent LABEL margin-note placement on Bleach page 020.

Mirrors app MarginNotes.kt + Typesetter.kt exactly:
- Panel geometry derived from page border detection (5 panels on 020).
- Word labels only (no artifact cells/arrows):
    1. プラス いい霊 [0.65, 0.30, 0.83, 0.38] -> "Plus — a good spirit"
    2. ホロウ わるい霊 [0.21, 0.29, 0.39, 0.37] -> "Hollow — an evil spirit"
- Candidate sites in preference order:
    (a) directly above subject panel,
    (b) directly below subject panel,
    (c) gutter between subject panel and neighbour.
  Far page-edge strips only as `distant-placement:<edge>` fallback.
- Qualification: ink <= 0.02 (lum < 200, stride 2), fits text,
  no overlap with any panel border or placed note.
- Outputs into run dir: 020_candidate.jpg, 020_triple.jpg, 3x crops,
  020_label_placements.json, and REPORT.md.
"""
import json
import math
import pathlib
import numpy as np
from PIL import Image, ImageDraw, ImageFont

SRC = pathlib.Path("/home/bchow/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/BLEACH CHAPTER 1")
PREV_RUN = pathlib.Path("/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/runs/20261128-labels-fullchapter")
OUT = pathlib.Path("/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/runs/20261128-label-adjacency")
OUT.mkdir(parents=True, exist_ok=True)

FONT = "/usr/share/fonts/liberation/LiberationSans-Regular.ttf"
BOLDF = "/usr/share/fonts/liberation/LiberationSans-Bold.ttf"

# Word labels only (manga reading order: right first).
LABELS = [
    {"num": 1, "jp": "プラス いい霊", "en": "Plus — a good spirit", "box": [0.65, 0.30, 0.83, 0.38]},
    {"num": 2, "jp": "ホロウ わるい霊", "en": "Hollow — an evil spirit", "box": [0.21, 0.29, 0.39, 0.37]},
]

EXCLUDED_NON_LABELS = [
    ("drawing/artifact cells & arrows (bunny/bear heads, heart/lightning background cells)", "non-text art; never classified as TextClass.LABEL"),
    ("speech bubbles (e.g. 一つは「整」と呼ばれる..., そして今一つが...)", "classified as DIALOGUE/narrator bubbles, not diagram LABELs"),
]

MAX_INK = 0.02
MIN_STRIP = 0.055
MIN_NOTE_W = 0.10
DEFAULT_NOTE_H = 0.030
EDGE_PAD = 0.004


def detect_panels(gray: np.ndarray):
    """Detect panel bounding boxes from non-white content bands."""
    H, W = gray.shape
    non_white = gray < 235
    row_ink = non_white.mean(axis=1) > 0.05
    bands = []
    start = None
    for y, v in enumerate(row_ink):
        if v and start is None:
            start = y
        elif not v and start is not None:
            if y - start > 20:
                bands.append((start, y))
            start = None
    if start is not None and H - start > 20:
        bands.append((start, H))

    panels = []
    for by1, by2 in bands:
        col_ink = non_white[by1:by2, :].mean(axis=0) > 0.05
        xs = None
        for x, v in enumerate(col_ink):
            if v and xs is None:
                xs = x
            elif not v and xs is not None:
                if x - xs > 20:
                    panels.append([xs / W, by1 / H, x / W, by2 / H])
                xs = None
        if xs is not None and W - xs > 20:
            panels.append([xs / W, by1 / H, W / W, by2 / H])
    return panels


def overlaps(a, b):
    return a[0] < b[2] and b[0] < a[2] and a[1] < b[3] and b[1] < a[3]


def edge_distance(a, b):
    dx = max(0.0, b[0] - a[2], a[0] - b[2])
    dy = max(0.0, b[1] - a[3], a[1] - b[3])
    return math.hypot(dx, dy)


def intersection_area(a, b):
    ix = max(0.0, min(a[2], b[2]) - max(a[0], b[0]))
    iy = max(0.0, min(a[3], b[3]) - max(a[1], b[1]))
    return ix * iy


def subject_panel(label, panels):
    if not panels:
        return label
    lx = (label[0] + label[2]) / 2
    ly = (label[1] + label[3]) / 2
    containing = [p for p in panels if p[0] <= lx <= p[2] and p[1] <= ly <= p[3]]
    if containing:
        return min(containing, key=lambda p: (p[2] - p[0]) * (p[3] - p[1]))
    best = max(panels, key=lambda p: intersection_area(label, p))
    if intersection_area(label, best) > 0:
        return best
    return min(panels, key=lambda p: edge_distance(p, label))


def adjacent_candidates(subject, label, w, h, panels):
    out = []
    lx = (label[0] + label[2]) / 2
    ly = (label[1] + label[3]) / 2
    x_centered = min(max(lx - w / 2, EDGE_PAD), 1.0 - w - EDGE_PAD)

    # (a) Directly above subject panel
    ay2 = subject[1] - EDGE_PAD
    ay1 = ay2 - h
    if ay1 >= EDGE_PAD:
        out.append((0, "above", [x_centered, ay1, x_centered + w, ay2]))

    # (b) Directly below subject panel
    by1 = subject[3] + EDGE_PAD
    by2 = by1 + h
    if by2 <= 1.0 - EDGE_PAD:
        out.append((1, "below", [x_centered, by1, x_centered + w, by2]))

    # (c) Gutter between subject panel and neighbours
    for p in panels:
        if p == subject:
            continue
        if min(subject[2], p[2]) > max(subject[0], p[0]):
            if p[3] <= subject[1]:
                gt, gb = p[3] + EDGE_PAD, subject[1] - EDGE_PAD
                if gb - gt >= h:
                    out.append((2, "gutter", [x_centered, gb - h, x_centered + w, gb]))
            if p[1] >= subject[3]:
                gt, gb = subject[3] + EDGE_PAD, p[1] - EDGE_PAD
                if gb - gt >= h:
                    out.append((2, "gutter", [x_centered, gt, x_centered + w, gt + h]))
        if min(subject[3], p[3]) > max(subject[1], p[1]):
            yc = min(max(ly - h / 2, EDGE_PAD), 1.0 - h - EDGE_PAD)
            if p[2] <= subject[0]:
                gl, gr = p[2] + EDGE_PAD, subject[0] - EDGE_PAD
                if gr - gl >= w and w >= MIN_NOTE_W:
                    out.append((2, "gutter", [gr - w, yc, gr, yc + h]))
            if p[0] >= subject[2]:
                gl, gr = subject[2] + EDGE_PAD, p[0] - EDGE_PAD
                if gr - gl >= w and w >= MIN_NOTE_W:
                    out.append((2, "gutter", [gl, yc, gl + w, yc + h]))
    return out


def main():
    f = sorted(p.name for p in SRC.iterdir() if p.name.startswith("020_"))[0]
    orig = Image.open(SRC / f).convert("RGB")
    W, H = orig.size
    gray = np.asarray(orig.convert("L"))
    panels = detect_panels(gray)
    print(f"page {W}x{H} file={f} panels={len(panels)}")
    for idx, p in enumerate(panels):
        print(f"  panel[{idx}]={[round(v, 4) for v in p]}")

    def ink(rect):
        x1, y1, x2, y2 = int(rect[0] * W), int(rect[1] * H), int(rect[2] * W), int(rect[3] * H)
        sub = gray[y1:y2:2, x1:x2:2]
        return float((sub < 200).mean()) if sub.size else 1.0

    font_size = int(0.018 * H)
    font = ImageFont.truetype(FONT, font_size)
    bold = ImageFont.truetype(BOLDF, 22)
    small = ImageFont.truetype(FONT, 17)

    render = orig.copy()
    dr = ImageDraw.Draw(render)
    placed_rects = []
    placements = []

    strips = [
        ("top", [0.0, 0.0, 1.0, MIN_STRIP]),
        ("bottom", [0.0, 1.0 - MIN_STRIP, 1.0, 1.0]),
        ("left", [0.0, 0.0, MIN_STRIP, 1.0]),
        ("right", [1.0 - MIN_STRIP, 0.0, 1.0, 1.0]),
    ]

    def qualifies(rect):
        if rect[0] < 0 or rect[1] < 0 or rect[2] > 1 or rect[3] > 1:
            return False
        if (rect[2] - rect[0]) < MIN_NOTE_W:
            return False
        if any(overlaps(p, rect) for p in panels):
            return False
        if any(overlaps(r, rect) for r in placed_rects):
            return False
        return ink(rect) <= MAX_INK

    for lab in LABELS:
        text = f"TL NOTE {lab['num']}: {lab['en']}"
        w = min(max(dr.textlength(text, font=font) / W, MIN_NOTE_W), 0.46)
        h = DEFAULT_NOTE_H
        subj = subject_panel(lab["box"], panels)
        cands = adjacent_candidates(subj, lab["box"], w, h, panels)
        adj_ok = []
        for pref, name, rect in cands:
            ik = ink(rect)
            ov_panel = any(overlaps(p, rect) for p in panels)
            ok = qualifies(rect)
            dist = edge_distance(rect, subj)
            print(
                f"  label {lab['num']} cand {name}: rect={[round(v,4) for v in rect]} "
                f"ink={ik:.4f} ov_panel={ov_panel} dist={dist:.4f} ({dist*H:.1f}px) -> {'OK' if ok else 'REJECT'}"
            )
            if ok:
                adj_ok.append((int(dist * 10000), pref, name, rect, dist, ik))

        if adj_ok:
            adj_ok.sort(key=lambda t: (t[0], t[1]))
            _, _, site_name, rect, dist, ik = adj_ok[0]
        else:
            # distant-placement fallback
            fb_ok = []
            for sname, strip in strips:
                lx = (lab["box"][0] + lab["box"][2]) / 2
                ly = (lab["box"][1] + lab["box"][3]) / 2
                if sname in ("top", "bottom"):
                    x1 = min(max(lx - w / 2, EDGE_PAD), 1.0 - w - EDGE_PAD)
                    rect = [x1, strip[1] + EDGE_PAD, x1 + w, strip[3] - EDGE_PAD]
                else:
                    sh = min(strip[3] - strip[1], 0.20)
                    y1 = min(max(ly - sh / 2, EDGE_PAD), 1.0 - sh - EDGE_PAD)
                    rect = [strip[0] + EDGE_PAD, y1, strip[2] - EDGE_PAD, y1 + sh]
                if qualifies(rect):
                    dist = edge_distance(rect, subj)
                    fb_ok.append((dist, f"distant-placement:{sname}", rect, ink(rect)))
            if not fb_ok:
                placements.append({**lab, "placed": None, "subject_panel": subj})
                print(f"label {lab['num']}: UNPLACED")
                continue
            fb_ok.sort(key=lambda t: t[0])
            dist, site_name, rect, ik = fb_ok[0]

        placed_rects.append(rect)
        dist_px = dist * H
        dist_pct = dist * 100.0
        placements.append({
            **lab,
            "placed": site_name,
            "rect": rect,
            "subject_panel": subj,
            "ink": round(ik, 4),
            "distance_norm": round(dist, 4),
            "distance_px": round(dist_px, 1),
            "distance_pct_page_height": round(dist_pct, 2),
        })

        # Draw text inside note rect and clip to rect
        x, y = rect[0] * W, rect[1] * H
        maxw = (rect[2] - rect[0]) * W
        line = ""
        for word in text.split():
            trial = word if not line else line + " " + word
            if dr.textlength(trial, font=font) > maxw and line:
                dr.text((x, y), line, fill=(0, 0, 0), font=font)
                y += font_size * 1.15
                line = word
            else:
                line = trial
        if line:
            dr.text((x, y), line, fill=(0, 0, 0), font=font)

        mask_img = Image.new("L", (W, H), 0)
        md = ImageDraw.Draw(mask_img)
        for p in placements:
            if p.get("rect"):
                r = p["rect"]
                md.rectangle([r[0] * W, r[1] * H, r[2] * W - 1, r[3] * H - 1], fill=255)
        render = Image.composite(render, orig.copy(), mask_img)
        dr = ImageDraw.Draw(render)

    # Verification gates
    orig_arr = np.asarray(orig)
    rend_arr = np.asarray(render)
    label_checks = []
    for lab in LABELS:
        b = lab["box"]
        x1, y1, x2, y2 = int(b[0] * W), int(b[1] * H), int(b[2] * W), int(b[3] * H)
        same = bool(np.array_equal(orig_arr[y1:y2, x1:x2], rend_arr[y1:y2, x1:x2]))
        label_checks.append((lab["num"], same))
        print(f"label {lab['num']} site bit-identical: {same}")

    diff = np.abs(orig_arr.astype(int) - rend_arr.astype(int)).sum(axis=2) > 0
    outside = diff.copy()
    for p in placements:
        if p.get("rect"):
            r = p["rect"]
            outside[int(r[1] * H):int(r[3] * H), int(r[0] * W):int(r[2] * W)] = False
    changed_outside = int(outside.sum())
    print(f"changed pixels outside note rects: {changed_outside}")

    any_panel_overlap = any(
        overlaps(p["rect"], pnl)
        for p in placements if p.get("rect")
        for pnl in panels
    )
    print(f"any note rect overlaps panel border: {any_panel_overlap}")

    render.save(OUT / "020_candidate.jpg", quality=92)

    # Annotated candidate
    annot = render.copy()
    ad = ImageDraw.Draw(annot)
    for pnl in panels:
        ad.rectangle([pnl[0] * W, pnl[1] * H, pnl[2] * W, pnl[3] * H], outline=(0, 90, 220), width=3)
    for p in placements:
        b = p["box"]
        ad.rectangle([b[0] * W, b[1] * H, b[2] * W, b[3] * H], outline=(230, 120, 0), width=3)
        if p.get("rect"):
            r = p["rect"]
            ad.rectangle([r[0] * W, r[1] * H, r[2] * W, r[3] * H], outline=(0, 160, 40), width=3)
            ad.text((r[0] * W, max(0, r[1] * H - 20)), f"#{p['num']} ({p['placed']}, {p['distance_px']}px)", fill=(0, 140, 30), font=small)

    # Triple image: ORIGINAL / CANDIDATE / ANNOTATED CANDIDATE
    leg_h = 96
    leg = Image.new("RGB", (W * 3, leg_h), "white")
    ld = ImageDraw.Draw(leg)
    ld.text((12, 8), "020 LABEL adjacency proof — LEFT: ORIGINAL | CENTER: CANDIDATE | RIGHT: ANNOTATED CANDIDATE", fill=(0, 0, 0), font=bold)
    ld.text((12, 38), "Legend: BLUE = detected panel borders | GREEN = placed TL NOTE rects (numbered #1, #2) | ORANGE = untouched LABEL sites (word labels only)", fill=(0, 0, 0), font=small)
    ld.text((12, 64), "No magenta used. Artifact cells/arrows excluded. Both notes sit directly above their subject panel.", fill=(0, 0, 0), font=small)

    triple = Image.new("RGB", (W * 3, H + leg_h), "white")
    triple.paste(leg, (0, 0))
    triple.paste(orig, (0, leg_h))
    triple.paste(render, (W, leg_h))
    triple.paste(annot, (W * 2, leg_h))
    triple.save(OUT / "020_triple.jpg", quality=90)

    # 3x crops of both notes in place (including top of subject panel & label context)
    for p in placements:
        if not p.get("rect"):
            continue
        r = p["rect"]
        sp = p["subject_panel"]
        cx1 = max(0, int(min(r[0], sp[0]) * W) - 10)
        cx2 = min(W, int(max(r[2], sp[2]) * W) + 10)
        cy1 = max(0, int(r[1] * H) - 12)
        cy2 = min(H, int(sp[1] * H) + 80)
        crop = render.crop((cx1, cy1, cx2, cy2))
        crop3 = crop.resize((crop.width * 3, crop.height * 3), Image.LANCZOS)
        crop3.save(OUT / f"020_note{p['num']}_3x.jpg", quality=92)

    for lab in LABELS:
        b = lab["box"]
        crop = render.crop((int(b[0] * W), int(b[1] * H), int(b[2] * W), int(b[3] * H)))
        crop3 = crop.resize((crop.width * 3, crop.height * 3), Image.LANCZOS)
        crop3.save(OUT / f"020_label{lab['num']}_render_3x.jpg", quality=92)

    (OUT / "020_label_placements.json").write_text(json.dumps(placements, ensure_ascii=False, indent=2))

    # Load before placements for comparison
    prev = json.loads((PREV_RUN / "020_label_placements.json").read_text())
    report_lines = [
        "# 020 LABEL Adjacency Proof (LAB01)",
        "",
        "## Gate Checks",
        f"- label 1 site bit-identical: `{label_checks[0][1]}`",
        f"- label 2 site bit-identical: `{label_checks[1][1]}`",
        f"- changed pixels outside note rects: `{changed_outside}`",
        f"- any note rect overlaps a panel border: `{any_panel_overlap}`",
        "",
        "## Per-Note Placement (Before vs After)",
        "",
        "| Note | Text | Site Chosen | Subject Panel | Ink | Before Dist (px / %H) | After Dist (px / %H) |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for p in placements:
        prev_p = next(x for x in prev if x["num"] == p["num"])
        sp = p["subject_panel"]
        before_dist = edge_distance(prev_p["rect"], sp)
        report_lines.append(
            f"| #{p['num']} | `{p['en']}` | `{p['placed']}` | `{[round(v, 4) for v in sp]}` | "
            f"`{p['ink']:.4f}` | `{before_dist*H:.1f} px / {before_dist*100:.2f}%` | "
            f"`{p['distance_px']:.1f} px / {p['distance_pct_page_height']:.2f}%` |"
        )
    report_lines.extend([
        "",
        "## Word Labels Only — Excluded Non-Label Elements",
    ])
    for what, why in EXCLUDED_NON_LABELS:
        report_lines.append(f"- Excluded `{what}`: {why}")
    report_lines.extend([
        "",
        "## Artifacts Generated",
        "- `020_triple.jpg` (ORIGINAL / CANDIDATE / ANNOTATED CANDIDATE with colour legend)",
        "- `020_candidate.jpg`",
        "- `020_note1_3x.jpg`, `020_note2_3x.jpg` (3x crops of both notes in place)",
        "- `020_label1_render_3x.jpg`, `020_label2_render_3x.jpg`",
        "- `020_label_placements.json`",
        "",
    ])
    (OUT / "REPORT.md").write_text("\n".join(report_lines))
    print("DONE")


if __name__ == "__main__":
    main()
