#!/usr/bin/env python3
"""Regenerate the four 1024x256 band test images in this folder.

Each image is four vertical bands of constant RGB code value, encoded as
8-bit AVIF. The code values are chosen on a specific transfer curve so the
app has to read them as the right number of nits:

  pq_bands_10_50_100_500.avif   PQ  codes 76/112/130/173 -> 10/50/100/500 nit
  hlg_bands_10_50_100_500.avif  HLG codes 65/127/161/228 -> 10/50/100/500 nit
  hlg_bands_100_300_600_1000.avif HLG codes 161/207/235/255 -> 100/300/600/1000 nit
  hlg_4000nit_system.avif       HLG codes 147/200/228/255 -> same codes,
                                but only if a 4000-nit system peak is assumed

Why the HLG files matter: HLG carries no metadata. The code->light mapping
only closes once a system peak is assumed, and BT.2100 nominates 1000 nit.
The 4000-nit file therefore reads 4x too dark in every player that cannot
know the author's intent - which is the point of keeping it here.

Requires Pillow with AVIF support (pip install pillow>=11) and libavif.
"""
import sys
from PIL import Image

W, H = 1024, 256

# (filename, code values for the four bands, transfer, matrix)
#   transfer: 16 = PQ, 18 = HLG (CICP, ISO/IEC 23091-2)
#   matrix:   6  = BT.2020 NCL, 9 = BT.2020 CL
IMAGES = [
    ("pq_bands_10_50_100_500.avif", [76, 112, 130, 173], 16, 6),
    ("hlg_bands_10_50_100_500.avif", [65, 127, 161, 228], 18, 9),
    ("hlg_bands_100_300_600_1000.avif", [161, 207, 235, 255], 18, 9),
    ("hlg_4000nit_system.avif", [147, 200, 228, 255], 18, 9),
]


def patch_cicp(path, primaries, transfer, matrix):
    """Rewrite the nclx colour box in place.

    Pillow writes a plain sRGB colr box. Replacing the six CICP bytes
    (primaries, transfer, matrix) plus the full-range flag is enough for
    every decoder to treat the codes as PQ or HLG - nothing else in the
    AV1 payload changes, because transfer characteristics only describe
    how to interpret the same code values.
    """
    data = bytearray(open(path, "rb").read())
    pos = data.find(b"colrnclx")
    if pos < 0:
        raise SystemExit("no nclx colour box in " + path)
    off = pos + 8
    data[off:off + 7] = (primaries.to_bytes(2, "big")
                         + transfer.to_bytes(2, "big")
                         + matrix.to_bytes(2, "big")
                         + b"\x80")  # full range
    open(path, "wb").write(data)


def build(path, codes, transfer, matrix):
    im = Image.new("RGB", (W, H))
    px = im.load()
    band = W // len(codes)
    for x in range(W):
        v = codes[min(len(codes) - 1, x // band)]
        for y in range(H):
            px[x, y] = (v, v, v)
    im.save(path, format="AVIF", quality=100, subsampling="4:4:4")
    patch_cicp(path, 9, transfer, matrix)  # primaries 9 = BT.2020


def main():
    out_dir = sys.argv[1] if len(sys.argv) > 1 else "."
    for name, codes, transfer, matrix in IMAGES:
        path = f"{out_dir}/{name}"
        build(path, codes, transfer, matrix)
        im = Image.open(path)
        got = [im.getpixel((W // 8 + i * W // 4, H // 2))[0] for i in range(4)]
        print(f"{name}: wrote codes {got} (wanted {codes}), transfer={transfer}")
        if got != codes:
            raise SystemExit("code values do not round-trip")


if __name__ == "__main__":
    main()
