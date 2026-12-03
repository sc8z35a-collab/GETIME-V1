# GETIME V1 (v2.0.0)

**究極ミニマリズム × 制限ゼロの自由度 × Android 17.2 最先端ネイティブ設計**

POCO F7（Snapdragon 8s Gen 4 / 6.83" 1.5K 120Hz AMOLED / 480Hz タッチサンプリング / X軸リニアモーター / HyperOS 3+）および **Android 16〜17.2+（API 36〜37.2）** のハードウェア性能を極限まで解放するために設計された、100%ローカル駆動・完全無音のネイティブ・ストップウォッチ／タイムピースアプリです。

---

## v2.0.0 の極限アップグレード

- **究極のミニマル画面**
  - メイン画面に表示されるのは **「上部バー」＋「時計グラフィック（60本精密目盛り・1本針・ラップ点のみ）」＋「今のカウント」＋「STOP / LAP（待機START/LAP、停止RESUME/RESET）」** だけ。ステータス文字・サブライン・ラップバー等のノイズを完全排除。
  - ラップ＆スプリット高度分析は画面余白を上スワイプするだけで即展開。
- **独立スレッド 120Hz ハードウェア `SurfaceView` + ADPF（ゲームエンジン方式）**
  - 時計盤描画を `URGENT_DISPLAY` 専用スレッドの `ChronoSurfaceView`（`lockHardwareCanvas()` + `Surface.setFrameRate(120f)`）へ完全分離し、UIスレッドの操作や通知から 1 フレームも干渉されない 120fps を実現。
  - **ADPF（`PerformanceHintManager` + `WorkDuration`）** へ UI スレッド＆独立レンダースレッドの両方を登録し、Snapdragon 8s Gen 4 へ `8.33ms` ターゲットを直接通知。
  - 120Hz 描画ループは **完全ゼロアロケーション（`CharArray` 直接描画 + 60本三角関数LUT + ゼロコピーラップキャッシュ）** で GC スタッターを完全消滅。停止時は `clearFrameRate()` + 0 FPS 休止。
  - 設定のシステムタブから **実測パフォーマンス極小 HUD（FPS / 描画μs / タッチ遅延ms / 実リフレッシュレートHz）** を任意ON可能（初期OFF）。
- **480Hz 非バッファタッチ + 2段階メカニカル触覚 + 多層120Hz物理アニメーション**
  - `requestUnbufferedDispatch(SOURCE_TOUCHSCREEN)` により OS の 8.3ms タッチバッファリングをバイパスし、POCO F7 の 480Hz タッチ割り込みを直受け＋`MotionEvent.eventTimeNanos` 遅延相殺。
  - **Android 17.2 `VibrationEffect.Builder` + `Envelope` + `Preset`** による2段階物理スイッチ触覚（押下時の機械式エンゲージメント＋指を離した瞬間のバネ戻りマイクロクリック）。
  - 弾性反発スプリング（沈み込み→オーバーシュート戻り）、多層ショックウェーブ・リップル、外周ベゼル締まり、時計盤への機械的反動キック連動。
- **Android 17.2 最先端 OS 統合 & 超シンプル再設計 UI**
  - **Android 17.2 `Notification.MetricStyle` + `TimeDifference.forStopwatch/forTimer`** による次世代 Live Updates & Hyper Island 対応（Android 16〜17.1 自動フォールバック）。
  - 設定スタジオは上部ライブプレビュー＋**`見た目 / 操作・触覚 / システム` の3タブ＋上級折りたたみ**へ刷新。調整画面はテキスト入力を廃止した**特大デジタル＋`−`/`＋`ステッパー＆プリセット**へ刷新。
- **徹底バグ監査 & 全30件修正**
  - 重大（Critical）12件を含む合計 **30件** のバグを洗い出して全件修正（詳細は `BUGFIX_REPORT.md` を参照）。

---

## 操作ガイド

| 操作 | 動作 |
|---|---|
| **下部2プッシャー** | 触れた瞬間 0ms で START / STOP / RESUME および LAP / RESET（停止中のみリセット可） |
| **文字盤の余白を上スワイプ** | ラップ＆スプリット高度分析シートを展開（スパークライン・統計・ペース・メモ・TXT/CSV/MDコピー） |
| **文字盤を長押し** / 上部「調整」 | オフセット・手動微調整・マイルストーン・タイマー/インターバルのステッパー調整 |
| **上部 `SW / TMR / INT`** | ストップウォッチ / タイマー / インターバル切替（切替前は自動アーカイブ保護） |
| **音量＋ / 音量−** | 物理トリガー（初期値：＋＝Start/Stop、−＝Lap、ダイアログ表示中は自動無効） |
| **上部「設定」** | 3タブ・ライブプレビュー連動カスタムスタジオ（1677万色・バリアブルフォント100〜900・Perf HUD） |
| **フローティング小窓** | タップ＝Start/Stop、ダブルタップ＝Lap、ドラッグ＝画面内移動＆端スナップ、長押し＝サイズ/透過調整＆閉じる |

---

## ビルド環境 & 仕様

- **ツールチェーン**: Gradle 9.9.3 / AGP 9.6 / `compileSdk = 37.2`（Android 17 QPR2） / `build-tools 37.0.0` / `platform-tools 37.0.3` / JDK 21
- **対象 OS**: `minSdk = 36`（Android 16〜17.2+ 対応） / `targetSdk = 37`
- **完全ローカル駆動**: `INTERNET` 権限ゼロ・完全無音・外部ランタイムライブラリゼロ・難読化なし

```bash
./gradlew testDebugUnitTest assembleRelease
```

- **最終ネイティブ APK**: `dist/GETIME-V1.apk`（**791 KB** / `classes.dex` 238 KB / 合計18ファイル / APK v2 署名検証済み）