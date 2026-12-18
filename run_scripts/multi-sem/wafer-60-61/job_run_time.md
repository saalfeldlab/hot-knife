# Job Run Time Estimate: hot-knife Steps for w61 Serial Slabs 070 to 199

Estimated time to run serial slabs 070 to 199 (130 r00 and 110 r01 stacks) through the per-stack
hot-knife steps, `51_gen_cost_and_heightfields_n5_batch.sh` to `63_gen_face_batch.sh`, on Dataproc
Serverless with a quota of about 3,000 cores.  Estimated 2026-11-18; the 51 numbers were updated
2026-12-18 from the complete w61 s070 to s199 r00 run.

## Summary

| Approach                                                          | Typical                  | Range      |
|-------------------------------------------------------------------|--------------------------|------------|
| **Stage by stage, 61 to 63 with 18 jobs at once**                 | **~96 h (4 days)**       | 94 to 103 h |
| Stage by stage, 61 to 63 with 8 jobs at once                      | ~175 h (7 days 7 h)      | 166 to 188 h |
| Every step one job at a time                                      | ~1,205 h (about 50 days) |            |
| Overlapped (61 to 63 alongside 51), not feasible, see below       | ~77 h                    |            |

51 runs as **two jobs at a time** (2 at once was clean, 4 at once failed with rateLimitExceeded),
so it takes about 32 h by itself while using only 488 of the 3,000 cores.  The r00 half of that is
done: s070 to s199 r00 finished 2026-12-18.  Running 61 to 63 jobs at the same time as 51 would use
the idle cores and save about 20 h, but more concurrent jobs risk the GCS 429 rate limit errors, so
the steps run stage by stage.

**The biggest unknown is how many 61 to 63 jobs can run at once.**  51 is only about 32 of the
hours; the rest depends on 61 to 63 concurrency.  Before planning around these numbers, try 2, then
4, then 8 jobs of 61 at once to find where the 429 errors start.  If they can only run one at a
time, larger jobs (more executors each) are the only way to speed them up.

The surface alignment passes and the final export are listed separately below, because there are no
w61 run times on Google for most of them.

The estimates do not include time to launch jobs, review, overnight gaps, failures, or reruns.
**If the heightfields change and 51 has to be rerun, the 61 to 63 steps for those stacks have to be
rerun too.**

## Stage Breakdown

These are the stage times when each step runs by itself.

| Step                            | Jobs at once (limit)          | Time per r00 stack                      | Job hours (r00 + r01) | Stage time |
|---------------------------------|-------------------------------|-----------------------------------------|-----------------------|------------|
| 51 cost and heightfields, 60 executors | 2 (rateLimitExceeded at 4: 244 cores per job) | 19.2 min (12 to 26 min, measured) | 63 | ~32 h (30 to 35 h) |
| 61 flatten, 40 executors        | 18 (cores: 164 per job)       | 1 h 38 min                              | 284                   | ~16 h      |
| 62 masked CLAHE, 40 executors   | 18 (cores)                    | 2 h 47 min                              | 484                   | ~27 h      |
| 63 faces (both), 40 executors   | 18 (cores)                    | 2 h 9 min                               | 374                   | ~21 h      |
| **Compute total**               |                               |                                         | **1,205**             | **~96 h**  |

62 is the largest step (about 40% of the core hours), then 63.  At 40 executors, 61 to 63 together
need about 187,000 core hours, compared with about 15,000 for 51 (on the premium tier, whose cores
cost more than standard ones).

| Optional step                   | Jobs at once                  | Time per stack                          | Stage time |
|---------------------------------|-------------------------------|-----------------------------------------|------------|
| 52 heightfield surface export (review only), 10 executors | many (44 cores per job) | ~6 min (s0 of w61 s070 r00) | 1 to 2 h alongside the other steps |

## Assumptions

- **51 r00 run times** were measured on 2026-12-17 and 12-18: all 130 w61 s070 to s199 r00 stacks
  ran with 60 executors on the premium tier, 12 to 26 min per stack (19.2 min on average, 41.7 job
  hours).  s070 to s169 averaged 20.5 min and s170 to s199 15 min.  A stack takes roughly 7 min plus
  4.4 min per 1000 cost tiles (s074 with 2556 tiles took 18 min, s071 with 4002 tiles took 25 min),
  and about half of the time is the cost and half the surface fit.  From the first stack starting to
  the last finishing took 25 h 42 min (s070 to s079 alone first, then 2 jobs at a time).
- **51 r01 stacks** are assumed to take 10 to 13 min each (about 21 h for 110 stacks).  That is the
  fixed ~7 min per stack plus the tile time scaled by 0.4, the ratio of the r01 and r00 pixel export
  times in the EM_recon_pipeline estimate.  There is no r01 timing yet.
- **61, 62, and 63 run times** come from the notes in each script's usage text.  Each has one r00
  timing at 40 executors.  For 62, two stacks with 80 executors took 4 h 1 min, so doubling the
  executors only partly helped and used more DCU time.  For r01, they are assumed to take 0.4 times
  as long as r00.
- 52 is from one run on 2026-11-17, in which the s0 level took about 5.5 minutes.
- **Cores per job** are 4 per executor plus the driver.  51 now uses 4 driver cores (the first scale
  of the surface fit moved from the driver to the executors), so a 60 executor job uses 244 cores.
  61 to 63 don't set the driver cores, so they use the Dataproc Serverless default of 4, which makes
  164 cores for 40 executors.
- **51 executors:** more than 60 executors don't make a 51 job faster.  Every stage has at most 240
  tasks (`spark.default.parallelism`), which 60 executors with 4 cores already run at once, and the
  stacks in a job run one after another.  A job with 375 executors was no faster.
- **51 memory:** 51 needs the premium tier (89 GB for each 4 core executor).  On the standard tier
  (26.8 GB), the s4 surface fit ran out of memory with 60 executors.
- **51 jobs at once:** 4 jobs with 60 executors at once failed with rateLimitExceeded errors (and
  earlier, 2 of 9 jobs with 50 executors did).  2 jobs at once worked: on 2026-12-17 and 12-18, two
  jobs ran together for about 16 h in total with no 429 errors, only 3 lost tasks from transient GCS
  503 and read timeout errors that Spark retried, and no slowdown (stacks took the same time with
  or without the other job running).
- **51 batch size:** a 30 stack r00 job takes about 11 h, which fits overnight and in the 24 h batch
  TTL.  The 50 stack s080 to s129 job took 17 h 48 min.  A job stops at the first stack that fails.
- **61 to 63 jobs at once:** the cores allow 18 jobs of 164 cores.  It is not known whether they hit
  the same 429 rateLimitExceeded errors.  At 8 jobs at once, 61 to 63 take about 143 h instead of
  64 h, and one at a time about 1,140 h.
- **Batch sizes** for 61 to 63 are assumed to split the stacks evenly enough that every job slot
  stays busy.
- **Order of the steps** for each stack: 51 writes the cost and heightfields, 61 flattens the pixel
  data with them, 62 runs CLAHE on the flattened data (with downsampling), and 63 extracts the top
  and bottom faces from the CLAHE output.

## Why Not Overlap the Steps

Running fifteen 164-core jobs of 61 to 63 on the ~2,500 cores that two 51 jobs leave idle would
bring the total down to about 77 h, set by 61 to 63 rather than the 32 h that 51 takes by itself.
More than 2 concurrent 51 jobs triggered GCS 429 rate limit errors, though, so this is not an option unless the 429 errors are fixed (e.g. by finding
which requests are rate limited and spreading or retrying them).

## Other Options Considered

- **3 51 jobs at once.**  2 at once was clean and 4 failed, so 3 might work, cutting the r01 stage
  from about 11 h to about 7 h.  Not tried; the saving is small next to 61 to 63.
- **More parallelism in one 51 job.**  Raising `spark.default.parallelism` (e.g. to 480 with 120
  executors) would let the cost step use more executors.  The s4 surface fit has only about 180
  tasks, so it would not speed up, and more executors writing at once may also hit the rate limit.
  Not tried.
- **More executors for 62.**  80 executors finished two stacks in 4 h 1 min (about 2 h per stack, down
  from 2 h 47 min), but used more DCU time.  If the 429 errors limit how many 61 to 63 jobs can run
  at once, larger jobs like this are the way to use the spare cores.
- **63 one face at a time.**  The 63 notes say top or bottom alone takes about half the time of both, so
  splitting the faces doesn't change the total.  It only helps if one face is needed sooner.

## Surface Alignment and Export (Not Estimated)

These steps work on a whole region's slab series and start once its faces are done.  r00 and r01 are
separate series, so they can run at the same time.

| Step                                   | Default executors or nodes         | Known run time                                                   |
|----------------------------------------|------------------------------------|------------------------------------------------------------------|
| 73 surface align pass 0                | 10 executors                       | 7 min for 90 w61 r00 slabs (70 to 159), 4 min for 4 slabs        |
| 74 passes 1 to 12 (Google)             | 20 to 70 executors, by pass        | none recorded ("??" in the script notes)                         |
| 74 passes 1 to 12 (Janelia)            | 60 to 210 nodes, by pass           | pass 4 took 48 min for 5 w61 r00 slabs with 150 nodes             |
| 76 export align view (Janelia)         | 10 nodes                           | 20 min for 90 slabs (180 faces) at scale index 4                 |
| 91 export aligned slab series (Janelia)| 200 nodes                          | 66 min for run_20251219_110000/pass03-sofima-fix2-full           |
| 99 downsample final (Janelia)          | 50 nodes                           | 8 min for run_20251219_110000/pass03-sofima-fix2-full            |

For a rough idea only: the wafer 53 production run (402 slabs, in the hot-knife CLAUDE.md) took
2 to 3 h for each of passes 1 to 3, 4 to 6 h for each of passes 4 to 7, 3 to 5 h for each of
passes 8 to 11, and about 15 h for pass 12.  That is about 50 to 70 h of passes in a row, before the
review and editing between passes.  How that compares with the w61 series (130 r00 and 110 r01 slabs, on
Google rather than the Janelia cluster) is not known, so time the first few w61 passes before planning
around these numbers.

## Not Included

- the alignment passes and final export (see above)
- `01_copy_jar.sh`, reviewing heightfields in neuroglancer or PaintHeightField, and fixing heightfields
- reruns of 51 to 63 if the heightfields change
- time to launch jobs, overnight gaps, failures, and reruns
