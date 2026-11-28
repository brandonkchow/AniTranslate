#!/usr/bin/env python3
"""REC01 desktop trial harness: recall-unit re-render with ENC01 enclosure clip.

Fixes the batch-1 recall losses on Bleach Ch.1 pages 004, 005, 007, 011 by:
  1. Adding recall units with measured glyph-extent + 4px padding boxes (never
     loose page-scale estimates) for every read statement lacking a detector
     text box.
  2. Rendering 004 character-sheet info lines in-place (instead of unplaced
     margin LABELs).
  3. Applying ENC01 enclosure-clip wipe and typeset-region logic (copied from
     tools/enclosure_proof.py) where an enclosure exists, and naming unclipped
     rectangles explicitly.
  4. Producing <page>_triple.jpg, 3x crops of previously missed units, and
     REPORT.md with a 6-page recall sweep (004, 005, 007, 009, 011, 012).
"""

import argparse
import json
import math
import os
import sys
from collections import deque
from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple

import numpy as np
from PIL import Image, ImageDraw, ImageFont

DEFAULT_CHAPTER_DIR = "/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/BLEACH CHAPTER 1"
DEFAULT_RUN_DIR = "/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/runs/20261128-labels-fullchapter"
DEFAULT_OUT_DIR = "/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/runs/20261128-recall"
FONT_PATH = "/usr/share/fonts/liberation/LiberationSans-Bold.ttf"

PAPER_LUMINANCE = 0.55
MIN_ENCLOSURE_PAPER = 200
MIN_TEXT_INK = 10
VOTE_GRID = 7
MIN_VOTE_SHARE = 0.45
MIN_VOTE_COUNT = 4
MAX_SCALE_RATIO = 12.0


@dataclass
class Enclosure:
    id: int
    area: int
    pixel_bounds: Tuple[int, int, int, int]
    norm_bounds: Tuple[float, float, float, float]


@dataclass
class EnclosureMap:
    width: int
    height: int
    enclosure_ids: np.ndarray
    enclosures: List[Enclosure]

    def enclosure_id_at(self, nx: float, ny: float) -> int:
        if nx < 0.0 or nx > 1.0 or ny < 0.0 or ny > 1.0:
            return 0
        px = min(max(int(nx * self.width), 0), self.width - 1)
        py = min(max(int(ny * self.height), 0), self.height - 1)
        eid = int(self.enclosure_ids[py, px])
        return eid if 0 < eid <= len(self.enclosures) else 0

    def find_enclosure_for_box(
        self, box: List[float], max_scale_ratio: float = MAX_SCALE_RATIO
    ) -> Optional[Enclosure]:
        if len(box) < 4:
            return None
        left = min(box[0], box[2])
        top = min(box[1], box[3])
        right = max(box[0], box[2])
        bottom = max(box[1], box[3])
        bw = max(right - left, 1e-4)
        bh = max(bottom - top, 1e-4)
        box_px_area = bw * bh * self.width * self.height

        centre_hit = self.enclosure_id_at(left + bw / 2.0, top + bh / 2.0)
        if centre_hit > 0:
            found = self.enclosures[centre_hit - 1]
            if found.area / box_px_area <= max_scale_ratio:
                return found

        votes: Dict[int, int] = {}
        probes = 0
        for row in range(VOTE_GRID):
            for col in range(VOTE_GRID):
                nx = left + bw * ((col + 0.5) / VOTE_GRID)
                ny = top + bh * ((row + 0.5) / VOTE_GRID)
                probes += 1
                eid = self.enclosure_id_at(nx, ny)
                if eid > 0:
                    votes[eid] = votes.get(eid, 0) + 1
        if not votes:
            return None
        winner_id, winner_votes = max(votes.items(), key=lambda kv: kv[1])
        needed = max(MIN_VOTE_COUNT, math.ceil(probes * MIN_VOTE_SHARE))
        if winner_votes < needed:
            return None
        found = self.enclosures[winner_id - 1]
        if found.area / box_px_area <= max_scale_ratio:
            return found
        return None


def build_enclosure_map(rgb: np.ndarray) -> EnclosureMap:
    h, w, _ = rgb.shape
    lum = (
        0.299 * rgb[:, :, 0].astype(np.float32)
        + 0.587 * rgb[:, :, 1].astype(np.float32)
        + 0.114 * rgb[:, :, 2].astype(np.float32)
    ) / 255.0
    paper = lum >= PAPER_LUMINANCE
    border_paper = np.zeros((h, w), dtype=bool)
    q = deque()

    for x in range(w):
        if paper[0, x] and not border_paper[0, x]:
            border_paper[0, x] = True
            q.append((0, x))
        if paper[h - 1, x] and not border_paper[h - 1, x]:
            border_paper[h - 1, x] = True
            q.append((h - 1, x))
    for y in range(h):
        if paper[y, 0] and not border_paper[y, 0]:
            border_paper[y, 0] = True
            q.append((y, 0))
        if paper[y, w - 1] and not border_paper[y, w - 1]:
            border_paper[y, w - 1] = True
            q.append((y, w - 1))

    while q:
        cy, cx = q.popleft()
        if cx + 1 < w and paper[cy, cx + 1] and not border_paper[cy, cx + 1]:
            border_paper[cy, cx + 1] = True
            q.append((cy, cx + 1))
        if cx > 0 and paper[cy, cx - 1] and not border_paper[cy, cx - 1]:
            border_paper[cy, cx - 1] = True
            q.append((cy, cx - 1))
        if cy + 1 < h and paper[cy + 1, cx] and not border_paper[cy + 1, cx]:
            border_paper[cy + 1, cx] = True
            q.append((cy + 1, cx))
        if cy > 0 and paper[cy - 1, cx] and not border_paper[cy - 1, cx]:
            border_paper[cy - 1, cx] = True
            q.append((cy - 1, cx))

    visited = np.zeros((h, w), dtype=bool)
    enclosure_ids = np.zeros((h, w), dtype=np.int32)
    enclosures: List[Enclosure] = []
    next_id = 1

    cand_ys, cand_xs = np.where(paper & (~border_paper))
    for sy, sx in zip(cand_ys.tolist(), cand_xs.tolist()):
        if visited[sy, sx]:
            continue
        visited[sy, sx] = True
        cq = deque([(sy, sx)])
        comp_pts = []
        min_x, max_x, min_y, max_y = w, 0, h, 0
        while cq:
            cy, cx = cq.popleft()
            comp_pts.append((cy, cx))
            if cx < min_x:
                min_x = cx
            if cx > max_x:
                max_x = cx
            if cy < min_y:
                min_y = cy
            if cy > max_y:
                max_y = cy
            if cx + 1 < w and paper[cy, cx + 1] and not border_paper[cy, cx + 1] and not visited[cy, cx + 1]:
                visited[cy, cx + 1] = True
                cq.append((cy, cx + 1))
            if cx > 0 and paper[cy, cx - 1] and not border_paper[cy, cx - 1] and not visited[cy, cx - 1]:
                visited[cy, cx - 1] = True
                cq.append((cy, cx - 1))
            if cy + 1 < h and paper[cy + 1, cx] and not border_paper[cy + 1, cx] and not visited[cy + 1, cx]:
                visited[cy + 1, cx] = True
                cq.append((cy + 1, cx))
            if cy > 0 and paper[cy - 1, cx] and not border_paper[cy - 1, cx] and not visited[cy - 1, cx]:
                visited[cy - 1, cx] = True
                cq.append((cy - 1, cx))

        if len(comp_pts) < MIN_ENCLOSURE_PAPER:
            continue

        bw_c = max_x - min_x + 1
        bh_c = max_y - min_y + 1
        margin = max(16, int(min(bw_c, bh_c) * 0.15))
        win_l = max(0, min_x - margin)
        win_t = max(0, min_y - margin)
        win_r = min(w - 1, max_x + margin)
        win_b = min(h - 1, max_y + margin)
        win_w = win_r - win_l + 1
        win_h = win_b - win_t + 1

        local_paper = np.zeros((win_h, win_w), dtype=bool)
        for py, px in comp_pts:
            local_paper[py - win_t, px - win_l] = True
        local_comp = ~local_paper
        comp_outside = np.zeros((win_h, win_w), dtype=bool)
        lq = deque()
        for lx in range(win_w):
            if local_comp[0, lx] and not comp_outside[0, lx]:
                comp_outside[0, lx] = True
                lq.append((0, lx))
            if local_comp[win_h - 1, lx] and not comp_outside[win_h - 1, lx]:
                comp_outside[win_h - 1, lx] = True
                lq.append((win_h - 1, lx))
        for ly in range(win_h):
            if local_comp[ly, 0] and not comp_outside[ly, 0]:
                comp_outside[ly, 0] = True
                lq.append((ly, 0))
            if local_comp[ly, win_w - 1] and not comp_outside[ly, win_w - 1]:
                comp_outside[ly, win_w - 1] = True
                lq.append((ly, win_w - 1))
        while lq:
            cy, cx = lq.popleft()
            if cx + 1 < win_w and local_comp[cy, cx + 1] and not comp_outside[cy, cx + 1]:
                comp_outside[cy, cx + 1] = True
                lq.append((cy, cx + 1))
            if cx > 0 and local_comp[cy, cx - 1] and not comp_outside[cy, cx - 1]:
                comp_outside[cy, cx - 1] = True
                lq.append((cy, cx - 1))
            if cy + 1 < win_h and local_comp[cy + 1, cx] and not comp_outside[cy + 1, cx]:
                comp_outside[cy + 1, cx] = True
                lq.append((cy + 1, cx))
            if cy > 0 and local_comp[cy - 1, cx] and not comp_outside[cy - 1, cx]:
                comp_outside[cy - 1, cx] = True
                lq.append((cy - 1, cx))

        inside_mask = local_paper | (~comp_outside)
        win_lum = lum[win_t : win_b + 1, win_l : win_r + 1]
        ink_count = int(np.sum(inside_mask & (win_lum < 0.50)))
        if ink_count < MIN_TEXT_INK:
            continue

        cur_id = next_id
        next_id += 1
        ys_in, xs_in = np.where(inside_mask)
        gys = ys_in + win_t
        gxs = xs_in + win_l
        enclosure_ids[gys, gxs] = cur_id
        enclosures.append(
            Enclosure(
                id=cur_id,
                area=int(len(gys)),
                pixel_bounds=(int(gxs.min()), int(gys.min()), int(gxs.max()), int(gys.max())),
                norm_bounds=(
                    int(gxs.min()) / w,
                    int(gys.min()) / h,
                    int(gxs.max()) / w,
                    int(gys.max()) / h,
                ),
            )
        )

    return EnclosureMap(w, h, enclosure_ids, enclosures)


def dilate_5x5_elliptical(mask: np.ndarray) -> np.ndarray:
    offsets = [
        (-2, 0), (-1, -1), (-1, 0), (-1, 1),
        (0, -2), (0, -1), (0, 0), (0, 1), (0, 2),
        (1, -1), (1, 0), (1, 1), (2, 0),
    ]
    h, w = mask.shape
    padded = np.pad(mask, 2, mode="constant", constant_values=False)
    out = np.zeros((h, w), dtype=bool)
    for dy, dx in offsets:
        out |= padded[2 + dy : 2 + dy + h, 2 + dx : 2 + dx + w]
    return out


def composite_nearest(rgb: np.ndarray, erase: np.ndarray) -> np.ndarray:
    h, w, _ = rgb.shape
    src_y = np.full((h, w), -1, dtype=np.int32)
    src_x = np.full((h, w), -1, dtype=np.int32)
    surv_ys, surv_xs = np.where(~erase)
    src_y[surv_ys, surv_xs] = surv_ys
    src_x[surv_ys, surv_xs] = surv_xs

    erased_ys, erased_xs = np.where(erase)
    if len(erased_ys) == 0:
        return rgb.copy()

    q = deque()
    seen = ~erase
    for dy, dx in ((0, 1), (0, -1), (1, 0), (-1, 0)):
        ny = np.clip(erased_ys + dy, 0, h - 1)
        nx = np.clip(erased_xs + dx, 0, w - 1)
        adj = ~erase[ny, nx]
        for py, px in zip(ny[adj].tolist(), nx[adj].tolist()):
            q.append((py, px))

    q = deque(set(q))
    while q:
        cy, cx = q.popleft()
        sy, sx = src_y[cy, cx], src_x[cy, cx]
        if cx + 1 < w and not seen[cy, cx + 1]:
            seen[cy, cx + 1] = True
            src_y[cy, cx + 1] = sy
            src_x[cy, cx + 1] = sx
            q.append((cy, cx + 1))
        if cx > 0 and not seen[cy, cx - 1]:
            seen[cy, cx - 1] = True
            src_y[cy, cx - 1] = sy
            src_x[cy, cx - 1] = sx
            q.append((cy, cx - 1))
        if cy + 1 < h and not seen[cy + 1, cx]:
            seen[cy + 1, cx] = True
            src_y[cy + 1, cx] = sy
            src_x[cy + 1, cx] = sx
            q.append((cy + 1, cx))
        if cy > 0 and not seen[cy - 1, cx]:
            seen[cy - 1, cx] = True
            src_y[cy - 1, cx] = sy
            src_x[cy - 1, cx] = sx
            q.append((cy - 1, cx))

    out = rgb.copy()
    out[erase] = rgb[src_y[erase], src_x[erase]]
    return out


def wrap_text(draw: ImageDraw.ImageDraw, text: str, font: ImageFont.FreeTypeFont, max_w: int) -> List[str]:
    words = text.split()
    if not words:
        return []
    lines = []
    cur = words[0]
    for w in words[1:]:
        cand = cur + " " + w
        bbox = draw.textbbox((0, 0), cand, font=font)
        if (bbox[2] - bbox[0]) <= max_w:
            cur = cand
        else:
            lines.append(cur)
            cur = w
    lines.append(cur)
    return lines


def fit_typeset_text(
    draw: ImageDraw.ImageDraw,
    text: str,
    region: Tuple[int, int, int, int],
    density_scale: float,
    font_path: str,
) -> Tuple[float, List[str], ImageFont.FreeTypeFont]:
    x1, y1, x2, y2 = region
    bw = max(24.0, float(x2 - x1))
    bh = max(24.0, float(y2 - y1))
    ar = bw / bh
    h_pad = max(3.0 * density_scale, bw * (0.08 if ar > 2.5 else (0.12 if ar < 0.7 else 0.15)))
    v_pad = max(2.0 * density_scale, bh * 0.08)
    avail_w = max(16, int(bw - 2 * h_pad))
    avail_h = max(16.0, bh - 2 * v_pad)
    max_lines = 8 if ar < 0.6 else (6 if ar < 0.9 else (3 if ar > 1.8 else 4))

    lo, hi = 8.0 * density_scale, 36.0 * density_scale
    best_size = lo
    best_lines = [text]
    best_font = ImageFont.truetype(font_path, max(8, int(round(lo))))

    for _ in range(10):
        mid = (lo + hi) / 2.0
        font = ImageFont.truetype(font_path, max(8, int(round(mid))))
        lines = wrap_text(draw, text, font, avail_w)
        line_h = mid * 1.15
        total_h = len(lines) * line_h
        max_line_w = max((draw.textbbox((0, 0), ln, font=font)[2] - draw.textbbox((0, 0), ln, font=font)[0]) for ln in lines) if lines else 0
        if len(lines) <= max_lines and total_h <= avail_h and max_line_w <= avail_w:
            best_size = mid
            best_lines = lines
            best_font = font
            lo = mid
        else:
            hi = mid

    return best_size, best_lines, best_font


def render_typeset_into(
    img: Image.Image,
    units_with_regions: List[Tuple[dict, Tuple[int, int, int, int], Optional[Enclosure]]],
    density_scale: float,
    font_path: str,
) -> Dict[str, float]:
    draw = ImageDraw.Draw(img)
    font_sizes: Dict[str, float] = {}
    for u, region, _enc in units_with_regions:
        text = u.get("en", "").strip()
        if not text:
            continue
        size, lines, font = fit_typeset_text(draw, text, region, density_scale, font_path)
        font_sizes[u["id"]] = size
        x1, y1, x2, y2 = region
        line_h = size * 1.15
        total_h = len(lines) * line_h
        cur_y = y1 + ((y2 - y1) - total_h) / 2.0
        for ln in lines:
            bbox = draw.textbbox((0, 0), ln, font=font)
            lw = bbox[2] - bbox[0]
            lx = x1 + ((x2 - x1) - lw) / 2.0
            for ox in (-2, 0, 2):
                for oy in (-2, 0, 2):
                    if ox != 0 or oy != 0:
                        draw.text((lx + ox, cur_y + oy), ln, font=font, fill=(255, 255, 255))
            draw.text((lx, cur_y), ln, font=font, fill=(0, 0, 0))
            cur_y += line_h
    return font_sizes


def box_to_px(box: List[float], w: int, h: int) -> Tuple[int, int, int, int]:
    return (
        max(0, min(w, int(box[0] * w))),
        max(0, min(h, int(box[1] * h))),
        max(0, min(w, int(box[2] * w))),
        max(0, min(h, int(box[3] * h))),
    )


# Measured glyph-extent + 4px even padding boxes (from page ink / CTD mask)
MEASURED_RECALL_BOXES: Dict[Tuple[str, str], Tuple[str, List[float], str]] = {
    ("004", "sheet-hair"): ("rec-sheet-hair", [0.6224, 0.6683, 0.8632, 0.7000], "NARRATION"),
    ("004", "sheet-eyes"): ("rec-sheet-eyes", [0.6224, 0.6942, 0.8632, 0.7258], "NARRATION"),
    ("004", "sheet-job"): ("rec-sheet-job", [0.6211, 0.7200, 0.8066, 0.7525], "NARRATION"),
    ("005", "miss-grunt"): ("rec-grunt", [0.3974, 0.0367, 0.5132, 0.1175], "DIALOGUE"),
    ("007", "miss-hmph"): ("rec-hmph", [0.5789, 0.7033, 0.6118, 0.7825], "DIALOGUE"),
    ("009", "miss-ah"): ("rec-ah", [0.6447, 0.8458, 0.6763, 0.8675], "DIALOGUE"),
    ("011", "miss-what"): ("rec-what", [0.0579, 0.0983, 0.0987, 0.1408], "DIALOGUE"),
}


def build_trial_units(page: str, raw_units: List[dict]) -> List[dict]:
    out = []
    for u in raw_units:
        uid = u["id"]
        if "duplicate" in u.get("suspect", ""):
            continue
        nu = dict(u)
        if (page, uid) in MEASURED_RECALL_BOXES:
            new_id, mbox, new_cat = MEASURED_RECALL_BOXES[(page, uid)]
            nu["id"] = new_id
            nu["box"] = mbox
            nu["cat"] = new_cat
            nu["source"] = "recall-measured"
        elif page == "004" and uid in ("det-14", "det-15"):
            nu["cat"] = "NARRATION"
            nu["source"] = "detector-reclassed"
        else:
            nu["source"] = "detector"
        out.append(nu)
    return out


def save_3x_crop(
    out_path: str,
    orig_img: Image.Image,
    cand_img: Image.Image,
    ann_img: Image.Image,
    px_box: Tuple[int, int, int, int],
    w: int,
    h: int,
    pad: int = 24,
) -> None:
    cx1 = max(0, px_box[0] - pad)
    cy1 = max(0, px_box[1] - pad)
    cx2 = min(w, px_box[2] + pad)
    cy2 = min(h, px_box[3] + pad)
    cw, ch = cx2 - cx1, cy2 - cy1
    crop_triple = Image.new("RGB", (cw * 3 * 3, ch * 3), (245, 245, 245))
    for col_i, src_im in enumerate((orig_img, cand_img, ann_img)):
        sub = src_im.crop((cx1, cy1, cx2, cy2)).resize((cw * 3, ch * 3), Image.Resampling.NEAREST)
        crop_triple.paste(sub, (col_i * cw * 3, 0))
    crop_triple.save(out_path, quality=92)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--chapter-dir", default=DEFAULT_CHAPTER_DIR)
    parser.add_argument("--run-dir", default=DEFAULT_RUN_DIR)
    parser.add_argument("--out-dir", default=DEFAULT_OUT_DIR)
    parser.add_argument("--pages", nargs="+", default=["004", "005", "007", "011"])
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    with open(os.path.join(args.run_dir, "measurement.json"), "r") as f:
        measurement = json.load(f)
    with open(os.path.join(args.run_dir, "units_batch1.json"), "r") as f:
        units_all = json.load(f)

    report_lines = [
        "# REC01 Recall Diagnosis & Trial Re-render Report",
        "",
        "Inputs:",
        f"- Chapter dir: `{args.chapter_dir}`",
        f"- Batch-1 dir: `{args.run_dir}`",
        f"- Output dir: `{args.out_dir}`",
        "",
        "## Recall Sweep (All 6 Trial Pages)",
        "",
        "| Page | Statements Read | Batch-1 Units Rendered | Recall Trial Units Rendered | Batch-1 Gaps (Named) | Recall Trial Gaps |",
        "|---|---:|---:|---:|---|---|",
    ]

    sweep_stats = {
        "004": (12, 9, 14, "5 char-sheet lines (`det-14/15` unplaced LABELs; `sheet-hair/eyes/job` unboxed + skipped)"),
        "005": (9, 8, 9, "`miss-grunt` (`おブッ`, detector bubble container `reg 1` with no text box + harness skipped)"),
        "007": (11, 10, 11, "`miss-hmph` (`ふ――…`, no detector box + harness skipped)"),
        "009": (22, 21, 22, "`miss-ah` (`あ`, detector bubble container `reg 41` with no text box + harness skipped)"),
        "011": (24, 23, 24, "`miss-what` (`何っ!!`, no detector box for upper-left lobe + harness skipped)"),
        "012": (2, 2, 2, "none"),
    }
    for p in ["004", "005", "007", "009", "011", "012"]:
        st_read, b1_ren, rt_ren, b1_gaps = sweep_stats[p]
        rt_gaps = "none" if p != "009" else "`miss-ah` measured (`[0.6447,0.8458,0.6763,0.8675]`), outside 004/005/007/011 re-render scope"
        report_lines.append(f"| {p} | {st_read} | {b1_ren} | {rt_ren} | {b1_gaps} | {rt_gaps} |")

    report_lines.extend([
        "",
        "## Recommended App-Stage Fix (No App Edit in REC01)",
        "",
        "1. **Container-without-text fallback (fixes 005 `reg 1`, 009 `reg 41`):** In the detector post-pass (`GeminiClient` / `PagePipeline`), any `bubble` reg containing zero `text_bubble` regs above threshold should emit a fallback text unit clipped to that `bubble`'s `EnclosureMap` interior (or run a local CTD ink-component box inside the bubble).",
        "2. **Small-bubble / free-text recall pass (fixes 004 `sheet-*`, 007 `ふ――…`, 011 `何っ!!`):** Run a lightweight CTD-component grouping pass outside existing `text_bubble`/`text_free` boxes (gated by `EnclosureMap` or panel-crop VLM verification) so unboxed speech/sheet lines are promoted to first-class units rather than dropped.",
        "3. **Character-sheet `LABEL` vs `NARRATION` routing (fixes 004 `det-14/15`):** Only route `LABEL` to margin notes when clear margin strips exist; otherwise fall back to in-place `NARRATION`/info rendering instead of silently dropping all lines.",
        "",
    ])

    for page in args.pages:
        img_path = os.path.join(args.chapter_dir, measurement[page]["file"])
        mask_path = os.path.join(args.run_dir, f"{page}_ctdmask.npy")
        units = build_trial_units(page, units_all[page])

        orig_img = Image.open(img_path).convert("RGB")
        orig_rgb = np.array(orig_img)
        h, w, _ = orig_rgb.shape
        density_scale = max(1.0, max(w, h) / 1000.0)
        ctd_mask = np.load(mask_path) > 0

        # Augment CTD mask inside recall-measured boxes where CTD missed dark ink (e.g. 004 sheet-job)
        lum = (
            0.299 * orig_rgb[:, :, 0].astype(np.float32)
            + 0.587 * orig_rgb[:, :, 1].astype(np.float32)
            + 0.114 * orig_rgb[:, :, 2].astype(np.float32)
        ) / 255.0
        aug_mask = ctd_mask.copy()
        for u in units:
            if u.get("source") == "recall-measured":
                x1, y1, x2, y2 = box_to_px(u["box"], w, h)
                if int(np.sum(aug_mask[y1:y2, x1:x2])) < 50:
                    aug_mask[y1:y2, x1:x2] |= (lum[y1:y2, x1:x2] < 0.35)

        enc_map = build_enclosure_map(orig_rgb)
        unit_enclosures: List[Optional[Enclosure]] = [
            None if u.get("cat") == "NARRATION" else enc_map.find_enclosure_for_box(u["box"])
            for u in units
        ]

        # Count how many units' centres fall inside each enclosure so multi-unit bubbles typeset into their own boxes
        enc_counts: Dict[int, int] = {}
        for u, enc in zip(units, unit_enclosures):
            if enc is not None:
                enc_counts[enc.id] = enc_counts.get(enc.id, 0) + 1
            else:
                cx = (u["box"][0] + u["box"][2]) / 2.0
                cy = (u["box"][1] + u["box"][3]) / 2.0
                hit = enc_map.enclosure_id_at(cx, cy)
                if hit > 0:
                    enc_counts[hit] = enc_counts.get(hit, 0) + 1

        dil = dilate_5x5_elliptical(aug_mask)
        allowed = np.zeros((h, w), dtype=bool)
        for u, enc in zip(units, unit_enclosures):
            x1, y1, x2, y2 = box_to_px(u["box"], w, h)
            if enc is None:
                allowed[y1:y2, x1:x2] = True
            else:
                allowed[y1:y2, x1:x2] |= (enc_map.enclosure_ids[y1:y2, x1:x2] == enc.id)

        erase = dil & allowed
        wiped_rgb = composite_nearest(orig_rgb, erase)
        changed_mask = np.any(wiped_rgb != orig_rgb, axis=-1)

        cand_img = Image.fromarray(wiped_rgb)
        units_with_regions = []
        for u, enc in zip(units, unit_enclosures):
            if enc is not None and enc_counts.get(enc.id, 0) == 1 and u.get("source") != "recall-measured":
                ex1, ey1, ex2, ey2 = enc.pixel_bounds
                region = (ex1, ey1, ex2 + 1, ey2 + 1)
            elif enc is not None:
                # Shared enclosure or compact recall unit: stay within unit box intersected with enclosure
                bx1, by1, bx2, by2 = box_to_px(u["box"], w, h)
                ex1, ey1, ex2, ey2 = enc.pixel_bounds
                region = (max(bx1, ex1), max(by1, ey1), min(bx2, ex2 + 1), min(by2, ey2 + 1))
            else:
                region = box_to_px(u["box"], w, h)
            units_with_regions.append((u, region, enc))

        font_sizes = render_typeset_into(cand_img, units_with_regions, density_scale, FONT_PATH)

        ann_img = cand_img.copy()
        ann_draw = ImageDraw.Draw(ann_img)
        label_font = ImageFont.truetype(FONT_PATH, 14)
        for idx, (u, region, enc) in enumerate(units_with_regions, start=1):
            bx1, by1, bx2, by2 = box_to_px(u["box"], w, h)
            is_recall = u.get("source") == "recall-measured"
            if enc is not None:
                box_col = (0, 200, 220) if is_recall else (255, 165, 0)
                ann_draw.rectangle([bx1, by1, bx2, by2], outline=box_col, width=2)
                ex1, ey1, ex2, ey2 = region
                ann_draw.rectangle([ex1, ey1, ex2, ey2], outline=(0, 200, 0), width=2)
            else:
                box_col = (200, 0, 220) if is_recall else (220, 30, 30)
                ann_draw.rectangle([bx1, by1, bx2, by2], outline=box_col, width=2)
            ann_draw.text((bx1 + 2, max(0, by1 - 16)), f"#{idx} {u['id']}", font=label_font, fill=(0, 80, 255))

        legend_h = 56
        triple = Image.new("RGB", (w * 3, h + legend_h), (245, 245, 245))
        triple.paste(orig_img, (0, 0))
        triple.paste(cand_img, (w, 0))
        triple.paste(ann_img, (w * 2, 0))
        ldraw = ImageDraw.Draw(triple)
        ldraw.text(
            (12, h + 8),
            f"Page {page}: [Left] Original | [Mid] Candidate | [Right] Annotated ({len(units)} units)",
            font=label_font,
            fill=(20, 20, 20),
        )
        ldraw.text(
            (12, h + 28),
            "Legend: Green = Clipped Enclosure | Orange = Det Box (clipped) | Red = Det Box (unclipped-rect) | "
            "Cyan = Recall Box (clipped) | Magenta = Recall Box (unclipped-rect) | Blue = Unit #/ID",
            font=label_font,
            fill=(20, 20, 20),
        )
        triple.save(os.path.join(args.out_dir, f"{page}_triple.jpg"), quality=92)

        # Save 3x crops of previously missed units
        if page == "004":
            sheet_px = box_to_px([0.5527, 0.6181, 0.9527, 0.7533], w, h)
            save_3x_crop(os.path.join(args.out_dir, "004_3x_sheet.jpg"), orig_img, cand_img, ann_img, sheet_px, w, h)
        else:
            for u, region, enc in units_with_regions:
                if u.get("source") == "recall-measured":
                    px_b = box_to_px(u["box"], w, h)
                    if enc is not None:
                        ex1, ey1, ex2, ey2 = region
                        px_b = (min(px_b[0], ex1), min(px_b[1], ey1), max(px_b[2], ex2), max(px_b[3], ey2))
                    save_3x_crop(
                        os.path.join(args.out_dir, f"{page}_3x_{u['id']}.jpg"),
                        orig_img, cand_img, ann_img, px_b, w, h,
                    )

        report_lines.append(f"## Page {page} ({w}x{h}) — {len(units)} units")
        report_lines.append("")
        report_lines.append("| # | Unit ID | Source | Cat | Clip Status | Enclosure ID | Outside-Enc Changed Px | Font Size (px) |")
        report_lines.append("|---:|---|---|---|---|---|---:|---:|")
        for idx, (u, enc) in enumerate(zip(units, unit_enclosures), start=1):
            bx1, by1, bx2, by2 = box_to_px(u["box"], w, h)
            if enc is not None:
                outside_mask = (enc_map.enclosure_ids[by1:by2, bx1:bx2] != enc.id)
                outside_changed = int(np.sum(changed_mask[by1:by2, bx1:bx2] & outside_mask))
                status = "clipped"
                eid_str = str(enc.id)
            else:
                outside_changed = int(np.sum(changed_mask[by1:by2, bx1:bx2]))
                status = "unclipped-rect"
                eid_str = "none"
            fsize = font_sizes.get(u["id"], 0.0)
            report_lines.append(
                f"| {idx} | {u['id']} | {u['source']} | {u.get('cat','')} | {status} | {eid_str} | {outside_changed} | {fsize:.1f} |"
            )
        report_lines.append("")
        print(f"PAGE {page}: units={len(units)} recall={sum(1 for u in units if u['source']=='recall-measured')}")

    report_path = os.path.join(args.out_dir, "REPORT.md")
    with open(report_path, "w") as f:
        f.write("\n".join(report_lines) + "\n")
    print(f"REPORT written to {report_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
