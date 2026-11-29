"""Draw the ScanPress icon (assets/scanpress.ico + .png) with Pillow."""
import os

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "assets")


def draw(size: int = 512) -> Image.Image:
    s = size / 512
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([16 * s, 16 * s, 496 * s, 496 * s], radius=96 * s, fill=(31, 111, 235, 255))
    # page with folded corner
    d.polygon([(136 * s, 88 * s), (318 * s, 88 * s), (392 * s, 162 * s), (392 * s, 424 * s),
               (136 * s, 424 * s)], fill=(255, 255, 255, 255))
    d.polygon([(318 * s, 88 * s), (318 * s, 162 * s), (392 * s, 162 * s)], fill=(200, 214, 235, 255))
    for i, w in enumerate((200, 230, 180, 220, 150)):
        y = (190 + i * 40) * s
        d.rounded_rectangle([168 * s, y, (168 + w) * s, y + 16 * s], radius=8 * s, fill=(60, 70, 90, 255))
    # scan beam
    d.rectangle([96 * s, 300 * s, 432 * s, 316 * s], fill=(0, 220, 170, 255))
    return im


if __name__ == "__main__":
    os.makedirs(ASSETS, exist_ok=True)
    big = draw(512)
    big.save(os.path.join(ASSETS, "scanpress.png"))
    big.save(os.path.join(ASSETS, "scanpress.ico"),
             sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    print("icons written to", os.path.abspath(ASSETS))
