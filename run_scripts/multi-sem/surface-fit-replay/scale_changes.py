#!/usr/bin/env python3
"""
List where a block-wise run of one scale (ScaleRun.java) moved the max surface, and draw a map of it.

usage: scale_changes.py <dump file of "ScaleRun eval"> <downsampling factor of the scale in x/y> <png>

Prints the connected places where the max surface moved by more than 10 layers, largest first, with their
s0 position, so that they can be looked at in neuroglancer or replayed with Replay.java.
The png shows the archived max height field in grey (2x downsampled) and columns that moved by more than
3 layers in red.
See SURFACE_FIT_TUNING.md in the repository root.
"""
import array
import math
import struct
import sys
import zlib


def main(dump, factor, png):
    b = open(dump, "rb").read()
    w, h = struct.unpack(">II", b[:8])
    new, old = array.array("f"), array.array("f")
    new.frombytes(b[8:8 + 4 * w * h])
    old.frombytes(b[8 + 4 * w * h:])
    if sys.byteorder == "little":
        new.byteswap()
        old.byteswap()

    moved = [(not math.isnan(new[i])) and abs(new[i] - old[i]) > 10 for i in range(w * h)]
    seen = bytearray(w * h)
    places = []
    for i in range(w * h):
        if moved[i] and not seen[i]:
            stack, cells = [i], []
            seen[i] = 1
            while stack:
                j = stack.pop()
                cells.append(j)
                for k in (j - 1, j + 1, j - w, j + w):
                    if 0 <= k < w * h and moved[k] and not seen[k] and abs((k % w) - (j % w)) <= 1:
                        seen[k] = 1
                        stack.append(k)
            n = len(cells)
            places.append((n, sum(c % w for c in cells) / n, sum(c // w for c in cells) / n,
                           sum(old[c] - new[c] for c in cells) / n))
    places.sort(reverse=True)
    sizes = [p[0] for p in places]
    print("columns moved by more than 10 layers: %d in %d places (1 column: %d, 2-5: %d, 6-20: %d, >20: %d)" % (
        sum(sizes), len(places), sum(1 for s in sizes if s == 1), sum(1 for s in sizes if 2 <= s <= 5),
        sum(1 for s in sizes if 6 <= s <= 20), sum(1 for s in sizes if s > 20)))
    print("towards the top of the slab: %d places, towards the bottom: %d places" % (
        sum(1 for p in places if p[3] > 0), sum(1 for p in places if p[3] <= 0)))
    print("largest places (columns, s0 position x,y, mean move in layers, positive = towards the top):")
    for n, cx, cy, d in places[:20]:
        print("  %5d  %d,%d  %+.0f" % (n, int(cx * factor + factor / 2), int(cy * factor + factor / 2), d))

    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    width, height = w // 2, h // 2
    raw = bytearray()
    for y in range(height):
        raw.append(0)
        for x in range(width):
            i = (2 * y) * w + 2 * x
            cells = (i, i + 1, i + w, i + w + 1)
            if any(math.isnan(new[j]) for j in cells):
                raw += b"\x00\x00\x00"
            elif max(abs(new[j] - old[j]) for j in cells) > 3:
                raw += b"\xff\x28\x28"
            else:
                g = int(max(0, min(255, (old[i] - 40) * 6)))
                raw += bytes((g, g, g))
    with open(png, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)) +
                chunk(b"IDAT", zlib.compress(bytes(raw), 6)) + chunk(b"IEND", b""))
    print("wrote %s" % png)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    main(sys.argv[1], float(sys.argv[2]), sys.argv[3])
