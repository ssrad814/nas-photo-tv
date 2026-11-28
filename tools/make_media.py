"""エミュレーターでのテスト用に、本物の写真ファイル（EXIF サムネイル付き JPEG・縦向き・HEIC）を作る"""
import io, os, sys
from PIL import Image, ImageDraw
import piexif
import pillow_heif

out = sys.argv[1]
os.makedirs(out, exist_ok=True)

def picture(w, h, label):
    im = Image.new("RGB", (w, h), (40, 120, 200))
    d = ImageDraw.Draw(im)
    for i in range(0, w, 200):
        d.rectangle([i, 0, i + 100, h // 3], fill=(250, 200, 60))
    d.ellipse([w * 0.6, h * 0.5, w * 0.9, h * 0.9], fill=(230, 80, 90))
    d.text((40, h - 80), label, fill=(255, 255, 255))
    return im

def jpeg_with_exif_thumb(path, im, orientation=1, thumb_size=(160, 120)):
    t = im.copy()
    t.thumbnail(thumb_size)
    tb = io.BytesIO()
    t.save(tb, "JPEG", quality=80)
    exif = {"0th": {piexif.ImageIFD.Orientation: orientation, piexif.ImageIFD.Make: b"TestCam"},
            "Exif": {}, "GPS": {}, "1st": {piexif.ImageIFD.JPEGInterchangeFormat: 0,
                                           piexif.ImageIFD.JPEGInterchangeFormatLength: 0},
            "thumbnail": tb.getvalue()}
    im.save(path, "JPEG", quality=90, exif=piexif.dump(exif))

land = picture(4000, 3000, "landscape")
jpeg_with_exif_thumb(os.path.join(out, "landscape_exif.jpg"), land)
# 横長の画素を「90度回して表示」と記録（スマホの縦写真と同じ形）
jpeg_with_exif_thumb(os.path.join(out, "portrait_exif.jpg"), land, orientation=6)
# 大きめの埋め込みサムネイル（Android スマホの写真によくある）
jpeg_with_exif_thumb(os.path.join(out, "bigthumb.jpg"), land, thumb_size=(512, 384))
picture(3000, 2000, "no exif").save(os.path.join(out, "nothumb.jpg"), "JPEG", quality=90)
picture(1200, 800, "png").save(os.path.join(out, "image.png"))
heif = pillow_heif.from_pillow(picture(4032, 3024, "heic"))
heif.save(os.path.join(out, "photo.heic"), quality=80)
# 古いデジカメの動画サムネイル（.THM）
t = picture(160, 120, "thm")
t.save(os.path.join(out, "old.THM"), "JPEG")
print("ok")
