# おうちアルバム（Fire TV / Fire タブレット用）

家の NAS（Buffalo / IO-DATA など、Windows 共有＝SMB で見える NAS）に入っている写真と動画を、Fire TV Stick で見るためのアプリ。

- NAS のフォルダ構成のまま、サムネイル付きで一覧表示
- 写真：全画面表示、←→ で前後、▶❚❚ でスライドショー
- 動画：決定で再生、←→ で10秒移動
- 対応形式：写真 JPEG / PNG / HEIC（Fire OS 7 以降）/ WebP / GIF / BMP、動画 MP4 / MOV / MTS / M2TS / AVI / MKV ほか（Fire TV が再生できるコーデックに限る）
- **NAS は読み取るだけ**で、ファイルの変更・削除はしない

## Fire TV へのインストール

1. Fire TV の「設定 → マイFire TV → バージョン情報」で、機種名を 7 回押して開発者オプションを表示
2. Fire TV で「Downloader」アプリを入れ、開発者オプションの「不明ソースからのアプリ」で Downloader を許可
3. Downloader に次の URL を入力してダウンロード → インストール

```
https://github.com/ssrad814/nas-photo-tv/releases/latest/download/ouchi-album.apk
```

更新するときも同じ URL でダウンロードして上書きインストールする（設定とサムネイルは消えない）。

## Fire タブレットへのインストール

1. 設定 → セキュリティとプライバシー → 提供元不明のアプリ → 「Silk ブラウザ」をオン
2. Silk ブラウザで上と同じ URL を開いてダウンロード → インストール

タブレットでは、写真の左右スワイプで前後へ、タップで動画再生／ボタン表示（前・スライドショー・次）、右上の「≡ メニュー」で並び順などを変えられる。

## しくみ

- `main` に push すると GitHub Actions で APK をビルドし、Releases に公開する
- 署名鍵（`app/signing.keystore`）を固定しているので、上書きインストールできる
  - 個人用アプリのため鍵をリポジトリに置いている。不特定多数に配布する場合は鍵を GitHub Secrets に移すこと
- サムネイルは Fire TV 内に保存（最大約 400MB、古いものから自動削除）
