#!/usr/bin/env python3
"""
Download the N5 blocks of an archived cost / height field run that the surface fit replay needs.

The blocks are stored unchanged in a local N5 container with a fixed layout:

  <out>/cost/s<N>             cost pyramid of the archived run
  <out>/hf/s<N>/{min,max}     height fields of the archived run
  <out>/raw/s<last>           raw data at the last scale (optional, only used for pictures)

Only what is asked for is downloaded:

  --position x,y     blocks around this s0 position at every scale (crop replay, Replay.java)
  --whole-scale N    every cost block of scale N, the archived height fields of scale N+1 (input of the fit)
                     and the archived max height field of scale N (block-wise run, ScaleRun.java / BlockCost.java)
  --crop x,y,size    every cost block of this s0 box at every scale (mini container, MiniTools.java)

Files that already exist locally are kept, so the script can be run again with more positions.
See SURFACE_FIT_TUNING.md in the repository root.
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

DEFAULT_BUCKET_URL = "https://storage.googleapis.com/janelia-spark-test/hess_wafers_60_61_export"


def http_get(url):
    """return the bytes at url, or None if there is no such object"""
    try:
        with urllib.request.urlopen(url, timeout=600) as response:
            return response.read()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def fetch(url, path):
    """download url to path unless path exists, return (path, bytes downloaded or None if absent)"""
    if os.path.exists(path):
        return path, 0
    data = http_get(url)
    if data is None:
        return path, None
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".part"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)
    return path, len(data)


def fetch_attributes(url, path):
    path, size = fetch(url, path)
    if size is None:
        sys.exit("ERROR: %s does not exist" % url)
    with open(path) as f:
        return json.load(f)


def block_range(first, last, block_size):
    return range(first // block_size, last // block_size + 1)


def all_blocks(attributes):
    """grid positions of every block of a dataset"""
    dims, block = attributes["dimensions"], attributes["blockSize"]
    grids = [range((d + b - 1) // b) for d, b in zip(dims, block)]
    positions = [[]]
    for g in grids:
        positions = [p + [i] for p in positions for i in g]
    return positions


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--bucket-url", default=DEFAULT_BUCKET_URL,
                   help="https url of the N5 container (default: %(default)s)")
    p.add_argument("--cost", required=True,
                   help="cost group of the archived run, e.g. cost_v4/old/<project>/<stack>_<date>_try6")
    p.add_argument("--heightfields", required=True,
                   help="height field group of the same run, e.g. heightfields_v4/old/<project>/<stack>_<date>_try6")
    p.add_argument("--raw", help="pixel group, e.g. render/<project>/<stack>___pixel (optional)")
    p.add_argument("--out", required=True, help="local N5 container to fill")
    p.add_argument("--first-scale", type=int, default=8, help="first (coarsest) scale of the fit (default: 8)")
    p.add_argument("--last-scale", type=int, default=1, help="last (finest) scale of the fit (default: 1)")
    p.add_argument("--position", action="append", default=[], metavar="X,Y", help="s0 position, can be repeated")
    p.add_argument("--window-x", type=int, default=450, help="half window in x around a position, s0 voxels")
    p.add_argument("--window-y", type=int, default=100, help="half window in y around a position, s0 voxels")
    p.add_argument("--margin", type=int, default=40, help="margin around the window at every scale, pixels of that scale")
    p.add_argument("--whole-scale", type=int, action="append", default=[], metavar="N", help="can be repeated")
    p.add_argument("--crop", action="append", default=[], metavar="X,Y,SIZE", help="s0 box, can be repeated")
    p.add_argument("--threads", type=int, default=8)
    args = p.parse_args()

    base = args.bucket_url.rstrip("/")
    cost_url = base + "/" + args.cost.strip("/")
    hf_url = base + "/" + args.heightfields.strip("/")
    raw_url = base + "/" + args.raw.strip("/") if args.raw else None
    out = args.out
    scales = range(args.last_scale, args.first_scale + 1)

    # attributes of every scale (small), they also tell which blocks exist
    cost_attr, hf_attr = {}, {}
    for s in scales:
        cost_attr[s] = fetch_attributes("%s/s%d/attributes.json" % (cost_url, s), "%s/cost/s%d/attributes.json" % (out, s))
        fetch_attributes("%s/s%d/attributes.json" % (hf_url, s), "%s/hf/s%d/attributes.json" % (out, s))
        hf_attr[s] = {f: fetch_attributes("%s/s%d/%s/attributes.json" % (hf_url, s, f), "%s/hf/s%d/%s/attributes.json" % (out, s, f))
                      for f in ("min", "max")}
    raw_attr = None
    if raw_url:
        raw_attr = fetch_attributes("%s/s%d/attributes.json" % (raw_url, args.last_scale),
                                    "%s/raw/s%d/attributes.json" % (out, args.last_scale))

    wanted = {}  # local path -> url

    def want_cost(s, gx, gy):
        for gz in range((cost_attr[s]["dimensions"][2] + cost_attr[s]["blockSize"][2] - 1) // cost_attr[s]["blockSize"][2]):
            wanted["%s/cost/s%d/%d/%d/%d" % (out, s, gx, gy, gz)] = "%s/s%d/%d/%d/%d" % (cost_url, s, gx, gy, gz)

    def want_hf(s, field, gx, gy):
        wanted["%s/hf/s%d/%s/%d/%d" % (out, s, field, gx, gy)] = "%s/s%d/%s/%d/%d" % (hf_url, s, field, gx, gy)

    def want_raw(s, gx, gy):
        for gz in range((raw_attr["dimensions"][2] + raw_attr["blockSize"][2] - 1) // raw_attr["blockSize"][2]):
            wanted["%s/raw/s%d/%d/%d/%d" % (out, s, gx, gy, gz)] = "%s/s%d/%d/%d/%d" % (raw_url, s, gx, gy, gz)

    def pixel_box(s, x_min, x_max, y_min, y_max, margin):
        """s0 box -> clipped pixel box at scale s, grown by margin"""
        fx, fy = cost_attr[s]["downsamplingFactors"][:2]
        dims = cost_attr[s]["dimensions"]
        return (max(0, int(x_min // fx) - margin), min(dims[0] - 1, int(x_max // fx) + margin),
                max(0, int(y_min // fy) - margin), min(dims[1] - 1, int(y_max // fy) + margin))

    # the replay always starts from the archived height fields of the first scale
    for field in ("min", "max"):
        for gx, gy in all_blocks(hf_attr[args.first_scale][field]):
            want_hf(args.first_scale, field, gx, gy)

    for position in args.position:
        x0, y0 = (int(v) for v in position.split(","))
        for s in range(args.last_scale, args.first_scale):
            xa, xb, ya, yb = pixel_box(s, x0 - args.window_x, x0 + args.window_x, y0 - args.window_y, y0 + args.window_y, args.margin)
            cb = cost_attr[s]["blockSize"]
            for gx in block_range(xa, xb, cb[0]):
                for gy in block_range(ya, yb, cb[1]):
                    want_cost(s, gx, gy)
            # archived max height field to check the replay against, the last scale is skipped because it is
            # usually stored in large blocks and adds nothing to the check
            if s > args.last_scale:
                hb = hf_attr[s]["max"]["blockSize"]
                for gx in block_range(xa, xb, hb[0]):
                    for gy in block_range(ya, yb, hb[1]):
                        want_hf(s, "max", gx, gy)
            if raw_attr and s == args.last_scale:
                rb = raw_attr["blockSize"]
                for gx in block_range(xa, xb, rb[0]):
                    for gy in block_range(ya, yb, rb[1]):
                        want_raw(s, gx, gy)

    for s in args.whole_scale:
        if not (args.last_scale <= s < args.first_scale):
            sys.exit("ERROR: --whole-scale %d must be a scale below the first scale" % s)
        for gx, gy, gz in all_blocks(cost_attr[s]):
            want_cost(s, gx, gy)
        for field in ("min", "max"):
            for gx, gy in all_blocks(hf_attr[s + 1][field]):
                want_hf(s + 1, field, gx, gy)
        for gx, gy in all_blocks(hf_attr[s]["max"]):
            want_hf(s, "max", gx, gy)

    for crop in args.crop:
        x0, y0, size = (int(v) for v in crop.split(","))
        for s in scales:
            xa, xb, ya, yb = pixel_box(s, x0, x0 + size - 1, y0, y0 + size - 1, 0)
            cb = cost_attr[s]["blockSize"]
            for gx in block_range(xa, xb, cb[0]):
                for gy in block_range(ya, yb, cb[1]):
                    want_cost(s, gx, gy)

    todo = sorted((path, url) for path, url in wanted.items() if not os.path.exists(path))
    print("%d blocks needed, %d already present, downloading %d ..." % (len(wanted), len(wanted) - len(todo), len(todo)))
    downloaded = absent = 0
    with ThreadPoolExecutor(max_workers=args.threads) as pool:
        for path, size in pool.map(lambda item: fetch(item[1], item[0]), todo):
            if size is None:
                absent += 1  # blocks without data (e.g. outside the tissue mask) are not stored in the bucket
            else:
                downloaded += size
    print("downloaded %.0f MB into %s (%d blocks do not exist in the bucket, they read as 0)" % (downloaded / 1e6, out, absent))


if __name__ == "__main__":
    main()
