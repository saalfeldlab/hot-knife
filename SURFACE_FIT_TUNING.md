# Tuning the multi-sem surface fit against an archived run

How to test slope and distance parameters of the surface fit (`SparkSurfaceFit`, run through
`SparkComputeCostMultiSem` / `SparkComputeCostMultiSemBatch`) on a laptop, in seconds, before spending
hours of cluster time on a try. The tools are in `run_scripts/multi-sem/surface-fit-replay/`.

The idea: download a small part of an archived cluster run (cost pyramid and height fields), replay the fit
on it with the project's own code, first prove that the replay reproduces the archived result exactly, and
only then change parameters.

Everything below was run on 2026-12-03 for `w61_s070_r00` (try6); the numbers are given so that a rerun can be
compared. That session led to `--surfaceScaleMaxDeltaZ 6:0.3` (commit 49b50955).

## What you need to know about the fit

All of this is in `SparkSurfaceFit.java`; the method names are given so the statements can be checked.

- **Scales.** The fit runs from `--surfaceFirstScale` (8) to `--surfaceLastScale` (1). The first scale is fit in
  one piece on the driver with both surfaces in one graph cut (`initHeightFields`). Every later scale is fit
  **one block per Spark task** (`updateHeightFields(sc, ...)` -> `processBlock`), block size `--surfaceBlockSize`
  (1024,1024) plus 32 px padding.
- **Which slope at which scale** (`getMaxDeltaZ`): a scale listed in `--surfaceScaleMaxDeltaZ` uses that value,
  otherwise the first scale uses `--surfaceInitMaxDeltaZ`, the last scale `--finalMaxDeltaZ` and all others
  `--surfaceMaxDeltaZ`.
- **The slope is rounded to whole voxels and also sets the search range.** With cost downsampling factors
  `fx, fy, fz` at a scale: `step = max(1, round(fx / fz * slope))` layers between neighbouring pixels, and the
  task searches `zPadding = max(step + 2, max(5, 2 * step + 1))` layers above and below the surface of the
  previous scale. A scale cannot move the surface further than that, whatever the cost looks like.
- **Later scales fit min and max surface independently**, each in the cost flattened by the previous scale's
  surfaces, with no minimum distance between them. `--surfaceMinDistance` is only enforced at the first scale.
- **The search range is measured from the slab-wide average of the surface**, not its local height. If the
  range of the max surface reaches the top layers (cheap because of `--topLayerCost`), the max surface drops
  onto the top everywhere at once and later scales diverge to negative z.
- **Task size.** A task cuts a graph with one node per voxel of (block + padding) x (2 * zPadding). Memory and
  time grow with it. `limitFitBlockSize` halves the block size of a scale whose tasks would exceed
  `MAX_FIT_TASK_VOXELS`; that scale's height field is then stored with the smaller block size.

With cost steps of `2,2,1` (fx = 2^scale, fz = 1):

| scale | slope 0.1: step / zPadding | slope 0.3: step / zPadding |
|-------|----------------------------|----------------------------|
| s7 | 13 / 27 | 38 / 77 (collapses on an 82 layer slab) |
| s6 | 6 / 13 | 19 / 39 |
| s5 | 3 / 7 | 10 / 21 |
| s4 | 2 / 5 | 5 / 11 |
| s3 | 1 / 5 | 2 / 5 |
| s2 | 1 / 5 | 1 / 5 |
| s1 | 1 / 5 | 1 / 5 (every slope below 0.75 gives step 1) |

## Setup

- Java 8 to run (local Spark 3.4 needs it; `JAVA8_HOME`, default `/usr/libexec/java_home -v 1.8`), any JDK for
  `javac`, Maven, Python 3. No Google Cloud tools: the bucket is read over plain https.
- A work directory outside the repository for downloads and results, several GB:
  `export SURFACE_FIT_REPLAY_WORK=~/surface-fit-replay` (this is the default).
- `cd run_scripts/multi-sem/surface-fit-replay` and run `./replay.sh build`. It compiles the working tree of the
  repository, so run it again after changing `SparkSurfaceFit` or the tools.

Archived runs of a slab are kept in the bucket as `cost_v4/old/<project>/<stack>_<date>_tryN` and
`heightfields_v4/old/<project>/<stack>_<date>_tryN`. The parameters of a try are the ones in
`SparkComputeCostMultiSemBatch` at the commit named after it
(`git log --oneline -- src/main/java/org/janelia/saalfeldlab/hotknife/SparkComputeCostMultiSemBatch.java`).
Use a run whose first scale is sound: try6 and try7 are (identical results), try8 and try9 are not
(`--surfaceMinDistance 1` put the max surface onto the top layer at s8).

```bash
STACK=w61_serial_070_to_079/w61_s070_r00_gc_bc_par_cc_aso_3d_s3i
COST=cost_v4/old/${STACK}_20261130_try6
HF=heightfields_v4/old/${STACK}_20261130_try6
RAW=render/${STACK}___pixel
```

## Workflow

### 1. Fetch the blocks around a problem position

Take x and y from the `position` of a neuroglancer link (s0 voxels).

```bash
./replay.sh fetch --cost $COST --heightfields $HF --raw $RAW --position 64146,26026
```

About 320 MB per position. `--raw` is only needed for the pictures.

### 2. Replay with the slopes of the archived run - this must match

Slopes are given for every scale after the first, coarse to fine (s7,...,s1). For try6:

```bash
./replay.sh replay try6 64146 26026 0.1,0.1,0.1,0.1,0.1,0.1,0.2
```

Every line must end in `differenceToArchived=0.00` (the last scale prints `n/a`, its archived blocks are not
fetched). If it does not, stop: the slopes are not the ones of that run, the code differs from the code that
produced the run, or blocks are missing. Nothing measured after a failed check means anything.

### 3. Replay candidate settings, score and look

```bash
./replay.sh replay s6_0.3 64146 26026 0.1,0.3,0.1,0.1,0.1,0.1,0.3
./replay.sh evaluate 64146_26026 try6,s6_0.3
```

`evaluate` prints one line per label (the first label is the reference) and writes
`$SURFACE_FIT_REPLAY_WORK/replay/64146_26026.png`. Look at the picture, do not rely on the numbers alone.

Expected here: `on line` 9.7% for try6 and 99.3% for s6_0.3, `cost` 174.7 and 111.2.

- `on line`: share of the columns with a clear low-cost line (cheapest voxel in z 5..76, cost at most 110)
  where the max surface is within 3 layers of it. Whether that line is the surface you want is a judgement
  on the picture: it can also be a crack or a membrane.
- `z range` below 5 or negative: the max surface collapsed onto the top.

### 4. Check places that already work

Repeat steps 1 to 3 for a few positions where the archived surface is right. A good setting leaves them
unchanged (`moved >1` near 0%). Here, at 62748,37651 / 65088,41595 / 25069,45642, at most 0.1% of the columns
moved by more than 1 layer for 0.3 at s6.

### 5. Run the changed scale for the whole slab, block-wise

The replay uses one crop. The cluster fits blocks independently, and a wider search range changes the whole
slab, not only the position you looked at.

```bash
./replay.sh fetch --cost $COST --heightfields $HF --whole-scale 6
./replay.sh scale-fit 6 0.1 try6            # must reproduce the archived s6: moved >1 layer 0.00%
./replay.sh scale-eval 6 try6
./replay.sh scale-fit 6 0.3 s6_0.3 4 26800  # 4 tasks at once in the heap of one cluster executor
./replay.sh scale-eval 6 s6_0.3
```

`scale-fit` takes the number of tasks to run at once and the heap in MB as 4th and 5th argument (default 2 and
48000; two 1024x1024 tasks at 0.1 peaked at about 26 GB, so use `1 16000` on a smaller machine).

`scale-eval` reports how many columns moved, whether steps across fit block borders are larger than inside
blocks, whether any column collapsed, and lists the places that moved by more than 10 layers with their s0
position. Expected here for 0.3: moved >1 layer 0.38%, >10 layers 0.07% (1945 columns in 568 places), no
collapse, border steps like inside steps, stored block size 512x512.

Then look at some of the listed places at full resolution (steps 1 to 3 with their positions), large and small
ones. Here: 61594,27862 and 109113,19622 were large failures of try6 that 0.3 at s6 fixes; at 105664,28064 it
is slightly worse (the surface dips into the resin under a bump, about 90 voxels wide).

### 6. Check one task against the executor memory

The executor heap is `SPARK_EXEC_CORES * SINGLE_CORE_MB` in
`run_scripts/multi-sem/wafer-60-61/51_gen_cost_and_heightfields_n5_batch.sh` (4 x 6700 MB = 26800 MB), shared
by up to 4 tasks.

```bash
./replay.sh task 6 0 0 0.1                  # scale, block x, block y, slope [heap MB] [block size x y]
./replay.sh task 6 0 0 0.3 26800 512 512
./replay.sh task 6 0 0 0.3                  # 1024x1024 block: fails with OutOfMemoryError
```

Measured: 1024x1024 at 0.1: 34 s, about 11 GB. 512x512 at 0.3: 34 s, about 7 GB. 1024x1024 at 0.3: out of
memory at 26.8 GB, 127 s and about 30 GB with a 100 GB heap. An s7 block (1024x604, zPadding 27) took 50 s and
about 11 GB.

### 7. Run the real entry points end to end on a small crop

This checks the option parsing, the wiring and the log output of exactly what the cluster will run, using the
parameters compiled into `SparkComputeCostMultiSemBatch`. The crop is named like the bucket, so the cost is
found and only the surface fit runs. Crop origin and size must be multiples of 256, the downsampling factor of
the first scale (the example uses multiples of 4096).

```bash
./replay.sh fetch --cost $COST --heightfields $HF --crop 61440,24576,4096
./replay.sh mini-make w61_s070_r00 61440 24576
./replay.sh mini-batch w61_s070_r00
./replay.sh mini-eval w61_s070_r00 64146 26026
```

Expected: the log shows `Processing scale: 6, maxDeltaZ: 0.3`, `max step size 19, z-padding with 39px` and
`fitting with 512x512 blocks instead of 1024x1024 blocks`, and the max surface is on the line in 99.2% of
31543 columns. `./replay.sh mini-fit <SparkComputeCostMultiSem arguments>` runs other settings on the same crop
(with the try6 slopes: 8.9%). Unlike the replay, this fits the first scale itself, on the crop only, so it is
the place to try `--surfaceInitMaxDeltaZ` and `--surfaceMinDistance`, with the caveat that the slab-wide first
scale can differ.

### 8. On the cluster

The parameters are compiled into `SparkComputeCostMultiSemBatch`, so the jar has to be rebuilt and copied
(`01_copy_jar.sh`). The batch refuses to run if the height field group of the stack exists. In the driver log
check the `Processing scale` / `max step size` lines for every scale, then compare the `avg` attribute of
`s1/max` with earlier tries (78.7 for try6; 2.7 for the collapsed try8 and try9).

## Before recommending a setting

1. The replay with the archived slopes matched exactly (step 2), and so did the block-wise run (step 5).
2. The problem position improved in the picture, not only in the numbers.
3. Positions that worked did not change.
4. The whole changed scale was run block-wise; some of the moved places were looked at, including small ones.
5. No scale's zPadding comes near the slab-wide average height of the max surface (collapse).
6. One task of the changed scale fits into the executor heap with room for the tasks running beside it.
7. The real entry point ran end to end on the small crop and logged the intended value for every scale.

Say which of these were not done, and for which scales and positions.

## What was learned in the first session

- The max surface stayed on the bottom layer where the tissue edge is about 40 layers above it: at s8 and s7
  the edge is blurred and costs more than the bottom layer, from s6 on it is cheaper but outside the search
  range (13, 7, 5, ... layers at 0.1).
- `--finalMaxDeltaZ` 0.2 and 0.3 are the same setting at s1 (try6 = try7, try8 = try9).
- One `--surfaceMaxDeltaZ` for s7 to s2 only works in a narrow band (about 0.25 to 0.29): below, s6 does not
  reach the edge or only in part; at 0.30 the s7 range (77) reaches the top and the surface collapses. It also
  brings back steps of 2 and more layers at s4 and s3. Hence a slope for s6 alone.
- `--surfaceMinDistance 1` lets the max surface drop onto the top layer at the first scale.

## Limits

- The replay and the block-wise run start from the archived height fields of the coarser scale and use the
  archived slab-wide averages. A setting that changes those a lot is outside what they can tell.
- Only the changed scale was run block-wise for the whole slab; the finer scales were replayed on crops.
- The cost is taken as it is. Cost parameters (`--topLayerCost`, `--bottomLayerCost`, ...) cannot be tested this
  way, they need a new cost.
- One slab was looked at. The collapse limit depends on the slab thickness.

## Files

| file | purpose |
|------|---------|
| `replay.sh` | runs every step, `./replay.sh` without arguments prints the usage |
| `fetch_blocks.py` | downloads attributes and blocks of an archived run over https into a local N5 |
| `Replay.java` | crop replay of the scales after the first through `SparkSurfaceFit.updateHeightFields` |
| `evaluate.py` | scores and draws replayed surfaces |
| `ScaleRun.java` | one whole scale block-wise through the Spark code path, comparison with the archived run |
| `scale_changes.py` | lists and maps where a whole-scale run moved the surface |
| `BlockCost.java` | run time and memory of one fit task (`SparkSurfaceFit.processBlock`) |
| `MiniTools.java` | small crop laid out like the bucket, to run the real entry points on it |

`Replay.java` calls the private `SparkSurfaceFit.costMask` by reflection and repeats the step / zPadding
arithmetic of `updateHeightFields(sc, ...)`. If either changes in `SparkSurfaceFit`, step 2 will stop matching.
