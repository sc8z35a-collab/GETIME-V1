# GETIME V1 (v2.1.0)

**究極ミニマリズム × 制限ゼロの自由度 × Android 17.2 最先端ネイティブ設計 × 300+件徹底監査済み品質**

POCO F7（Snapdragon 8s Gen 4 / 6.83" 1.5K 120Hz AMOLED / 480Hz タッチサンプリング / X軸リニアモーター / HyperOS 3+）および **Android 16〜17.2+（API 36〜37.2）** のハードウェア性能を極限まで解放するために設計された、100%ローカル駆動・完全無音のネイティブ・ストップウォッチ／タイムピースアプリです。

---

## v2.1.0 メガバグ監査 & 完全安定化（新規 299 件 / 独立 284 件修正）

v2.0.0 マージ後、全ソース・リソース・Manifest・ビルド設定・ProGuard を 4 領域で徹底監査し、**299件（独立284件）**のバグを全件修正しました（累計 **314件+** 修正・詳細は `BUGFIX_REPORT.md`）。

- **Core Engine & Data（79件修正）**
  - 再起動復帰時の事前稼働経過畳み込み（`savedElapsedNanos`）＋冪等復元＋`tick()` 後状態整合化＋`PRESTART` 引き継ぎ。
  - タイマー Overtime ゼロ境界（`remaining == 0L`）・稼働中 Overtime 無効化・`FINISHED` 安全再スタート・`toggleStartPause()` 完全原子化。
  - インターバル完了時スリープ超過減算・`autoContinue = false` 一時停止・セット数縮小対応・`STOPWATCH` 限定単調ラップ。
  - ストリーミング `JsonWriter`/`JsonReader` + `android.util.AtomicFile` (`fsync`) によるクラッシュ耐性チェックポイント、差分コアレス `SettingsStore`、`NaN`/`Infinity` 全防御、SQLite `LIKE ESCAPE`・相関サブクエリ・WAL 読取トランザクション、Welford 統計＆CSV/Markdown エスケープ。
- **Hardware, 120Hz SurfaceView & Custom Views（80件修正）**
  - `PerformanceManager` の完全同期・`DisplayListener` 動的ターゲット更新・`CLOCK_MONOTONIC` ADPF・アイドル時リフレッシュ固定解除。
  - `HapticEngine` の非同期専用スレッド化・`V17HapticBuilder` 分離・`envelopeEffectInfo` クランプ・`isPresetSupported`/`getPresetDuration` 準拠・リリース重複防止。
  - 直接 `ByteBuffer` 事前読込 `FontManager`、厳密解析解 `SpringPhysics`、`DisplayGuard` 自動ディムタイマー、完全ゼロアロケーション 120Hz `ChronoSurfaceView`/`ChronoDialRenderer`（`CharArray` Perf HUD・`digitRollTransition` 修正・`CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`）、マルチタッチ＆WCAG 2.1 コントラスト対応 `TactilePusherView`、バケット間引き `SparklineView`、`ComposeShader` キャッシュ `ColorPickerView`。
- **OS Integration, Services, Widget, Tile & Build（68件修正）**
  - `ChronoForegroundService` の厳密状態機械・`onTimeout()` 実装・`FINISHED` 通知デタッチ残置・`Notification.MetricStyle` API 37.0 準拠・1Hz レート制限・`ChronoAlarmScheduler`（12時間 WakeLock 浪費撤廃）・専用通知アクション4アイコン。
  - `ChronoActionReceiver`（非公開）と `BootRecoveryReceiver`（起動専用）の分離＋`goAsync()` フラッシュ。
  - レスポンシブ `RemoteViews(Map<SizeF, RemoteViews>)` ウィジェット、ライブ購読 QS タイル、回転・カットアウト・FGS 保護対応 `FloatingOverlayService`。
  - `allowBackup="false"`・Release Lint 有効化・`kotlin/*.kotlin_builtins` ＆ VCS メタデータ除去・R8 enum 保持・180° 二分割真円ベクターアイコン。
- **MainActivity, UiKit & Dialog Sheets（72件修正）**
  - `onStart`/`onStop` 描画維持（分割画面フリーズ解消）、権限復帰自動同期、全シート `WindowInsets`・不透明 `Theme.Getime.Sheet`、円形60目盛りライブプレビュー＋横画面2ペイン設定、非破壊2×3ステッパー調整、非同期検索＆200ラップ OOM 保護履歴、子ダイアログ完全追跡解放。

---

## 操作ガイド

| 操作 | 動作 |
|---|---|
| **下部2プッシャー** | 触れた瞬間 0ms で START / STOP / RESUME および LAP / RESET（停止中のみリセット可） |
| **文字盤の余白を上スワイプ** | ラップ＆スプリット高度分析シートを展開（スパークライン・統計・ペース・メモ・TXT/CSV/MDコピー） |
| **文字盤を長押し** / 上部「調整」 | オフセット・手動微調整・マイルストーン・タイマー/インターバルのステッパー調整 |
| **上部 `SW / TMR / INT`** | ストップウォッチ / タイマー / インターバル切替（切替前は自動アーカイブ保護） |
| **音量＋ / 音量−** | 物理トリガー（初期値：＋＝Start/Stop、−＝Lap、ダイアログ表示中は自動無効） |
| **上部「設定」** | 3タブ・円形ライブプレビュー連動カスタムスタジオ（1677万色・バリアブルフォント100〜900・Perf HUD） |
| **フローティング小窓** | タップ＝Start/Stop、ダブルタップ＝Lap、ドラッグ＝画面内移動＆端スナップ、長押し＝サイズ/透過調整＆閉じる |

---

## ビルド環境 & 仕様

- **ツールチェーン**: Gradle 9.9.3 / AGP 9.6 / `compileSdk = 37.2`（Android 17 QPR2） / `build-tools 37.0.0` / `platform-tools 37.0.3` / JDK 21
- **対象 OS**: `minSdk = 36`（Android 16〜17.2+ 対応） / `targetSdk = 37`
- **完全ローカル駆動**: `INTERNET` 権限ゼロ・完全無音・外部ランタイムライブラリゼロ・難読化なし

```bash
./gradlew testDebugUnitTest assembleRelease
```

- **最終ネイティブ APK**: `dist/GETIME-V1.apk`（**872 KB** / `classes.dex` 325 KB / 合計20ファイル / APK v2 署名検証済み / Release Lint 0エラー / Unit Test 15/15 PASS）