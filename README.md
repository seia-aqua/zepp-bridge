# Zepp Bridge

Huawei Health のデータを Zepp Life に送る Android アプリです。
Huawei Health → (Health Sync) → Health Connect → **Zepp Bridge** → Zepp Life のクラウド、の順に流れます。

> 非公式の方法です。Zepp Life の公開されていない通信の形をまねて送ります。Zepp の規約外なので、
> アカウントが制限されるおそれがあり、Zepp 側の変更でいつ動かなくなってもおかしくありません。

## 送る項目

| 項目 | Health Connect から | Zepp Life での置き場所 | 確かさ |
|---|---|---|---|
| 歩数(1日の合計と分ごと) | StepsRecord | summary.stp.ttl と分ごとデータ | 公開ツールで送れている形 |
| 距離 | DistanceRecord | summary.stp.dis | 形は確認済み、表示は未確認 |
| 活動カロリー | ActiveCaloriesBurnedRecord | summary.stp.cal | 形は確認済み、表示は未確認 |
| 心拍(分ごと) | HeartRateRecord | data_hr | 読み取り側の公開ツールで確認した形 |
| 安静時心拍 | RestingHeartRateRecord | summary.slp.rhr | 同上 |
| 睡眠(浅い・深い・レム・目覚め) | SleepSessionRecord | summary.slp と分ごとデータ | 実際のバンドの記録に合わせた |

体重は送りません。体重は Zepp Life → openScale → Health Connect → Huawei Health の向きですでに流れているので、
逆向きにも送ると同じ計測が往復してしまいます。

## まだ分かっていないこと

- 睡眠の書き方は、実際のアカウントに残っていた昔のバンドの記録(2023年)に合わせました:
  段階の分は前日の0時から数え、分ごとの種類は眠っている分が 0x78、歩いた分が 0x60、何もない分が 0x50。
- バンドが今つながっていないアカウントで、Zepp Life の画面に出るか(テスト送信で確かめる)。
- 日本のアカウントで使うサーバー名。サインインの答えに入っていればそれを使い、なければ api-mifit.huami.com を使います。
- 歩数はあとから減らせない(増やす向きしか受け付けない)と公開ツールの作者が書いています。

アプリの「Zeppに入っているデータを解析」で、Zepp のクラウドにある実データの形を読めます。
送ったあとにこれを使うと、Zepp が中身をどう受け取ったか確かめられます。

## 作り方(APK)

Android Studio か GitHub Actions で作れます。

- **GitHub Actions:** このフォルダを GitHub の自分のリポジトリに入れると、`.github/workflows/build-apk.yml` が動いて、
  Actions の結果に `zepp-bridge-apk` が付きます。
- **パソコン:** Android Studio でこのフォルダを開いて Build → Build APK。または `./gradlew :app:assembleDebug`。
- 変換部分だけのテスト: `./gradlew -PcoreOnly=true :core:test`

## スマホでの準備

1. Health Sync で、Huawei Health → Health Connect の向きに、歩数・睡眠・心拍の同期をオンにする。
2. APK を入れて Zepp Bridge を開く。
3. 「Zepp Lifeにサインイン」。Zepp Life に入るときと同じ方法を選ぶ。
   - Xiaomi アカウント: 「Xiaomiアカウントでサインイン」。Zepp Life と同じ Xiaomi の入口(xiaomi-hm-mifit)を通り、
     Zepp アプリとしてサインインします。
   - Google: 「Googleで入る(Chromeを使う)」。Google はアプリ内の画面でのサインインを断るので、Chrome でサインインして
     ブックマークに入れた短いコードでアプリに渡します(Gadgetbridge が Zepp の鍵を取り出すのと同じ Cookie を読みます)。
   - Zepp 独自のメール・電話番号: 「Zeppのメールか電話番号でサインイン」。
   パスワードはアプリに保存しません。残すのは Zepp のトークンだけで、スマホのキーストアで暗号化します。
4. 「読み取りを許可する」で Health Connect の許可を出す(バックグラウンド読み取りも)。
5. 「データの提供元を調べる」で、Health Sync(nl.appyhapps.healthsync)が出ているか見る。
6. 「昨日のデータを見る」で中身を確かめてから、「昨日の分だけ送る(テスト)」。
7. Zepp Life を開いて昨日の歩数・睡眠・心拍を確かめる。
8. 問題なければ「自動同期をオンにする」(6時間ごとに直近の日数ぶん)。

## Zepp Life と同時に使う

Zepp は同じアプリとしては1か所しかサインインできません。Zepp Life と同じ「Zepp Life として」サインインすると、
どちらかが切れます。Zepp Bridge は Xiaomi でサインインしたあと「Zepp アプリ(com.huami.midong)として」
Zepp に入るので、Zepp Life はサインインしたまま使えます(2026年12月20日に実機で確認)。

ただし Zepp Life を使うと、Zepp Bridge のサインインのほうが切れます(どちらの入口でも同じでした)。
そこで v0.7.0 からは次の2つをしています。

- Zepp Bridge 専用の端末ID でサインインする(Zepp Life と同じ「02:00:00:00:00:00」を使わない)。
- 切れていたら、アプリの中の Web 画面に残っている Xiaomi のサインインを使って、画面を出さずに入り直す。
  Xiaomi 以外のサーバーには何も送りません。Xiaomi の記録が切れていたら、もう一度サインインが必要です。
送った分は Zepp のサーバーに入り、Zepp Life はサインインし直したときなどにサーバーから読み込みます。

## 体重(v0.9.0)

openScale で測った体重を、Health Connect から読んで Zepp Life の体重の記録に足します。

- 読むのは openScale の記録(なければ Health Sync 以外のアプリの記録)。体脂肪率が同じ時刻にあれば一緒に送ります。
- 先に Zepp の体重の記録を読み、10分以内に記録がある測定は送りません(Xiaomi の体重計から Zepp Life に入った分と重ならないように)。
- 送る形は AlexxIT/SmartScaleConnect(体重計の記録を Zepp に足すツール)の書き方にそろえ、機器の番号は Zepp にある体重計の記録からまねます。
- 設定の「体重も送る」でオフにできます。「体重だけ送る」ボタンで、体重だけを試せます。

## 睡眠の書き方(v0.8.0)

Zepp Life は送った合計値(距離・カロリー)をそのまま使わず、分ごとの記録から自分で計算し直します。
睡眠も分ごとの記録から判定するようなので、本物のバンドの夜に近づけて書いています。

- 眠っている分の「動きの強さ」は、深い睡眠とレム睡眠は 0、浅い睡眠はほとんど 0 でときどき小さく動く。
- 夜中に起きている分と、昼の動いていない分の強さは 10〜30 くらいでばらつかせる。
- 本物のバンドは夜は毎分心拍を測るので、睡眠中の心拍のすき間を、前後1時間以内の実測値で埋める。

以前あった「Zeppのページでサインイン」は、Zepp のアカウント管理ページ(データ消去・アカウント削除)に
つながったため取り除きました。

## 仕組みの出どころ

通信の形は次の公開プロジェクトの読み書きから組み立てました:
fenglizi38/Zepp-Steps-Automation、weihuiyong-coder/Zepp-Life-Steps、greymon226/Zepp-Life(docs/zepp-life-api.md)、
bentasker/zepp_to_influxdb、rounakdatta/zepp-life-mcp、micw/hacking-mifit-api、Gadgetbridge の HuamiConst。

## 構成

- `core/` 送るデータの組み立て、Zepp との通信、解析(普通の Kotlin、テストあり)
- `app/` Android の画面、Health Connect の読み取り、自動同期
