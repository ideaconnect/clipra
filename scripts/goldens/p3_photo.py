#!/usr/bin/env python3
"""Makes the photo of `ThumbnailsTest` that Android 17 only labels as sRGB when it is asked to
convert it (#532).

    python3 scripts/goldens/p3_photo.py

Writes core/engine/src/androidTest/assets/golden/photos/p3.heic: 640x320, eight flat patches, four
across and two down, in Display P3 with an ICC profile, as iPhones save photos. The second and the
third patch hold sRGB's own red and green. Needs ffmpeg with libx265 on the PATH, and writes the
HEIF boxes itself, since ffmpeg can't. The profile is made here from Display P3's published
primaries and sRGB's curve.
"""
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

# The patches in Display P3, row by row.
P3 = [
    (255, 0, 0), (234, 51, 35), (117, 251, 76), (210, 118, 55),
    (128, 128, 128), (0, 0, 255), (0, 255, 0), (200, 150, 130),
]
PATCH, WIDTH, HEIGHT = 160, 640, 320


def icc():
    """A Display P3 profile."""

    def s15(*values):
        return b"".join(struct.pack(">i", round(v * 65536)) for v in values)

    def text(s):
        s = s.encode("utf-16-be")
        return b"mluc" + struct.pack(">4xII2s2sII", 1, 12, b"en", b"US", len(s), 28) + s

    def xyz(*values):
        return b"XYZ \0\0\0\0" + s15(*values)

    curve = b"para\0\0\0\0" + struct.pack(">H2x", 3)
    curve += s15(2.4, 1 / 1.055, 0.055 / 1.055, 1 / 12.92, 0.04045)
    tags = {
        b"desc": text("Display P3"),
        b"cprt": text("CC0"),
        b"wtpt": xyz(0.9642, 1.0, 0.8249),
        b"rXYZ": xyz(0.51512, 0.24120, -0.00105),
        b"gXYZ": xyz(0.29198, 0.69225, 0.04189),
        b"bXYZ": xyz(0.15710, 0.06657, 0.78407),
        b"rTRC": curve,
        b"gTRC": curve,
        b"bTRC": curve,
    }
    table, body, start = b"", b"", 128 + 4 + 12 * len(tags)
    for kind, data in tags.items():
        data += b"\0" * (-len(data) % 4)
        table += kind + struct.pack(">II", start + len(body), len(data))
        body += data
    head = struct.pack(
        ">I4sI4s4s4s12x4s",
        start + len(body), b"\0" * 4, 0x04300000, b"mntr", b"RGB ", b"XYZ ", b"acsp",
    )
    head += b"\0" * 28 + s15(0.9642, 1.0, 0.8249)
    return head.ljust(128, b"\0") + struct.pack(">I", len(tags)) + table + body


def box(kind, *parts):
    body = b"".join(parts)
    return struct.pack(">I", len(body) + 8) + kind + body


def full(kind, version, *parts):
    return box(kind, struct.pack(">I", version << 24), *parts)


def hevc():
    """The patches as one HEVC picture: its hvcC box and its sample, out of ffmpeg's MP4."""
    rows = [
        b"".join(bytes(c) * PATCH for c in P3[row * 4:row * 4 + 4]) * PATCH for row in range(2)
    ]
    with tempfile.TemporaryDirectory() as folder:
        mp4 = Path(folder) / "p3.mp4"
        subprocess.run(
            [
                "ffmpeg", "-y", "-loglevel", "error",
                "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{WIDTH}x{HEIGHT}", "-i", "-",
                "-frames:v", "1",
                "-vf", "scale=out_color_matrix=smpte170m:out_range=full,format=yuv420p",
                "-c:v", "libx265", "-crf", "4",
                "-x265-params",
                "log-level=error:keyint=1:colorprim=smpte432:transfer=iec61966-2-1:"
                "colormatrix=smpte170m:range=full",
                "-tag:v", "hvc1", str(mp4),
            ],
            input=b"".join(rows),
            check=True,
        )
        data = mp4.read_bytes()
    at = data.index(b"hvcC") - 4
    settings = data[at:at + struct.unpack(">I", data[at:at + 4])[0]]
    at = 0
    while data[at + 4:at + 8] != b"mdat":
        at += struct.unpack(">I", data[at:at + 4])[0]
    return settings, data[at + 8:at + struct.unpack(">I", data[at:at + 4])[0]]


def main(out):
    settings, sample = hevc()
    properties = box(
        b"ipco",
        settings,
        full(b"ispe", 0, struct.pack(">II", WIDTH, HEIGHT)),
        box(b"colr", b"prof", icc()),
        full(b"pixi", 0, bytes([3, 8, 8, 8])),
    )
    uses = full(b"ipma", 0, struct.pack(">IHB", 1, 1, 4), bytes([0x81, 2, 3, 4]))

    def meta(offset):
        location = struct.pack(">BBHHHHII", 0x44, 0, 1, 1, 0, 1, offset, len(sample))
        item = full(b"infe", 2, struct.pack(">HH4s", 1, 0, b"hvc1"), b"\0")
        return full(
            b"meta",
            0,
            full(b"hdlr", 0, struct.pack(">I4s12x", 0, b"pict"), b"\0"),
            full(b"pitm", 0, struct.pack(">H", 1)),
            full(b"iloc", 0, location),
            full(b"iinf", 0, struct.pack(">H", 1), item),
            box(b"iprp", properties, uses),
        )

    kind = box(b"ftyp", b"heic", struct.pack(">I", 0), b"mif1", b"heic")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(kind + meta(len(kind) + len(meta(0)) + 8) + box(b"mdat", sample))


if __name__ == "__main__":
    root = Path(__file__).resolve().parents[2]
    default = root / "core/engine/src/androidTest/assets/golden/photos/p3.heic"
    main(Path(sys.argv[1]) if len(sys.argv) > 1 else default)
