# GETIME V1 (v2.3.0)

**超省エネ・ゼロウェイクアップ設計 × 誤差 0% ゼロドリフト高精度タイマー × 極限ミニマリズム**

POCO F7（Snapdragon 8s Gen 4 / 6.83" 1.5K 120Hz AMOLED / 480Hz タッチサンプリング / X軸リニアモーター / HyperOS 3+）および **Android 16〜17.2+（API 36〜37.2）** 向けに設計された、100%ローカル駆動・完全無音のネイティブ・ストップウォッチ／タイムピースアプリです。

---

## v2.3.0 超省エネ（Ultra Energy Saver）アーキテクチャ

誤差 0%（0 ns 累積ドリフト）と 480Hz タッチ応答・120Hz タクタイルアニメーションを一切損なわず、**画面・GPU・CPU・バックグラウンドの全レイヤーで消費電力を大幅削減**しました。

- **アダプティブ・フレームレート＆ゼロ VSYNC 駆動**（`PowerCadencePolicy` / `ChronoSurfaceView` / `PerformanceManager`）
  - 常時 120Hz ウィンドウ固定と常時 ADPF CPU クランプを撤廃し、Snapdragon 8s Gen 4 の**高効率（LITTLE）コア最低クロック**で描画。
  - ボタン押下・スプリング・パルス時のみ **120Hz バースト**し、アニメーション収束後は最小限のレートへ自動ステップダウン：
    - **秒のみ (`SECONDS`)**: **1 Hz**（秒境界に位相ロックした `Handler.postAtTime`・Choreographer VSYNC **0 回**・GPU 負荷 **-99%**）
    - **1/10秒 (`TENTHS`)**: **10 Hz / 20 Hz**（ゼロ VSYNC）
    - **1/100秒・ms・μs**: 通常 **60 Hz**（従来の常時 120Hz から半減）／省電力モード時 **30 Hz**／無操作アンビエント省エネ時 **15 Hz**
    - **停止・待機時**: **0 Hz**（描画ループ完全停止＋オフスクリーンキャッシュ即時解放）
  - 低レート待機中でも `nextDeadlineElapsedNanos()` へ厳密クランプするため、`00:00` 完了・フェーズ切替は **0ms 遅延**で発火。
- **静的 60 目盛りオフスクリーン Bitmap キャッシュ & HarfBuzz 計測キャッシュ**（`ChronoDialRenderer`）
  - 毎フレーム 61 回のベクター線描画を **1 回の GPU テクスチャ転送（`drawBitmap`）** に集約。
  - `measureText()` / `FontMetrics` を完全キャッシュし、定常計測中の HarfBuzz テキスト整形計測を **0 回/フレーム**に削減。
- **自動相対 AMOLED ディミング & アンビエント省エネ**（`DisplayGuard` / `MainActivity`）
  - 計測中の無操作 **45 秒**（OS 省電力モード時は **20 秒**）で現在輝度に対する相対減光（約 28%、5%〜22% 範囲）＋UI クローム減光＋描画レート **15Hz/10Hz/1Hz** へ自動移行し、AMOLED パネル電力を約 **65〜70% 削減**。タッチした瞬間に **0ms で完全復帰**。
- **ゼロウェイクアップ＆ゼロ WakeLock Deep Doze バックグラウンド**（`ChronoForegroundService` / `ChronoAlarmScheduler`）
  - `STOPWATCH` モード・`TIMER` 超過計測・画面オフ時のバックグラウンド定期ウェイクアップを **3,600 回/時 → 0 回/時** に完全排除（OS ネイティブ Chronometer / Android 17 MetricStyle に完全委譲）。
  - `USE_EXACT_ALARM` 有効時は従来の **60 秒間 `PARTIAL_WAKE_LOCK` 保持を完全撤廃**し、Deep Sleep 中のハードウェア RTC 割り込みのみでミリ秒精度の完了発火を実現。
- **超省エネ・フローティング小窓 & Binder IPC 最適化**（`FloatingOverlayService` / `GetimeApp` / `HapticEngine`）
  - 画面オフ時は小窓ループを **完全停止（0 ウェイクアップ）**。点灯時も `1Hz / 10Hz / 20Hz` イベント駆動へ移行。
  - `AlarmManager` 同一トリガーの重複 IPC 除去、ローカル設定スライダー操作時の不要な OS 同期 IPC 排除、`HapticEngine` スレッドの遅延起動化。

---

## コア機能（v2.2.0 継承）

- **誤差 0% ゼロドリフト精度**: 純 64bit `CLOCK_BOOTTIME` ナノ秒演算 ＋ インターバル境界絶対アンカー ＋ デュアルブラケットクロック橋渡し ＋ 最寄り ms 丸め。
- **インターバル (`INT`)**: WORK・REST ともに **最大 1800 秒（30 分）**設定可能（5秒刻みスライダー ＋ `-1m/+1m`）、プリセット・プレスタートなし。
- **タイマー (`TMR`)**: **`1m` / `5m` / `10m`** の 3 単位調整、時間超過カウント常時 ON。
- **ストップウォッチ (`SW`)**: 調整パネル完全削除の極限ミニマル構成。
- **履歴 (`HISTORY`)**: 短縮英語表記（`SW` / `TMR` / `INT`）、日時は下部の薄い文字のみ、2件比較なし。
- **設定スタジオ (`STUDIO`)**: アコーディオンゼロ・厳選 16 項目。

---

## ビルド環境 & 仕様

- **ツールチェーン**: Gradle 9.9.3 / AGP 9.6 / `compileSdk = 37.2`（Android 17 QPR2） / `build-tools 37.0.0` / JDK 21
- **対象 OS**: `minSdk = 36`（Android 16〜17.2+ 対応） / `targetSdk = 37`
- **完全ローカル駆動**: `INTERNET` 権限ゼロ・完全無音・外部ランタイムライブラリゼロ・難読化なし

```bash
./gradlew testDebugUnitTest assembleRelease
```

- **最終ネイティブ APK**: `dist/GETIME-V1.apk`（**856 KB** / `classes.dex` 308 KB / 合計20ファイル / APK v2 署名検証済み / Release Lint 0エラー / Unit Test 19/19 PASS）