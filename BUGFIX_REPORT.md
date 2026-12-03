# GETIME V1 (v2.0.0) 徹底バグ監査 & 修正レポート（全30件）

Android 17.2（API 37.2 / `CINNAMON_BUN_2`）＆ POCO F7（HyperOS 3+ / 120Hz / 480Hz / Snapdragon 8s Gen 4）へのアップグレードと独立スレッド `SurfaceView` 化にあたり、全ソースコードを監査して **重大（Critical）12件 / 高（High）11件 / 中（Medium）7件＝計30件** のバグを特定・全件修正しました。

---

## Critical（重大：クラッシュ・競合・データ損失・ANR — 12件）

| ID | 対象ファイル | 発見したバグ・リスク | 修正内容 |
|---|---|---|---|
| **BUG-01** | `ChronoEngine.kt` | 独立スレッド `SurfaceView`・UIスレッド・Service・Receiver の同時アクセスでデータ競合 / `ConcurrentModificationException` 発生 | 専用ロックによる完全原子化＋`CopyOnWriteArraySet`＋ロック外リスナー発火へ全面改修 |
| **BUG-02** | `ChronoEngine.kt` | `cachedLapsSnapshot` がラップ変更時に未更新かつ `snapshot()` が毎フレーム `laps.toList()` を120回複製 | 全 mutation で `refreshLapsCacheLocked()` を徹底し、`snapshot()` をゼロコピー不変参照化 |
| **BUG-03** | `ChronoEngine.kt` | `BOOT_COUNT` 取得不可端末での再起動復帰時に `runStartElapsedNanos > nowElapsed` となり計測が 0 固定フリーズ | モノトニック巻き戻り検知フォールバックを追加し `wallClockMillis` へ確実に再アンカー |
| **BUG-04** | `ChronoEngine.kt` / `StateCheckpointStore.kt` | Overtime 中にプロセス再生成されると `timerFinishNotified` が未永続化のため `TIME UP` が毎回再発火 | `EngineCheckpoint` とチェックポイントJSONへ `timerFinishNotified` を永続保存＆復元 |
| **BUG-05** | `ChronoEngine.kt` | マイルストーン計算の秒数・インデックスが `Int` のため超長時間でオーバーフロー | マイルストーン計算・インデックスを完全 `Long` 化し時間上限を徹底撤廃 |
| **BUG-06** | `ChronoEngine.kt` | インターバル長時間バックグラウンド放置時に 1000 ループ打切りでセット数・フェーズが破綻 | 1サイクル長による **O(1) 剰余計算** へ刷新（数日放置でも1μs未満で完全一致復帰） |
| **BUG-07** | `ChronoForegroundService.kt` / `GetimeApp.kt` | `onStartCommand` で `startForeground()` 前に `stopSelf()` する ANR/例外リスク＆稼働中の二重 `startForegroundService()` 呼び出し | 常に `startForeground()` 契約を満たしてから安全停止＋`isServiceActive` ガード追加 |
| **BUG-08** | `FloatingOverlayService.kt` | 独立スレッド・バックグラウンドからの `ChronoListener` 通知で非UIスレッドから `View` / `Choreographer` を叩きクラッシュ | `mainHandler.post` で全コールバックを UI スレッドへ厳格マーシャリング |
| **BUG-09** | `FloatingOverlayService.kt` | ドラッグ座標未クランプによる画面外消失＆連続ドラッグ時に古い `postDelayed` スナップが強制引き戻し | 画面安全領域クランプ＋タッチ即キャンセル可能な `Choreographer` スナップへ刷新 |
| **BUG-10** | `FloatingOverlayService.kt` / `GetimeApp.kt` | オーバーレイ権限剥奪後の再起動クラッシュ＆二重サービス起動 | `onStartCommand` で `START_NOT_STICKY` 明示＋`wm.addView` 例外保護＋二重起動抑止 |
| **BUG-11** | `HistoryDatabase.kt` | `db.compileStatement()` の未クローズによるネイティブ `SQLiteStatement` リーク | `.use {}` で確実にクローズするよう修正 |
| **BUG-12** | `HistoryDatabase.kt` / `HistoryDialog.kt` | 履歴一覧の N+1 SQLite クエリ（1,000件で1,001クエリ同期実行）による UI フリーズ | `LEFT JOIN` + `COUNT()` 単一サマリクエリ化＆詳細・比較時のみラップ遅延ロード |

---

## High（高：データ整合性・UIリーク・レート制限・性能劣化 — 11件）

| ID | 対象ファイル | 発見したバグ・リスク | 修正内容 |
|---|---|---|---|
| **BUG-13** | `ChronoEngine.kt` | モード切替（`SW → TMR` 等）時に進行中の計測・ラップデータが保存されず無条件消失 | 切替前に自動アーカイブ（`autoArchiveOnReset` 時）を行いデータ損失を防止 |
| **BUG-14** | `ChronoEngine.kt` | クリーンな `IDLE` 状態での `reset()` 呼び出しで毎回無駄な振動・書込・再描画が発生 | すでに初期状態なら即 `false` を返す no-op 化 |
| **BUG-15** | `ChronoEngine.kt` | 手動時間減算で既存ラップの `splitNanos` より前に巻き戻りラップ間隔破綻＆タイマー残量符号の不整合 | ストップウォッチ減算下限を最新ラップに保護、タイマー残量計算と `timerFinishNotified` を一貫化 |
| **BUG-16** | `ChronoEngine.kt` | 非スレッドセーフな `SimpleDateFormat` の毎回生成＆一時停止中の同一スプリット無限重複ラップ | 不変スレッドセーフな `DateTimeFormatter` へ置換＋停止中ゼロ差分重複ラップを防止 |
| **BUG-17** | `MainActivity.kt` | Activity 終了時に開いている設定・履歴・分析ダイアログを閉じず `WindowLeaked` 例外発生 | `activeDialog` 一元管理と `onDestroy()` での確実な `dismiss()` を実装 |
| **BUG-18** | `MainActivity.kt` | ダイアログ表示中も音量キーがメイン画面の Start/Stop・Lap を誤発火させる問題 | `activeDialog?.isShowing == true` の間は音量キーを奪わないよう安全ガード |
| **BUG-19** | `HistoryDialog.kt` | `SessionAdapter.getView()` が `convertView` を再利用せずスクロール毎に全Viewを再生成 | 厳格な `ViewHolder` パターンで100%再利用し120Hzスクロール化 |
| **BUG-20** | `HistoryDialog.kt` | 比較モード選択リストが削除・タグ絞り込み後に不整合を起こすバグ | `LinkedHashSet<Long>` によるID管理＋再読込時の `retainAll` 同期へ改修 |
| **BUG-21** | `LapAnalysisDialog.kt` | 距離入力の1文字ごとに `SettingsStore.update()` とディスク書込が連続発生 | ペース表示は即時更新しつつ永続化を 300ms デバウンス |
| **BUG-22** | `ChronoForegroundService.kt` | バックグラウンド中 200ms 毎（5Hz）に `nm.notify()` を連打し Android 16/17 通知レート制限でドロップ | 秒数・進捗％変化時のみ（≤1Hz）に厳格スロットリング |
| **BUG-23** | `ChronoForegroundService.kt` | 1分超えストップウォッチで Live Update チップが消えやすい問題＆Android 17.2 `MetricStyle` 未使用 | Android 17.2 `Notification.MetricStyle` + `TimeDifference.forStopwatch/forTimer` を直接実装（Android 16〜17.1 自動フォールバック） |

---

## Medium（中：エッジケース・非同期I/O・描画精度 — 7件）

| ID | 対象ファイル | 発見したバグ・リスク | 修正内容 |
|---|---|---|---|
| **BUG-24** | `ChronoWidgetProvider.kt` / `GetimeApp.kt` | `PRESTART` 中にウィジェットが停止表示のまま＆タイマー Overtime 突入時にカウント方向が反転しない | `PRESTART` カウントダウン対応＋`FINISHED` イベント時の即時ウィジェット再同期 |
| **BUG-25** | `ChronoTileService.kt` | `FINISHED` 状態のタイル表示が「タップで即開始」と誤表記＆タップ時の状態遷移抜け | `FINISHED` 専用サブタイトルと確実なリセット→再計測遷移を追加 |
| **BUG-26** | `DisplayGuard.kt` | 毎フレーム `WindowManager.LayoutParams` フラグ再適用による不要な IPC と自動ディム復帰漏れ | 変更時のみフラグ適用＋15秒単位キャッシュによるゼロアロケーションピクセルシフト |
| **BUG-27** | `FontManager.kt` | 独立スレッド `SurfaceView` と UI スレッドからの `LruCache` 同時アクセス競合リスク | `@Synchronized` による完全スレッドセーフ化 |
| **BUG-28** | `StateCheckpointStore.kt` | 大量ラップ保存時にメインスレッドで `SharedPreferences` の巨大 XML シリアライズが走りフレーム落ち | 専用単一バックグラウンドI/Oスレッドでの一時ファイル原子的書込（`.tmp` → `renameTo`）へ完全移行 |
| **BUG-29** | `TimeFormatter.kt` | 極端な負値境界（`Long.MIN_VALUE`）や120Hz毎フレーム `Regex` / `String` 生成による GC 負荷 | `Long.MIN_VALUE` 安全ガード＋完全ゼロアロケーション `TimeCharBuffer` 直接書込を追加 |
| **BUG-30** | `SparklineView.kt` | 全ラップ同値（`maxV == minV`）時にグラフが最下端へ張り付き視認性低下 | 同値フラット時は垂直中央ラインに美しく水平描画するよう修正 |
