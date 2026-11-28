#!/usr/bin/env python3
"""Desktop trial proof for ENC01: enclosure clip for wipe + typeset region.

Mirrors the shipped Kotlin pure logic in:
  - EnclosureMap.kt (build, findEnclosureForBox)
  - MaskComposite.kt (dilate, allowedRegionMask, eraseMaskClipped, compositeNearestWH)
  - Typesetter.kt (enclosure interior bounds vs detector rectangle fallback)

Usage:
    /home/bchow/.local/share/anitranslate/venv/bin/python3 tools/enclosure_proof.py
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
DEFAULT_OUT_DIR = "/home/bchow/.config/rapi-work/bulcan-anitranslate/test-chapters/bleach-ch1/runs/20261128-enclosure-clip"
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
    pixel_bounds: Tuple[int, int, int, int]  # minX, minY, maxX, maxY (inclusive)
    norm_bounds: Tuple[float, float, float, float]


@dataclass
class EnclosureMap:
    width: int
    height: int
    enclosure_ids: np.ndarray  # int32 (H, W)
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

        # 1. Centre probe
        centre_hit = self.enclosure_id_at(left + bw / 2.0, top + bh / 2.0)
        if centre_hit > 0:
            found = self.enclosures[centre_hit - 1]
            if found.area / box_px_area <= max_scale_ratio:
                return found

        # 2. 7x7 grid vote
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
        enc_min_x = int(gxs.min())
        enc_max_x = int(gxs.max())
        enc_min_y = int(gys.min())
        enc_max_y = int(gys.max())
        enclosures.append(
            Enclosure(
                id=cur_id,
                area=int(len(gys)),
                pixel_bounds=(enc_min_x, enc_min_y, enc_max_x, enc_max_y),
                norm_bounds=(
                    enc_min_x / w,
                    enc_min_y / h,
                    enc_max_x / w,
                    enc_max_y / h,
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

    # Multi-source BFS seeded from boundary surviving pixels adjacent to erased pixels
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

    # Deduplicate initial seeds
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
    h_pad = max(4.0 * density_scale, bw * (0.12 if ar < 0.7 else 0.15))
    v_pad = max(4.0 * density_scale, bh * 0.10)
    avail_w = max(16, int(bw - 2 * h_pad))
    avail_h = max(16.0, bh - 2 * v_pad)
    max_lines = 8 if ar < 0.6 else (6 if ar < 0.9 else (3 if ar > 1.8 else 4))

    lo, hi = 9.0 * density_scale, 36.0 * density_scale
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
            # White halo + black fill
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


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--chapter-dir", default=DEFAULT_CHAPTER_DIR)
    parser.add_argument("--run-dir", default=DEFAULT_RUN_DIR)
    parser.add_argument("--out-dir", default=DEFAULT_OUT_DIR)
    parser.add_argument("--pages", nargs="+", default=["009", "011", "012"])
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    with open(os.path.join(args.run_dir, "measurement.json"), "r") as f:
        measurement = json.load(f)
    with open(os.path.join(args.run_dir, "units_batch1.json"), "r") as f:
        units_all = json.load(f)

    report_lines = [
        "# ENC01 Enclosure Clip Proof Report",
        "",
        "Inputs:",
        f"- Chapter dir: `{args.chapter_dir}`",
        f"- Run dir: `{args.run_dir}`",
        f"- Output dir: `{args.out_dir}`",
        "",
    ]

    blocked_reasons = []
    page_summaries = []

    for page in args.pages:
        img_name = measurement[page]["file"]
        img_path = os.path.join(args.chapter_dir, img_name)
        mask_path = os.path.join(args.run_dir, f"{page}_ctdmask.npy")
        units = units_all[page]

        orig_img = Image.open(img_path).convert("RGB")
        orig_rgb = np.array(orig_img)
        h, w, _ = orig_rgb.shape
        density_scale = max(1.0, max(w, h) / 1000.0)
        ctd_mask = np.load(mask_path) > 0

        enc_map = build_enclosure_map(orig_rgb)

        unit_enclosures: List[Optional[Enclosure]] = []
        clipped_dialogue = 0
        unclipped_dialogue = 0
        for u in units:
            enc = enc_map.find_enclosure_for_box(u["box"])
            unit_enclosures.append(enc)
            if u.get("cat") == "DIALOGUE":
                if enc is not None:
                    clipped_dialogue += 1
                else:
                    unclipped_dialogue += 1

        total_dialogue = clipped_dialogue + unclipped_dialogue
        page_summaries.append((page, clipped_dialogue, unclipped_dialogue, total_dialogue))
        if total_dialogue > 0 and unclipped_dialogue > (total_dialogue / 2.0):
            blocked_reasons.append(
                f"Page {page}: {unclipped_dialogue}/{total_dialogue} dialogue units have no closed enclosure (>50%)"
            )

        # Wipe: erase = dilated_ctd AND allowed (box & enclosure_id when present)
        dil = dilate_5x5_elliptical(ctd_mask)
        allowed = np.zeros((h, w), dtype=bool)
        for u, enc in zip(units, unit_enclosures):
            x1, y1, x2, y2 = box_to_px(u["box"], w, h)
            if enc is None:
                allowed[y1:y2, x1:x2] = True
            else:
                allowed[y1:y2, x1:x2] |= (enc_map.enclosure_ids[y1:y2, x1:x2] == enc.id)

        erase = dil & allowed
        wiped_rgb = composite_nearest(orig_rgb, erase)

        # Measure outside-enclosure changed pixels per unit on wiped_rgb vs orig_rgb
        changed_mask = np.any(wiped_rgb != orig_rgb, axis=-1)

        # Typeset onto candidate
        cand_img = Image.fromarray(wiped_rgb)
        units_with_regions = []
        for u, enc in zip(units, unit_enclosures):
            if enc is not None:
                ex1, ey1, ex2, ey2 = enc.pixel_bounds
                region = (ex1, ey1, ex2 + 1, ey2 + 1)
            else:
                region = box_to_px(u["box"], w, h)
            units_with_regions.append((u, region, enc))

        font_sizes = render_typeset_into(cand_img, units_with_regions, density_scale, FONT_PATH)

        # For 012, also measure rectangle-only font size for comparison
        rect_font_sizes = {}
        if page == "012":
            dummy = Image.fromarray(wiped_rgb.copy())
            rect_regions = [(u, box_to_px(u["box"], w, h), None) for u in units]
            rect_font_sizes = render_typeset_into(dummy, rect_regions, density_scale, FONT_PATH)

        # Annotated candidate
        ann_img = cand_img.copy()
        ann_draw = ImageDraw.Draw(ann_img)
        label_font = ImageFont.truetype(FONT_PATH, 14)
        for idx, (u, region, enc) in enumerate(units_with_regions, start=1):
            bx1, by1, bx2, by2 = box_to_px(u["box"], w, h)
            if enc is not None:
                # Orange: detector box (clipped); Green: enclosure bounds
                ann_draw.rectangle([bx1, by1, bx2, by2], outline=(255, 165, 0), width=2)
                ex1, ey1, ex2, ey2 = region
                ann_draw.rectangle([ex1, ey1, ex2, ey2], outline=(0, 200, 0), width=2)
            else:
                # Red: unclipped detector box
                ann_draw.rectangle([bx1, by1, bx2, by2], outline=(220, 30, 30), width=2)
            ann_draw.text((bx1 + 2, max(0, by1 - 16)), f"#{idx} {u['id']}", font=label_font, fill=(0, 80, 255))

        # Triple composite with legend bar
        legend_h = 44
        triple = Image.new("RGB", (w * 3, h + legend_h), (245, 245, 245))
        triple.paste(orig_img, (0, 0))
        triple.paste(cand_img, (w, 0))
        triple.paste(ann_img, (w * 2, 0))
        ldraw = ImageDraw.Draw(triple)
        ldraw.text(
            (12, h + 12),
            f"Page {page}: [Left] Original | [Mid] Candidate | [Right] Annotated — "
            "Green = Clipped Enclosure | Orange = Detector Box (clipped) | Red = Unclipped Box | Blue = Unit #/ID",
            font=label_font,
            fill=(20, 20, 20),
        )
        triple.save(os.path.join(args.out_dir, f"{page}_triple.jpg"), quality=92)

        # 3x crops for Commander-flagged units
        flagged_idx = None
        if page == "009":
            # top-left bubble
            flagged_idx = min(range(len(units)), key=lambda i: units[i]["box"][0] + units[i]["box"][1])
        elif page == "011":
            # top-left bubble
            flagged_idx = min(range(len(units)), key=lambda i: units[i]["box"][0] + units[i]["box"][1])
        elif page == "012":
            # "...Wh..." unit
            for i, u in enumerate(units):
                if "Wh" in u.get("en", ""):
                    flagged_idx = i
                    break

        if flagged_idx is not None:
            fu = units[flagged_idx]
            fenc = unit_enclosures[flagged_idx]
            fx1, fy1, fx2, fy2 = box_to_px(fu["box"], w, h)
            if fenc is not None:
                ex1, ey1, ex2, ey2 = fenc.pixel_bounds
                fx1, fy1, fx2, fy2 = min(fx1, ex1), min(fy1, ey1), max(fx2, ex2 + 1), max(fy2, ey2 + 1)
            pad = 20
            cx1, cy1, cx2, cy2 = max(0, fx1 - pad), max(0, fy1 - pad), min(w, fx2 + pad), min(h, fy2 + pad)
            cw, ch = cx2 - cx1, cy2 - cy1
            crop_triple = Image.new("RGB", (cw * 3 * 3, ch * 3), (245, 245, 245))
            for col_i, src_im in enumerate((orig_img, cand_img, ann_img)):
                sub = src_im.crop((cx1, cy1, cx2, cy2)).resize((cw * 3, ch * 3), Image.Resampling.NEAREST)
                crop_triple.paste(sub, (col_i * cw * 3, 0))
            crop_triple.save(os.path.join(args.out_dir, f"{page}_3x_{fu['id']}.jpg"), quality=92)

        report_lines.append(f"## Page {page} ({w}x{h})")
        report_lines.append(f"- Dialogue units: clipped={clipped_dialogue}, unclipped={unclipped_dialogue}, total={total_dialogue}")
        report_lines.append("")
        report_lines.append("| # | Unit ID | Cat | Status | Enclosure ID | Outside-Enclosure Changed Pixels | Font Size (px) |")
        report_lines.append("|---:|---|---|---|---|---:|---:|")
        for idx, (u, enc) in enumerate(zip(units, unit_enclosures), start=1):
            bx1, by1, bx2, by2 = box_to_px(u["box"], w, h)
            if enc is not None:
                outside_mask = (enc_map.enclosure_ids[by1:by2, bx1:bx2] != enc.id)
                outside_changed = int(np.sum(changed_mask[by1:by2, bx1:bx2] & outside_mask))
                status = "clipped"
                eid_str = str(enc.id)
            else:
                outside_changed = int(np.sum(changed_mask[by1:by2, bx1:bx2]))
                status = "unclipped-named"
                eid_str = "none"
            fsize = font_sizes.get(u["id"], 0.0)
            fsize_str = f"{fsize:.1f}"
            if page == "012" and u["id"] in rect_font_sizes:
                fsize_str = f"before(rect)={rect_font_sizes[u['id']]:.1f} -> after(enc)={fsize:.1f}"
            report_lines.append(
                f"| {idx} | {u['id']} | {u.get('cat','')} | {status} | {eid_str} | {outside_changed} | {fsize_str} |"
            )
        report_lines.append("")

    report_path = os.path.join(args.out_dir, "REPORT.md")
    with open(report_path, "w") as f:
        f.write("\n".join(report_lines) + "\n")

    for page, cd, ud, td in page_summaries:
        print(f"PAGE {page}: clipped_dialogue={cd}, unclipped_dialogue={ud}, total_dialogue={td}")
    print(f"REPORT written to {report_path}")

    if blocked_reasons:
        for r in blocked_reasons:
            print(f"BLOCKED: {r}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
