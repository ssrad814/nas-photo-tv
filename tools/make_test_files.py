"""GitHub Actions のテスト用：Samba の共有フォルダにテストファイルを作る"""
import os, sys
root = sys.argv[1]
os.makedirs(root, exist_ok=True)
def w(path, size, seed):
    p = os.path.join(root, path)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    data = bytes(((i * 31 + seed * 7) ^ (i >> 8)) & 0xFF for i in range(size))
    with open(p, "wb") as f:
        f.write(data)
w("IMG_1.jpg", 1000, 1)
w("IMG_2.JPG", 2000, 2)
w("IMG_10.JPG", 3000, 3)
w("._IMG_1.jpg", 100, 4)          # Mac の付属ファイル（表示しない）
w("a#b c.jpg", 4000, 5)           # 記号・空白入り
w("日本語の写真.HEIC", 5000, 6)
w("movie.MOV", 6000, 7)
w("MVI_0001.AVI", 7000, 8)
w("MVI_0001.THM", 800, 9)         # 動画のサムネイル
w("doc.txt", 10, 10)              # 写真・動画以外（表示しない）
w("big.mp4", 6 * 1024 * 1024 + 123, 11)
w("写真 2024/inner.jpg", 1234, 12)
w("#recycle/deleted.jpg", 10, 13)  # ごみ箱（表示しない）
w(".hidden/x.jpg", 10, 14)
print("ok")
