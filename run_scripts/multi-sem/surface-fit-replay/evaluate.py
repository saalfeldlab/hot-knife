#!/usr/bin/env python3
"""
Score and draw the surfaces Replay.java wrote for one or more positions.

usage: evaluate.py <dir> <positions> <labels> [<panel labels>]

  dir            directory with the files <position>.<label>.{hf2d,cost3d,rawxz}.bin
  positions      comma separated position names
  labels         comma separated labels, the first one is the reference (the archived settings)
  panel labels   labels to draw, top to bottom (default: all)

For every position and label it prints, over the window around the position at the last scale:

  moved >1 / >3   share of columns whose max surface differs from the reference by more than 1 / 3 layers
  largest move    largest difference to the reference in layers
  on line         share of the columns that have a clear low-cost line inside the slab where the max surface
                  is within 3 layers of that line.  The line is the cheapest voxel of the column in z 5..76,
                  it counts as clear if its cost is at most 110.
  cost            mean cost under the max surface
  z range         lowest and highest z of the max surface (below 5 or negative means it collapsed onto the top)

and writes <dir>/<position>.png: the x-z slice through the position, one panel per label, with the raw data
in grey (the cost if no raw data was fetched), low-cost voxels in blue, the reference surface in magenta and
the surface of the label in green.  z is stretched 4x, 1 pixel is 1 s0 voxel in x.
See SURFACE_FIT_TUNING.md in the repository root.
"""
import array
import os
import struct
import sys
import zlib

LINE_MAX_COST = 110
LINE_Z_MIN, LINE_Z_MAX = 5, 76


def write_png(path, w, h, rgb):
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        raw += rgb[y * w * 3:(y + 1) * w * 3]
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) +
                chunk(b"IDAT", zlib.compress(bytes(raw), 6)) + chunk(b"IEND", b""))


def load_hf(path):
    b = open(path, "rb").read()
    w, h = struct.unpack(">II", b[:8])
    a = array.array("f")
    a.frombytes(b[8:])
    if sys.byteorder == "little":
        a.byteswap()
    return w, h, a


def load_cost(path):
    b = open(path, "rb").read()
    w, h, nz = struct.unpack(">III", b[:12])
    return w, h, nz, b[12:]


def load_raw(path):
    if not os.path.exists(path):
        return None
    b = open(path, "rb").read()
    w, nz = struct.unpack(">II", b[:8])
    data = b[8:]
    return (w, nz, data) if any(data) else None


def main(directory, positions, labels, panel_labels):
    reference = labels[0]
    for pos in positions:
        w, h, nz, cost = load_cost(os.path.join(directory, "%s.%s.cost3d.bin" % (pos, reference)))
        plane = w * h
        line = [None] * plane
        for c in range(plane):
            col = cost[c::plane]
            z = min(range(LINE_Z_MIN, min(nz, LINE_Z_MAX + 1)), key=lambda k: col[k])
            if col[z] <= LINE_MAX_COST:
                line[c] = z
        with_line = [c for c in range(plane) if line[c] is not None]
        fields = {label: load_hf(os.path.join(directory, "%s.%s.hf2d.bin" % (pos, label)))[2] for label in labels}
        ref = fields[reference]
        print("\n=== %s: %d x %d columns, %d (%.0f%%) with a clear low-cost line; reference: %s" % (
            pos, w, h, len(with_line), 100.0 * len(with_line) / plane, reference))
        print("%-14s | %-17s | %-12s | %-8s | %-6s | %s" % ("label", "moved >1 / >3", "largest move", "on line", "cost", "z range"))
        for label in labels:
            a = fields[label]
            moved1 = sum(1 for c in range(plane) if abs(a[c] - ref[c]) > 1)
            moved3 = sum(1 for c in range(plane) if abs(a[c] - ref[c]) > 3)
            largest = max(abs(a[c] - ref[c]) for c in range(plane))
            on_line = sum(1 for c in with_line if abs(a[c] - line[c]) <= 3)
            mean_cost = sum(cost[min(nz - 1, max(0, int(round(a[c])))) * plane + c] for c in range(plane)) / plane
            print("%-14s | %6.1f%% / %6.1f%% | %12.1f | %7.1f%% | %6.1f | %.1f..%.1f" % (
                label, 100.0 * moved1 / plane, 100.0 * moved3 / plane, largest,
                100.0 * on_line / max(1, len(with_line)), mean_cost, min(a), max(a)))

        raw = load_raw(os.path.join(directory, "%s.%s.rawxz.bin" % (pos, reference)))
        row = h // 2
        zs, xs = 4, 2
        width, panel_height, gap = w * xs, nz * zs, 8
        height = len(panel_labels) * (panel_height + gap)
        img = bytearray(width * height * 3)
        if raw:
            lo, hi = min(raw[2]), max(raw[2])
        for k, label in enumerate(panel_labels):
            a = fields[label]
            y0 = k * (panel_height + gap)
            for i in range(w):
                for z in range(nz):
                    c = cost[z * plane + row * w + i]
                    g = int(255.0 * (raw[2][z * raw[0] + i] - lo) / max(1, hi - lo)) if raw else int(60 + 0.6 * c)
                    px = bytes((int(g * 0.35), int(g * 0.55 + 40), 255)) if c <= LINE_MAX_COST else bytes((g, g, g))
                    for dy in range(zs):
                        for dx in range(xs):
                            o = ((y0 + z * zs + dy) * width + i * xs + dx) * 3
                            img[o:o + 3] = px
                for value, colour in ((ref[row * w + i], b"\xff\x30\xff"), (a[row * w + i], b"\x20\xff\x20")):
                    if -1 < value < nz + 0.5:
                        yy = y0 + int(round(value * zs + zs / 2.0))
                        for t in (0, 1):
                            for dx in range(xs):
                                if y0 <= yy + t < y0 + panel_height:
                                    o = ((yy + t) * width + i * xs + dx) * 3
                                    img[o:o + 3] = colour
        png = os.path.join(directory, "%s.png" % pos)
        write_png(png, width, height, bytes(img))
        print("wrote %s (panels top to bottom: %s)" % (png, ", ".join(panel_labels)))


if __name__ == "__main__":
    if len(sys.argv) < 4:
        sys.exit(__doc__)
    all_labels = sys.argv[3].split(",")
    main(sys.argv[1], sys.argv[2].split(","), all_labels, sys.argv[4].split(",") if len(sys.argv) > 4 else all_labels)
