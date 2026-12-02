# Wipe review gaps — round result

Status: DONE

## The four fixes

1. EDITOR PATH — `EditorViewModel.reRenderLocally` now calls
   `MaskWiper.wipeBubblesWithDecisions`, marks flagged units through
   the shared `WipeGate.applyUnrenderableRestored` helper (RESTORED),
   logs each flagged unit with the shared
   `WipeGate.unrenderableLogLine` line under `WIPE_UNRENDERABLE`, and
   typesets the marked list. `PagePipeline` was rewired to the same
   three helpers with byte-identical log text, so one helper serves
   both render paths with no restructuring on either side.
2. WALL INK — `WipeGate` now defines ink once, interior-only (see INK
   below), and uses that single definition in `inkCoverage`, in the
   outside-enclosure count, and in the widened ink bounding box. Added
   `wallInsideBoxMeasuresFullCoverAndWipesAsMasked`, with the wall
   inside the unit box, plus re-cut the outside-balloon fixture so the
   wall belongs to neither ink block.
3. ABSOLUTE RESIDUE — `AsMasked` now requires BOTH the 0.98 fraction
   and the absolute cap (see CAP below); above the cap the unit takes
   the widen-or-flag path. `MaskWiper` builds the enclosure map when
   any unit exceeds the cap even at full fraction, so such a unit
   widens instead of flagging for want of a map.
4. SEAM PROOF — new `WipeSeamTest` drives
   `MaskWiper.wipeBubblesWithDecisions` end to end (bitmap in, bitmap
   out, threaded letter mask, Standard tier pinned, Robolectric
   harness as in `MaskWiperReuseTest`). The editor-path seam is
   covered at the nearest exercisable point: `reRenderLocally` itself
   is private and needs a database plus files plus coroutines, so it
   cannot run in a unit test without restructuring past the allowed
   call site; the shared helper it now calls is unit-tested instead.

## Shared definitions

INK: interior ink = dark pixels in the unit box whose 4-connected dark
component (within the box) never touches the box edge; edge-touching
dark is wall or fused art, not letters.

CAP: `MAX_UNCOVERED_INK_PIXELS = 10` — AsMasked additionally requires at
most 10 uncovered interior-ink pixels, the same glyph floor
`MIN_GLYPH_PIXELS` already uses: anything larger is a glyph-scale miss,
not speckle.

## Seam plan

- `WipeSeamTest.widenedUncoveredInkIsErasedInOutput` kills the
  widen-apply loop (widen rect erase in `MaskWiper`).
- `WipeSeamTest.residueAboveCapWidensEndToEnd` kills the
  enclosure-map build condition in `MaskWiper` (map built when any
  unit exceeds the cap at full fraction); deleting the widen loop
  reddens it too.
- `WipeSeamTest.flaggedUnitKeepsPixelsBitIdentical` kills the
  unrenderable erase-clearing loop in `MaskWiper`.
- `EditorViewModelTest.unrenderableDecisionsMarkUnitsRestoredForPaint`
  (+ log-line and empty-decisions tests) pins the shared helper both
  render paths use.

## Checkpoints

- [x] Failing tests committed (`df82d2a`): 4 behavioural reds, no
  compile-error reds. The editor-path helper tests ride the
  implementation commit because the shared helper is new API and
  cannot compile before it exists.
- [x] Implementation committed (`5bb4c27`).
- [x] Touched suites green in one run (22 tests, 0 failures).

---

DONE
COMMIT: df82d2a (tests), 5bb4c27 (fix)
PROOF:
- red-before, test tree: `./gradlew :app:testDebugUnitTest --tests WipeCoverageTest --tests WipeSeamTest --tests EditorViewModelTest` → WipeCoverageTest tests=9 failures=3 (partialCoverWithInkOutsideBalloonFlagsUnrenderable expected 0.789 was 0.714; wallInsideBoxMeasuresFullCoverAndWipesAsMasked expected 1.0 was 0.835; absoluteResidueAboveCapWidens got AsMasked); WipeSeamTest tests=3 failures=1 (residueAboveCapWidensEndToEnd got AsMasked coverage=0.98125); EditorViewModelTest tests=7 failures=0
- green-after, fix tree, same command: WipeCoverageTest tests=9 failures=0; WipeSeamTest tests=3 failures=0; EditorViewModelTest tests=10 failures=0; TOTAL tests=22 failures=0 errors=0 skipped=0; BUILD SUCCESSFUL
- `git diff --check 733e1ed..HEAD` → clean; marker grep over the same range → 0 matches
INK: interior ink = dark pixels in the unit box whose 4-connected dark component (within the box) never touches the box edge
CAP: MAX_UNCOVERED_INK_PIXELS = 10, the glyph floor: anything larger is a glyph-scale miss, not speckle
SEAM:
- widenedUncoveredInkIsErasedInOutput kills the widen-apply loop
- residueAboveCapWidensEndToEnd kills the enclosure-map build condition (and the widen loop secondarily)
- flaggedUnitKeepsPixelsBitIdentical kills the unrenderable erase-clearing loop
BLOCKERS: none
CORTEX-DISPOSITION: SKIP: PM records round lesson after merge

---

## Wall-shape gate round

Follow-up: a tight detector box can clip a letter, fusing a compact
glyph to the box edge. The old edge rule read every edge-touching
dark component as wall, so such a unit wiped as masked over the
letter. The gate keeps the single ink definition but splits
edge-touching components by shape (see GATE below).

## Checkpoints

- [x] Failing tests committed by PM: WipeCoverageTest 11 tests,
  2 behavioural failures (clippedGlyphAtBoxEdgeCountsAsInkAndWidens,
  clippedGlyphCountsTowardResidueCap)
- [x] Implementation committed (`36a6a25`, ink definition only).
- [x] Touched suites green in one run (proof below).

---

DONE
COMMIT: ce1cbeb (tests), 36a6a25 (fix)
PROOF:
- green-after, `GRADLE_USER_HOME=.gradle-home JAVA_TOOL_OPTIONS="-Duser.home=.test-home" ./gradlew :app:testDebugUnitTest --tests "com.example.WipeCoverageTest" --tests "com.example.WipeSeamTest" --offline --rerun-tasks` → WipeCoverageTest tests=11 failures=0 errors=0 skipped=0; WipeSeamTest tests=3 failures=0 errors=0 skipped=0; TOTAL tests=14 failures=0 errors=0 skipped=0; BUILD SUCCESSFUL (Gradle/Maven homes staged writable inside the workdir, untracked, because the sandbox home is read-only; first attempt failed only on Robolectric's lock file before any seam test ran)
- `git diff --check ce1cbeb` → clean; marker grep over the same range → 0 matches
GATE: interior ink = dark components that are not wall-shaped; an edge-touching component is wall only when it spans >= WALL_SPAN_FRACTION (0.5) of the unit box on either axis, so compact clipped glyphs count whole and wall segments stay excluded
BLOCKERS: none
CORTEX-DISPOSITION: SKIP: PM records round lesson after merge
