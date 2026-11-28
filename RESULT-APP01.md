# RESULT-APP01 — Item 0: trial set through the APP pipeline

DONE

COMMIT: fm/APP01 @ 595bc1a5c7a8d0b8c78536e055e449024ee6c737 (RESULT written pre-amend; this commit supersedes it — branch head is the landed sha, reported at handoff; push: PM collects)

PROOF:
- `adb devices` -> `emulator-5554 device` (1 attached; prior BLOCKED void).
- Instrumented run (am instrument, class PageRenderProofInstrumentedTest, -e pageList 7 Bleach names): final `render_summary.json` counts DONE 7/7 (004:12, 005:9, 007:10, 009:22, 011:23, 012:1, 020:13 bubbles; error "" on all 7).
- `runs/20261128-app-pipeline/`: 7 `*_triple.jpg` (2280x1256, boxes 12/9/10/22/23/1/13) + REPORT.md + stub_bleach_log.jsonl (179 calls, 0 `(untranslated)`) + out/ (14 app renders, summary, layout_dump 83 decisions max occupancy 0.88, 7 sidecars).
- `./gradlew :app:testDebugUnitTest` BUILD SUCCESSFUL: 263 tests, 0 failures, 0 errors (per-class XML counts). `git diff --check` clean.
- Translation accounting (sidecar cross-check vs bleach_frozen.json): 19 frozen (17 exact, 2 fuzzy), 61 agy-fallback, 3 legacy-trackA coincidental, 1 empty (011 id=21 `..?`, untranslated, named). Recall gaps named in REPORT: 012 narration missed (1 of 2 statements), 020 labels uns-surfaced (13 dialogue units, 0 LABEL), 011 miss-what fragment.

BLOCKERS: none (attempt-1 TIMEOUT on 4 pages was the 60s router cap vs sequential live-agy; attempt-2 passed on warm stub cache, same bits).

CORTEX-DISPOSITION: SKIP: PM records after Commander ruling

## What changed in the driver (step-1 statement, 5 lines)
1. `PageRenderProofInstrumentedTest` (entry `PagePipeline.suspend fun processPage(page: PageEntity, onStatusUpdate)` via `PageEntity(originalCachePath=...)`): added `-e pageList` naming files in `-e pageDir` (default app-internal `files/input_pages`, staged by run-as pipe — external storage is not listable from the app on this emulator); count asserted against the supplied list, legacy assets path and its 11-assert kept.
2. Frozen matching: `prod-render/bleach_frozen.json` (34 ja->en pairs from `readings_batch1.md` statements incl. 004 narration frags + `020_label_placements.json`) + `stub_bleach_server.py` (copy of the stub; tries bleach-exact, then bleach-fuzzy >=0.72, then legacy units, then live agy). Per-unit log to `stub_bleach_log.jsonl` records frozen vs agy-fallback vs unmatched.
