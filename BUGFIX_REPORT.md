# GETIME V1 メガバグ監査 & 完全修正レポート（v2.1.0 新規299件 / 独立284件＋v2.0.0 30件）

v2.0.0 マージ後、全ソースコード・リソース・Manifest・ビルド設定・ProGuard ルールを対象に 4 専門領域（Core/Data・Hardware/Renderer・OS/System・UI/Activity）で徹底監査を実施し、**合計 299 件の不具合（クロスレイヤー重複除外後の独立バグ 284 件）**をすべて実コードで確認・修正しました。

| 監査カテゴリ | 対象ファイル群 | 発見・修正件数 |
|---|---|---:|
| **1. Core Engine & Data** (`CORE-01`..`CORE-79`) | `ChronoEngine`, `LapAnalyzer`, `Models`, `TimeFormatter`, `HistoryDatabase`, `SettingsStore`, `StateCheckpointStore` | **79 件** |
| **2. Hardware, 120Hz Renderer & Custom Views** (`HW-01`..`HW-80`) | `PerformanceManager`, `HapticEngine`, `V17HapticBuilder`, `FontManager`, `DisplayGuard`, `SpringPhysics`, `ChronoDialRenderer`, `ChronoSurfaceView`, `ChronoDialView`, `TactilePusherView`, `SparklineView`, `ColorPickerView` | **80 件** |
| **3. OS Integration, Services, Widget, Tile & Build** (`OS-01`..`OS-68`) | `GetimeApp`, `ChronoForegroundService`, `NotificationApiHelper`, `ChronoAlarmScheduler`, `ChronoActionReceiver`, `BootRecoveryReceiver`, `ChronoTileService`, `ChronoWidgetProvider`, `FloatingOverlayService`, `AndroidManifest`, `build.gradle.kts`, `proguard-rules.pro`, `res/**` | **68 件** |
| **4. MainActivity, UiKit & Dialog Sheets** (`UI-001`..`UI-072`) | `MainActivity`, `UiKit`, `SettingsDialog`, `TimeAdjustDialog`, `LapAnalysisDialog`, `HistoryDialog` | **72 件** |
| **v2.1.0 メガ監査 合計** | 全ソース・リソース・ビルド設定 | **299 件（独立 284 件）** |

---

## 1. Core Engine, Math, Formatter & Data Persistence（`CORE-01` .. `CORE-79`：79件）

### `ChronoEngine.kt`（36件）
- **CORE-01 [Critical]**: 再起動復帰時に保存前の稼働/停止経過（`savedElapsedNanos - runStartElapsedNanos`）が欠落し、ラップ1スプリットより前に逆行するバグ → `EngineCheckpoint.savedElapsedNanos` を永続化し、再起動壁時計差分加算前に事前差分を正確に畳み込み。
- **CORE-02 [High]**: `restoreFromCheckpoint()` が `tick()` 前の古い `RUNNING` スナップショットと `active=true` を返却し、終了済みタイマーの FGS を蘇生するバグ → ロック内で `reconcileTickLocked()` を先に完了させてから最終スナップショットと `active` を算出し1回だけ通知。
- **CORE-03 [Critical]**: `restoreFromCheckpoint()` が非冪等で、遅延 `BOOT_COMPLETED` により動作中エンジン状態がディスクの古い状態で上書きされるバグ → `checkpointRestored` フラグで厳格に冪等化。
- **CORE-04 [High]**: 再起動検知の `clockRewound` が `savedElapsedNanos`・`intervalPhaseStartElapsedNanos`・`PRESTART` 60秒余白を見落とすバグ → 全タイムスタンプ軸と `savedElapsedNanos > nowElapsed` を統合判定。
- **CORE-05 [High]**: `savedWallClockMillis <= 0` のときに壁時計差分が約56年分加算・`Long` オーバーフローするバグ → `savedWallClockMillis > 0L && nowWall > savedWallClockMillis` ガード＋飽和乗算 `saturatingMul`。
- **CORE-06 [Medium]**: `PRESTART` 中の再起動でプリスタート後の経過壁時計が消失し、`prestartEndElapsedNanos`/`lastPrestartWholeSec` が汚れ、`START` イベントが欠落するバグ → 保存時残余プリスタート時間を算出し残余超過分を正確に `RUNNING` へ引き継ぎ＋`START` 発火。
- **CORE-07 [Medium]**: NTP 同期前の起動時壁時計逆行で `savedWallClockMillis` が未来から過去へ上書きされるバグ → 逆行時は元の `savedWallClockMillis` を保持。
- **CORE-08 [Critical]**: `RunState.FINISHED` で `start()`/`resume()` を呼ぶと `else` 分岐に落ちて破損状態のまま再開するバグ → `FINISHED` 時は確実にクリーンリセット＋新規開始する専用分岐へ修正。
- **CORE-09 [High]**: `toggleStartPause()` のロック外状態参照による TOCTOU 競合と `FINISHED` 再開の非原子性 → 単一 `synchronized(lock)` 内で `reconcileTickLocked()` 後に原子切替。
- **CORE-10 [High]**: `timerAllowOvertime=true` でちょうど `remaining == 0L` 通過時、`isOvertime` が `false` のまま唯一の `stateChanged` が発火し Widget/Live Updates が Overtime に切り替わらないバグ → `remaining == 0L && timerFinishNotified && settings.timerAllowOvertime` で即 `isOvertime = true`。
- **CORE-11 [High]**: Overtime 実行中に `timerAllowOvertime` を OFF にしても `!timerFinishNotified` 済みのため永久に終了しないバグ → `!settings.timerAllowOvertime && remaining <= 0L` は既通知でも即 `FINISHED` 遷移。
- **CORE-12 [Medium]**: `timerAllowOvertime == false` でも `tick()` 前 `snapshotLocked()` が負値・`isOvertime=true` を返すバグ → 非 Overtime 時は `remaining.coerceAtLeast(0L)` と `isOvertime=false` を保証。
- **CORE-13 [High]**: `TIMER` `IDLE` 中の `adjustTimeNanos()` が `start()` で破棄されリセット不能になるバグ → `hasCustomIdleTimerDuration` を永続化し `start()` で保持・`reset()` で解除。
- **CORE-14 [High]**: `pauseStartElapsedNanos` が再開時に未クリア（`0L` 番兵）のため、`FINISHED -> PAUSED` 補正時に膨大な偽ダウンタイムが発生し `clock==0L` でも破綻するバグ → `-1L` (`UNSET_TIMESTAMP`) 番兵へ全面統一。
- **CORE-15 [Medium]**: 非 Overtime タイマー `PAUSED` 中のマイナス補正が負値 Overtime に突入したまま `PAUSED` になるバグ → `<= 0L` で `0L` クランプ＆`FINISHED` 遷移。
- **CORE-16 [High]**: `INTERVAL` の `adjustTimeNanos()` が `IDLE` 編集破棄・`FINISHED` 無反応・`accumulatedNanos` 非同期・`Long.MIN_VALUE` オーバーフローを起こすバグ → 状態別整合補正＋飽和演算へ修正。
- **CORE-17 [Medium]**: `adjustTimeNanos()` の `Long` オーバーフローと `startOffsetSeconds > 0` 時の不要な `IDLE -> PAUSED` 遷移 → `saturatingAdd/Sub` と `expectedIdleAcc` 比較を導入。
- **CORE-18 [Critical]**: `advanceIntervalO1Locked()` の `FINISHED` 遷移時に完了後の長時間スリープ超過分が `accumulatedNanos` に混入し履歴を汚染するバグ → 完了境界までの厳密超過分 `overshoot` を減算。
- **CORE-19 [Medium]**: `IntervalConfig.autoContinue == false` が完全無視されていたバグ → フェーズ境界で超過分を除いて次フェーズ先頭 `PAUSED` へ停止する実装を追加。
- **CORE-20 [Medium]**: 実行中に `totalSets` を現在セット未満へ減らすと `10/8` のように超過走行するバグ＆`workNs + phaseElapsed` オーバーフロー → `intervalCurrentSet > cfg.totalSets` で即完了＋飽和加算。
- **CORE-21 [Medium]**: `INTERVAL` の `snapshotLocked()` が `IDLE` 時に `workSeconds` 未クランプ、`restSeconds==0` で偽1秒残量を返すバグ → 1秒クランプ＆0秒レスト時は `0L` 返却。
- **CORE-22 [High]**: `recordLap()` が `STOPWATCH` 以外（`TIMER`/`INTERVAL`）でもラップを記録できてしまうバグ → `mode != AppMode.STOPWATCH` を拒否。
- **CORE-23 [High]**: 480Hz タッチ遅延相殺で直前ラップより過去の `splitNanos` や、`PAUSED` 0秒時の偽ラップ#1 が記録可能だったバグ → 単調増加下限 `maxOf(rawSplit, prevSplit)` と停止中0秒拒否を追加。
- **CORE-24 [Medium]**: `pauseInternalLocked()` の遅延相殺で `accumulatedNanos` が最新ラップ `splitNanos` より前で停止するバグ → `maxOf(accumulatedNanos, lastLapSplit)` 保証。
- **CORE-25 [Medium]**: マイルストーン発火時にチェックポイント未保存のためプロセス再起動で重複発火するバグ → 発火時 `saveCheckpointLocked()` を実行。
- **CORE-26 [Medium]**: 定期マイルストーンとカスタムマイルストーンの同時到達で `firedLabel` が上書き消失＆`targetSec <= 0` が発火するバグ → 全到達マイルストーンを `pendingEvents` へ列挙＆正値フィルタ。
- **CORE-27 [High]**: 実行中の `milestone.intervalSeconds` / `enabled` 変更で `lastMilestoneIndex` が古いまま取りこぼし・誤発火するバグ → `onSettingsChanged()` および `reconcileTickLocked()` で自動再基準化。
- **CORE-28 [Medium]**: コンストラクタが永続化済み `startOffsetSeconds`/`timerDurationSeconds` を無視し、`IDLE -> start()` 時に非ストップウォッチの残留 `accumulatedNanos` を引きずるバグ → `init` 初期化＋非ストップウォッチ開始時 `0L` リセット。
- **CORE-29 [High]**: `startOffsetSeconds > 0` の未開始 `IDLE`/`PRESTART` ストップウォッチがモード切替・リセット時に誤って履歴アーカイブされるバグ → `hasArchivableWorkLocked()` で実計測のみアーカイブ。
- **CORE-30 [High]**: `saveCheckpointLocked()` が `IDLE` で常にチェックポイント削除し、選択した `TIMER`/`INTERVAL` モードが再起動で消えるバグ → `STOPWATCH` 初期状態のみ `clear()`。
- **CORE-31 [High]**: `synchronized(lock)` 内で同期 SQLite `insertSession()` を実行し 120Hz `tick()` をブロックするバグ → ロック内では `SessionRecord` 生成のみ、DB書込はロック外＋専用 `archiveExecutor` 非同期化。
- **CORE-32 [Medium]**: `archiveCurrentSession()` が SQLite `-1L` を成功扱い・`title/tag` 未トリム・`Locale.US` 未指定・`Instant.ofEpochMilli` 範囲外未保護 → 全件修正。
- **CORE-33 [Medium]**: 秒→ナノ秒変換・経過加算の unchecked `Long` オーバーフロー → `saturatingMul`/`saturatingAdd`/`saturatingSub` を徹底。
- **CORE-34 [Medium]**: `PRESTART` の `!=` 判定重複ティック・`rem + 1e9 - 1` オーバーフロー・実行中 `prestartSeconds` 変更で進捗破綻 → `prestartDurationNanos` 固定化・`<` 単調判定・オーバーフロー安全切上げ式。
- **CORE-35 [High]**: マルチスレッド間のリスナー通知順序逆転と1リスナー例外による後続リスナー停止・レンダースレッドクラッシュ → 単調 `stateSeq` + `notifyLock` 順序保証＋個別 `try/catch` 隔離。
- **CORE-36 [Medium]**: `computeZeroElapsedRealtimeMillis()` の二重切捨て 1ms ドリフト・`Long.MIN_VALUE` 符号反転・`syncModeConfigFromSettings()` 未保存・`updateLapNote()` 同一メモ無駄書込 → 単一スナップショット `Math.floorDiv` 計算・保存追加・no-op 早期リターン。

### `LapAnalyzer.kt`（10件）
- **CORE-37 [Medium]**: 全ラップ同値時に Lap #1 が最速かつ最遅扱いされるバグ → `bestVal != worstVal` 時のみ最速/最遅インデックス付与。
- **CORE-38 [Medium]**: 偶数中央値 `(a + b) / 2L` の `Long` オーバーフロー → `a + (b - a) / 2L` へ修正。
- **CORE-39 [Medium]**: 平均・標準偏差の 53bit `Double` 桁落ち＆切捨て誤差 → Welford オンラインアルゴリズム＋`roundToLong()` へ刷新。
- **CORE-40 [Medium]**: `totalSplitNanos` の末尾前提＆`List<Long>` ボクシングソート → `LongArray`＋`Arrays.sort`＋`maxSplit` 集計。
- **CORE-41 [High]**: CSV 出力で `title` 内の `"` 未エスケープによる列崩壊 → `escapeCsvCell()` を全テキスト列へ適用。
- **CORE-42 [High]**: CSV セル先頭 `= + - @` によるスプレッドシート数式インジェクション → 先頭 `'` 無害化＋引用符ラップ。
- **CORE-43 [Medium]**: Markdown 出力で `|`・改行・`` ` `` により表や見出しが崩れるバグ → `escapeMarkdownInline()` で完全エスケープ。
- **CORE-44 [Medium]**: 1ラップ時に PLAIN 出力が偽 `#1` 最速/最遅を出力・`Infinity` 距離出力 → `bestLapIndex > 0` 条件化＆`distanceMeters.isFinite()` ガード。
- **CORE-45 [Medium]**: `formatComparison()` が配列添字で比較し欠番ラップでズレ・差分オーバーフロー・`Locale.US` 欠落・極端時刻例外 → `lap.index` キー突合＋`saturatingSub`＋`Locale.US`＋時刻クランプ。
- **CORE-46 [Medium]**: `formatDistance()` が `NaN`/`Infinity`/負値/`999.7m`→`"1000 m"`/`0.5m`→`"0 m"` で破綻 → 全境界を正確に整形。

### `Models.kt`（5件）
- **CORE-47 [Medium]**: `SessionRecord.lapCount` が `laps.size` と乖離するデフォルト `0` → `effectiveLapCount` 追加。
- **CORE-48 [Low]**: `LapRecord.recordedEpochMillis` の非純粋デフォルト `System.currentTimeMillis()` → 決定論的 `0L` へ変更。
- **CORE-49 [Medium]**: `IntervalConfig` の 0/負値許容と未使用 `autoContinue` → `sanitized()` 導入＆エンジン本実装。
- **CORE-50 [Low]**: `MilestoneConfig` の負間隔・未整列重複カスタムリスト → `sanitized()` で正規化。
- **CORE-51 [Medium]**: `AppSettings` の透過アルファ色・`NaN`/`Infinity`・巨大秒数許容 → `AppSettings.sanitized()` で全フィールド一括正規化。

### `TimeFormatter.kt`（7件）
- **CORE-52 [High]**: `formatDelta(Long.MIN_VALUE)` の `abs()` オーバーフローで `"--9223372036..."` 出力 → `Long.MAX_VALUE` クランプガード。
- **CORE-53 [Medium]**: `formatInto()` (`'D'`) と `format()` (`'d'`) の不整合＆負値複数日の符号配置ズレ → `'d'` 統一＋複数日負値は `daysChars` 先頭に `'-'` 配置。
- **CORE-54 [Medium]**: 切捨て後 0 になる微細負値で `"-00:00"` / `"-0s"` が出るバグ → 表示精度単位でゼロ判定し負ゼロ抑止。
- **CORE-55 [Low]**: `TimeCharBuffer.mainDigitKey` 初期値 `-1L` が `-0.5s` と衝突 → `Long.MIN_VALUE` へ修正。
- **CORE-56 [Medium]**: 秒表示モードのカウントダウンで残り 0.9s が `"00:00"` と誤表示されるバグ → `roundUpForCountdown` 引数を追加し正しく切上げ表示。
- **CORE-57 [High]**: `formatPacePerKm()` の切捨て誤差（`181.9999999s` → `3:01`）と `formatSpeedKmh()` との上下限不一致 → `roundToLong()` 化＆上下限整合。
- **CORE-58 [Med]**: `writeLong`/`pad2`/`pad3`/`pad6` への負値入力で破損 ASCII 出力 → `coerceIn`/`coerceAtLeast(0)` 防御。

### `HistoryDatabase.kt`（7件）
- **CORE-59 [High]**: SQL `LIKE` ワイルドカード（`%`, `_`, `\`）未エスケープ → `escapeLikePattern()` + `ESCAPE '\'`。
- **CORE-60 [High]**: `insertSession()` が `sessionId == -1L` やラップ挿入失敗でもコミット＆`Double.NaN` で例外 → 厳格検証＋有限値サニタイズ。
- **CORE-61 [High]**: `loadSessionWithLaps()` の非トランザクション分裂読込＆二重 2MB `CursorWindow` 保持 → `beginTransactionReadOnly()` 内でセッションカーソルを先にクローズしてからチャンク読込。
- **CORE-62 [High]**: `LEFT JOIN ... GROUP BY` が `idx_sessions_created` を殺し無制限全件読込 → 相関サブクエリ＋`LIMIT ? OFFSET ?` 化。
- **CORE-63 [Medium]**: 空白タグの不整合と未トリム保存・更新件数破棄 → `TRIM(tag)` 統一・トリム保存・影響行数返却。
- **CORE-64 [Medium]**: `laps` の `UNIQUE(session_id, lap_index)` / `CHECK` 制約欠如と排他書込トランザクション → スキーマ v2 マイグレーション＋`beginTransactionNonExclusive()`。
- **CORE-65 [Medium]**: 生 `Context` リーク・無制限単一カーソル読込・`Throwable` 握り潰し → `applicationContext`・チャンク読込・`IllegalArgumentException` 限定捕捉。

### `SettingsStore.kt`（7件）
- **CORE-66 [Critical]**: `Float.NaN` が全7箇所の `.coerceIn()` をすり抜け起動/描画クラッシュループを起こすバグ → `AppSettings.sanitized()` で完全防御。
- **CORE-67 [High]**: `lastDistanceMeters` の `NaN`/`Infinity`/負値許容 → 有限非負クランプ。
- **CORE-68 [High]**: `update()` が一切サニタイズせず不正値を通過させるバグ → `load()` と `update()` の両方で `sanitized()` 強制。
- **CORE-69 [High]**: `SharedPreferences.get*()` の `ClassCastException` 未捕捉で起動クラッシュ → 型安全ゲッターで捕捉フォールバック。
- **CORE-70 [Medium]**: リスナーの逆順通知・例外未隔離 → `stateVersion` + `notifyLock` 順序保証＋個別 `try/catch`。
- **CORE-71 [Medium]**: `startOffsetSeconds`/`timerDurationSeconds` 上限未設定＆スライダー範囲不一致 → 1年上限（`31_536_000L`）統一。
- **CORE-72 [High]**: 1変更ごとに全50キーを書込み `QueuedWork` ANR を誘発するバグ → 変更キーのみの差分書込＋120ms コアレス＋明示的 `flush()`。

### `StateCheckpointStore.kt`（7件）
- **CORE-73 [Critical]**: `load()` と `ioExecutor` 上の非同期 `save()`/`clear()` の無同期競合 → `ioLock` 統一＋保留メモリ操作の直接参照。
- **CORE-74 [High]**: デーモン `ioExecutor` による終了時書込ロスト・コアレス欠如 → 非デーモン＋最新優先 `AtomicReference<PendingOp>`＋`flush(timeoutMs)`。
- **CORE-75 [Critical]**: `renameTo()` 前の `fsync` 欠如と非原子的 `target.writeText()` フォールバック → `android.util.AtomicFile` へ完全移行。
- **CORE-76 [High]**: `"d": null` で `JSONException` が発生しチェックポイント全体が消失するバグ → `JsonToken.NULL` 明示チェック。
- **CORE-77 [High]**: 厳格 `enum.valueOf()`・1ラップ破損で全体破棄・`Throwable` 握り潰し・破損ファイル放置 → 寛容パーサ＋スキーマ版数＋`.corrupt` 隔離。
- **CORE-78 [High]**: `savedElapsedNanos`/`prestartDurationNanos` 欠落＆読込ラップ未検証 → スキーマ v2 フィールド追加＋単調ラップ検証。
- **CORE-79 [High]**: DOM `JSONObject` のメモリ4〜6倍膨張・`BOOT_COUNT` 毎回 Binder IPC・Activity Context リーク → ストリーミング `JsonWriter`/`JsonReader`・遅延キャッシュ `BOOT_COUNT`・`applicationContext`。

---

## 2. Hardware, 120Hz SurfaceView, Renderer & Custom Views（`HW-01` .. `HW-80`：80件）

### `PerformanceManager.kt`（7件）
- **HW-01 [Critical]**: `hintSession`/`uiTid`/`renderTid`/`reusableWorkDuration` のスレッド間無同期競合と close 後利用 → `sessionLock` で完全保護。
- **HW-02 [High]**: `surfaceDestroyed()` 後も死んだ `renderTid` を保持し再生成時 `createHintSession` が失敗するバグ → `unregisterRenderThread()` 追加＋`[uiTid]` フォールバック。
- **HW-03 [High]**: `updateTargetWorkDuration()` 未呼出＆60/120Hz 動的切替未検知 → `DisplayManager.DisplayListener` 登録＋動的ターゲット更新。
- **HW-04 [Medium]**: `registerRenderThread()` の重複 `[uiTid, uiTid]` と Linux TID 再利用時スキップ → 重複排除・再登録許可。
- **HW-05 [High]**: `preferredDisplayModeId` 永久固定でアイドル時の LTPO/LTPS 省電力を阻害＆実測 `display.refreshRate` 誤報告 → `setHighRefreshRatePreferred(active)` でアイドル/detach 時に解除＋実測 Hz 報告。
- **HW-06 [High]**: `WorkDuration` に `CLOCK_BOOTTIME` 渡し・`getPreferredUpdateRateNanos()` 無視・失敗時二重 IPC スパム → `CLOCK_MONOTONIC` 化・レート遵守・フォールバックラッチ。
- **HW-07 [Medium]**: `activity.display == null` 時に 60Hz 端末でも `120f` 固定 → `DEFAULT_DISPLAY` フォールバック＋`60f` 既定。

### `HapticEngine.kt` & `V17HapticBuilder.kt`（12件）
- **HW-08 [Critical]**: `VibratorManager` が null の端末で起動時 NPE → nullable `Vibrator?` 化。
- **HW-09 [High]**: Android 17.2 `VibrationEffect.Builder` で `isPresetSupported()` 未確認による無振動リスク → 全プリセット事前チェック。
- **HW-10 [High]**: `BasicEnvelopeBuilder` の固定 5〜8ms が端末 `envelopeEffectInfo` 範囲外で失敗するバグ → `min/maxControlPointDurationMillis`/`maxDurationMillis`/`maxSize` へクランプ。
- **HW-11 [High]**: 17.2 タイムラインの固定 11/16ms オフセットが先行プリセットと重複するバグ → `getPresetDuration()` ベースで非重複算出。
- **HW-12 [High]**: STOP 時 `PRIMITIVE_LOW_TICK` が `supportsLowTick` 未確認で使用されるバグ → 独立チェック＋`TICK` フォールバック。
- **HW-13 [Medium]**: `CLICK` と `TICK` の抱き合わせ判定で片方対応端末が劣化 → `arePrimitivesSupported(...)` で4種独立判定。
- **HW-14 [High]**: 120Hz レンダースレッド／UIスレッド上で同期 `hasVibrator()`・`vibrate()` Binder IPC を実行 → 専用 `HandlerThread` 非同期実行＋`LruCache` 効果キャッシュ。
- **HW-15 [Medium]**: 高速タップの `ACTION_UP` リリース振動が再生中の第1段階プッシャー振動を打ち消すバグ → 推定再生終了時刻ガード。
- **HW-16 [Medium]**: 振幅非対応モーター無視の 6ms ERM 非推奨フォールバック → `!hasAmplitudeControl` 時は `createPredefined` 使用。
- **HW-17 [Medium]**: API 37.2 クラス直接参照による API 36/37.0/37.1 ART AOT 検証ソフト失敗 → `V17HapticBuilder` へ完全分離。
- **HW-18 [Low]**: `<= 0.01f` で 1% 設定が無音化・下限クランプで 5% 強弱が潰れる・`Float.NaN` すり抜け → `isFinite()`・`0.005f` 閾値・滑らかスケーリング。
- **HW-19 [Low]**: API 37.2 絶対時刻と `DELAY_TYPE_PAUSE` のリズム差異＆リセット用 `BasicEnvelopeBuilder` 経路欠落 → `DELAY_TYPE_RELATIVE_START_OFFSET` 統一＋Envelope 実装追加。

### `FontManager.kt`（3件）
- **HW-20 [High]**: 一時的失敗時にフォールバック `Typeface.MONOSPACE`（Inter 含む）が `LruCache` に永久固定されるバグ → フォールバック非キャッシュ＆フォント系統別フォールバック。
- **HW-21 [High]**: 毎回の `String` キー生成＋粗大 `@Synchronized` 下での 857KB APK TTF ディスク再読込 → 直接 `ByteBuffer` 事前読込＋`Int` 圧縮キー＋高速参照。
- **HW-22 [Medium]**: 太さスライダードラッグで64枠 `LruCache` が溢れ固定 UI フォントが追い出されるバグ → `pinnedUiCache` 分離。

### `DisplayGuard.kt`（6件）
- **HW-23 [High]**: 連続無操作中に `autoDimAfterSeconds` が一度も発火しないバグ → `Handler` 遅延タイマーで正確にディム発動。
- **HW-24 [High]**: ピクセルシフト停止/無効時に `cachedStep = -1L` リセット漏れで再開時 `(0,0)` 固定になるバグ → 即リセット。
- **HW-25 [High]**: `shiftX/shiftY` 非 `@Volatile` 競合＆非 UI スレッドからの `recordUserInteraction()` クラッシュ → `@Volatile` 化＆メインスレッドマーシャリング。
- **HW-26 [Medium]**: 暗所でシステム輝度が 6% 未満のときにディムがかえって画面を明るくするバグ → 現在輝度確認ガード。
- **HW-27 [Medium]**: 起動時キャッシュ `density` の陳腐化 → 動的読取り化。
- **HW-28 [Low]**: マルチウィンドウ `onPause()` での `FLAG_KEEP_SCREEN_ON` 未解除＆一時停止中焼付き保護欠落 → `onPause()` クリーン解除＆停止中60秒シフト追加。

### `SpringPhysics.kt`（4件）
- **HW-29 [High]**: `NaN`/`Infinity` が `coerceIn` を抜けて 120Hz Choreographer を永久ロック＆描画不可にするバグ → 全入出力の有限値ガード。
- **HW-30 [High]**: 2サブステップ Symplectic Euler の 30Hz/ジャンク時 11%超減衰ドリフト・発散リスク → **厳密解析解（減衰振動・臨界減衰・過減衰の閉形式）**へ全面刷新。
- **HW-31 [Medium]**: 収束フレームで `value = target` 更新後 `false` を返し最終フレームが描画されないバグ → 収束遷移フレームは1回 `true` を返却。
- **HW-32 [Low]**: `dt <= 0` の前方歪みと長時間 hiccup の実時間切捨て → `dt <= 0` 保護＋上限 `0.10s` 化。

### `ChronoDialRenderer.kt`（15件）
- **HW-33 [High]**: `updateFontsIfNeeded()` が毎 120Hz フレームで `String` キーを生成 → プリミティブフィールド比較化。
- **HW-34 [High]**: 毎フレーム `mainTextPaint.fontMetrics` が `Paint.FontMetrics` を新規確保 → `reusableFm` 再利用。
- **HW-35 [High]**: `drawPerfHud()` の毎フレーム `String.format()`/`Object[]` 確保 → `perfHudChars: CharArray` 直接整形。
- **HW-36 [Medium]**: `drawPrestartDigit()` の毎フレーム `sec.toString()` 確保 → `prestartChars: CharArray` 直接整形。
- **HW-37 [High]**: `digitRollTransition` の ON 切替時セルフゴースト・古い `rollOutBuf` 取得・桁幅変化ズレ・`clipRect` 欠落 → 上書き前退避・`clipRect`・幅個別センタリングで完全修正。
- **HW-38 [Medium]**: 1フレーム内で `TimeFormatter.formatInto()` を二重実行 → フォーマットキャッシュで1回化。
- **HW-39 [High]**: `drawTimeReadout()` が幅のみ制限し高さ未制限でプレビュー／横画面バーと衝突 → `maxHeight` 制約追加。
- **HW-40 [High]**: `startX` が生 `currentBuf` を再計測し `'0'` テンプレート防振を無効化＆HarfBuzz 二重計測 → テンプレート幅による一発センタリング。
- **HW-41 [High]**: ラップ点・針先・反動・ピクセルシフトが狭幅/分割画面で端クリップ → 固定 `14dp` 安全余白インセット。
- **HW-42 [Medium]**: 横画面ジャイアントモードで反動キック・ラップ点表示が欠落＆0秒時不要ドット描画 → 全対応。
- **HW-43 [Medium]**: `s.milestone.visualFlash` がラップ/終了フラッシュの四隅ブラケットまで消すバグ → 発火トリガー側 `triggerChronoPulse(isMilestone)` で分離制御。
- **HW-44 [Medium]**: `fontWeight < 210` で小数桁が整数桁より太くなるバグ＆`hudPaint.typeface` 無駄再取得 → `coerceIn(100, s.fontWeight)`＋`init` 1回設定。
- **HW-45 [Low]**: `sweepDeg == 0f` の `Cap.ROUND` がタイマー 0% 時に12時方向へ不要点を描くバグ → `sweepDeg > 0.15f` ガード。
- **HW-46 [Medium]**: 毎フレーム最大60回のラップ点 `cos/sin` 再計算・非乗算済み `blendColor()` 濁り・`withAlpha()` 既存アルファ無視 → ラップ三角関数キャッシュ・乗算済みブレンド・乗算アルファ化。
- **HW-47 [Medium]**: ピクセルシフトによる四隅ブラケット/Perf HUD クリップ・白背景時 `REST` 色低コントラスト・`density` 陳腐化 → シフト外描画・背景輝度適応・`updateDensity()`。

### `ChronoSurfaceView.kt`（13件）
- **HW-48 [Critical]**: `surfaceCreated()` の遅延ラムダが `surfaceDestroyed()` 後に走り破棄済み Surface を準備完了にするバグ → `surfaceGeneration: AtomicLong` 世代管理。
- **HW-49 [Critical]**: `join(250L)` タイムアウトで `surfaceDestroyed` 返却後も描画継続（SIGSEGV リスク）＋スレッドリーク → `surfaceLock` 同期＋1.5秒安全終了。
- **HW-50 [Critical]**: `renderThread`/`renderHandler`/`renderChoreographer` の非 `@Volatile` 無同期競合 → `@Volatile` + `lifecycleLock`。
- **HW-51 [High]**: Activity 停止中も `surfaceChanged()` が 120Hz ループを再起動するバグ → `renderingPaused`＋`resumeRendering()`。
- **HW-52 [Critical]**: `updateSurfaceFrameRate()` の `surfaceLock` 外アクセス・失敗前フラグ反転・60/120Hz 変化無視 → ロック内実行・成功後更新・`Float` Hz 追跡。
- **HW-53 [High]**: `FIXED_SOURCE` + `CHANGE_FRAME_RATE_ALWAYS` による非シームレス黒画面点滅 → `FRAME_RATE_COMPATIBILITY_DEFAULT` + `CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`。
- **HW-54 [High]**: `surfaceW/H == 0` 初回フレーム描画＆リサイズ時の古いサイズ使用 → `surfaceW/H > 0` ガード＋`canvas.width/height` 直接参照。
- **HW-55 [High]**: `lockHardwareCanvas()` 失敗時のソフトウェア `lockCanvas()` フォールバックによる EGL BufferQueue 破損 → 透過フレームスキップ。
- **HW-56 [High]**: ADPF `WorkDuration` への `CLOCK_BOOTTIME` 渡し＆バッファ待機時間混入 → `frameTimeNanos` / `uptimeNanos` (`CLOCK_MONOTONIC`) と描画 CPU 時間分離。
- **HW-57 [Low]**: 初回 FPS ウィンドウの +2 FPS 誤差＆初期 `dt` 固定 `1/120` → 初回カウント0開始＆実測 Hz 基準 `dt`。
- **HW-58 [Low]**: 停止時に Perf HUD が `"120 FPS"` のまま固まるバグ → 最終アイドルフレーム描画前に `measuredFps = 0f` 反映。
- **HW-59 [Medium]**: 毎フレーム `engine.tick()` が `ChronoSnapshot`＋`ArrayList` を確保 → `ChronoRenderSnapshot`＋`engine.tickInto()` で完全ゼロアロケーション。
- **HW-60 [High]**: `ChronoSurfaceView` の `requestUnbufferedDispatch(SOURCE_TOUCHSCREEN)` 欠落＆`unregisterRenderThread()` 未呼出 → 両対応＋密度更新。

### `ChronoDialView.kt`（2件）
- **HW-61 [High]**: `updatePreview()` が1回しか `stepAnimations` せず設定プレビューが半暗静止するバグ → `snapAnimationsToState()` 追加。
- **HW-62 [Medium]**: `onMeasure()`・padding・背景色欠如、設定 136dp 高さで常に横バー描画になるバグ → `forceCircularMode = true`・`onMeasure`・padding・背景色完全対応。

### `TactilePusherView.kt`（9件）
- **HW-63 [Critical]**: マルチタッチ未対応（`ACTION_POINTER_DOWN`/`UP`/`MOVE`・`pointerId` 欠如）によるボタン押下固着・誤座標発火 → `activePointerId` 完全追跡。
- **HW-64 [High]**: 無効状態の `LAP`/`RESET` がタップ反応しスプリング・波紋・反動・リリース振動を誤発火するバグ → `hitTest()` で無効ターゲット拒否。
- **HW-65 [High]**: 座標幾何計算が `onDraw()` 内のみで状態変更直後の 480Hz タッチが古い座標を叩くバグ → `updateGeometry()` 事前算出。
- **HW-66 [High]**: ヒット領域重複時の `PRIMARY` 優先バイアス＆狭幅でのボタン衝突 → 幅制限半径＋最近傍ターゲット選択。
- **HW-67 [High]**: ショックウェーブ波紋が上下左右ビュー境界で平坦クリップ → ビュー高余裕確保＋境界内最大拡張率クランプ。
- **HW-68 [High]**: 波紋終了フレームで `invalidate()` が呼ばれずゴースト円が残るバグ → `waveClearedThisFrame` 再描画。
- **HW-69 [High]**: 480Hz タッチ毎の `Pair` ボクシング＆毎フレーム `FontMetrics` 確保 → スクラッチフィールド＆`reusableFm`。
- **HW-70 [High]**: `FULLSCREEN_TAP` の左右反転未対応・`fillRatio==0.98f` 枠線ポップ・Rec.601 の `#FF5500` コントラスト不良・暗色カスタムアクセント時 `"STOP"` 不可視 → 反転対応・連続フェード・厳密 WCAG 2.1 相対輝度コントラスト保証。
- **HW-71 [Medium]**: フォーカス喪失/detach 時の押下固着・レイアウト切替 `requestLayout()` 漏れ・`"RESUME"` はみ出し・`density` 陳腐化・`performClick()` 欠落 → 全件修正。

### `SparklineView.kt`（3件）
- **HW-72 [High]**: 毎描画 `LinearGradient`＋クロージャ生成＆1万ラップ O(N) パス描画フリーズ → シェーダキャッシュ＋最大256バケット min/max 間引き。
- **HW-73 [High]**: `avgY` 未クランプ・`Long` 差分オーバーフロー・狭幅反転・padding/`UNSPECIFIED` 無視・外部リスト変更競合 → 全防御。
- **HW-74 [Medium]**: 全同値ラップ時の偽 `BEST` 点描画・白/暗アクセント視認性低下 → `flat` 時非表示＋高コントラスト縁取り。

### `ColorPickerView.kt`（6件）
- **HW-75 [High]**: 120Hz ドラッグ毎に `LinearGradient` 3本＋配列2本を再生成 → シェーダ＆配列完全キャッシュ。
- **HW-76 [High]**: SV/Hue カーソルが4辺（初期 `#FF5500` 含む）で 50〜75% クリップ → `11dp` 内側インセット。
- **HW-77 [High]**: 低高さ時に `hueRect` が負高さへ反転 → 比例レイアウト保護。
- **HW-78 [High]**: マルチタッチワープ・`dragMode==0` 誤通知・`onDraw()` 内矩形算出 → `activePointerId`・`updateRects()`・`performClick()`。
- **HW-79 [Medium]**: 無彩色 `#FFF/#000/#888` で色相が `0°` 消失＆右端 `359.9° -> 0°` スナップ → 色相保持＋`hueSliderFraction` 保持。
- **HW-80 [Medium]**: 二重 `drawRoundRect` の角にじみ・padding/`UNSPECIFIED`/`density` 非対応 → `ComposeShader(MULTIPLY)` 単一パス化。

---

## 3. OS Integration, Services, Widget, Tile, Manifest, Resources & Build（`OS-01` .. `OS-68`：68件）

### `GetimeApp.kt`（10件）
- **OS-01 [Critical]**: `restoreFromCheckpoint()` 事前スナップショットによる終了済み FGS 誤蘇生（`CORE-02` 連携修正）。
- **OS-02 [Critical]**: `Application.onCreate()` からの無条件 `startForegroundService()` によるバックグラウンド起動時 `ForegroundServiceStartNotAllowedException` → フォアグラウンド・特例エントリ限定化＋通常通知フォールバック。
- **OS-03 [Critical]**: `RunState.FINISHED` 到達即時に `ChronoForegroundService.stop()` が走り完了通知を即消滅させるバグ → `STOP_FOREGROUND_DETACH` で完了通知＋再スタート/リセット操作を残置。
- **OS-04 [High]**: 起動時の多重 `startForegroundService()` 連打と `isServiceActive` 競合 → 状態機械（`STOPPED`/`STARTING`/`ACTIVE`）＋コアレス同期。
- **OS-05 [High]**: `SettingsStore` リスナー未登録により Live Updates 再ON 時に FGS 未起動、Widget/通知/小窓が古い設定のまま残るバグ → 一元リスナー登録で全OS連携を即時同期。
- **OS-06 [High]**: 120Hz レンダースレッド上での同期振動 Binder IPC → `HapticEngine` 専用スレッド非同期化。
- **OS-07 [High]**: `Application.onCreate()` メインスレッドでの5回の同期 Binder IPC（Vibrator 4回 + `BOOT_COUNT`） → 遅延非同期初期化＆キャッシュ化。
- **OS-08 [High]**: `toggleFloatingOverlay()` の非 FGS 起動・失敗握り潰し・二重起動競合・`stopService()` 未保護 → `Boolean` 戻り値・`AtomicBoolean` 排他・FGS 昇格・状態リスナー。
- **OS-09 [Medium]**: `FINISHED` 時の二重 `ChronoWidgetProvider.updateAll()` と非コアレス IPC ストーム → 単一コアレス Runnable 統合。
- **OS-10 [Medium]**: 未使用 `isActivityInForeground` / `GetimeApp.instance` の整理と、前面表示中のバックグラウンドティッカー＆WakeLock 自動休止連動。

### `ChronoForegroundService.kt` & `NotificationApiHelper.kt` & `ChronoAlarmScheduler.kt`（20件）
- **OS-11 [Critical]**: `onDestroy()` の `handler.removeCallbacksAndMessages(null)` 漏れによる破棄後 12時間 WakeLock・ゾンビティッカー・Service リーク → 全コールバック破棄＋`destroyed` フラグ＋`wakeLock = null`。
- **OS-12 [Critical]**: `isServiceActive` 競合による FGS 再起動ロスト＆`startForeground()` 前 `stopSelf()` クラッシュ → `startForeground()` 成功後にのみリスナー登録＋`ServiceState` 管理。
- **OS-13 [Critical]**: `intent == null` 再起動時のゴースト通知、`stopSelf()` の `startId` 漏れ、`FINISHED` 無限滞留 → `latestStartId` 管理・再起動前チェック・`FINISHED` 明示デタッチ。
- **OS-14 [High]**: `Notification.MetricStyle` 判定が `CINNAMON_BUN_2` (37.2) 誤指定で Android 17.0/17.1 で無効化 → `SDK_INT >= 37` (`CINNAMON_BUN`) へ修正。
- **OS-15 [High]**: `setRequestPromotedOngoing(true)` 判定が API 37 誤指定で Android 16.1 (`BAKLAVA_1`) を除外 → `BAKLAVA_1` 判定へ修正。
- **OS-16 [High]**: API 36.1/37.0 クラス直接参照による Android 16.0 ART AOT 検証ソフト失敗 → `Api36_1NotificationHelper`/`Api37MetricStyleHelper` へ分離。
- **OS-17 [High]**: `setShortCriticalText()` が稼働中 `Chronometer` / `MetricStyle` のステータスバーライブ計時を上書きするバグ → 静止/停止状態のみ設定。
- **OS-18 [High]**: `RunState.PRESTART` のタイトル・本文・チップ・Chronometer・MetricStyle・キャンセル操作がすべて不整合だったバグ → `isPrestart` 専用分岐完備。
- **OS-19 [High]**: Overtime 一時停止時の `MetricStyle` 誤時間＆起動直後オフセット超過での負 `zeroElapsedMs` 失敗 → 超過絶対値適用＆`Instant` オーバーロードフォールバック。
- **OS-20 [High]**: 短時間タイマー/インターバルでの 4Hz `nm.notify()` 連打による通知レート制限ドロップ → 厳格 1000ms クールダウン＆`MetricStyle` 稼働時スキップ。
- **OS-21 [Medium]**: Timer Overtime ゼロ跨ぎ付近の 0 方向整数切捨てによる2秒間無更新帯 → `Math.floorDiv`＋`lastNotifiedOvertime`。
- **OS-22 [High]**: `ProgressStyle` が逆方向（100→0）・`Segment` 未設定・`PRESTART` 誤適用 → 経過方向（0→100）＋色付き `Segment(100)`＋`PRESTART` 除外。
- **OS-23 [Medium]**: 通知生成内の二重 `snapshot()` 呼び出しによるフラグと時刻の乖離 → 単一スナップショットから算出。
- **OS-24 [High]**: 単純ストップウォッチでの12時間常時 `PARTIAL_WAKE_LOCK` 電力浪費＆12時間超え Doze 失効＆非パッケージ名タグ → `ChronoAlarmScheduler` (`AlarmManager`) 導入＋期限60秒以内限定短期ロック＋`"com.getime.v1:ChronoRun"`。
- **OS-25 [High]**: 通知権限未許可時に設定トグルが初期 ON で 2回押し必須＆背景タイマー完全沈黙 → 設定画面に明示許可ボタン設置＋`AlarmManager` 独立稼働＋権限復帰時 `PRESTART` 含む全状態同期。
- **OS-26 [High]**: `Service.onTimeout(startId, fgsType)` 未実装によるタイムアウトクラッシュリスク＆`PAUSED` 時の `START_STICKY` 滞留 → `onTimeout` 実装＋停止中 `START_NOT_STICKY`。
- **OS-27 [Medium]**: 時刻変更 (`ACTION_TIME_CHANGED`) やシャットダウン (`ACTION_SHUTDOWN`) 未監視 → `RECEIVER_NOT_EXPORTED` 動的レシーバー登録で通知再アンカー＆チェックポイント即時フラッシュ。
- **OS-28 [Medium]**: 通知テキスト/完了状態誤表記・1/100秒ガタつき・同一アイコン流用・`ACTION_TOGGLE` 古いタップ競合・`FLAG_RECEIVER_FOREGROUND` 欠落 → 明示 `PAUSE`/`RESUME`/`START`・4種専用ベクターアイコン・`FLAG_RECEIVER_FOREGROUND`・状態別正確な日本語文言。
- **OS-29 [Medium]**: `PHASE_CHANGE`/`FINISHED` 二重通知・`IDLE` 誤投稿・`canPostLiveUpdates()` のチャンネル重要度見落とし → `MILESTONE` 限定化＋通知有効＆重要度確認。
- **OS-30 [Low]**: 全モード `CATEGORY_STOPWATCH` 固定・暗色アクセント不可視・`FLAG_ACTIVITY_CLEAR_TOP` 欠落 → モード別カテゴリ・WCAG 輝度補正・`CLEAR_TOP`。

### `ChronoActionReceiver.kt` & `BootRecoveryReceiver.kt`（5件）
- **OS-31 [Critical]**: 内部操作レシーバーの `exported="true"` 開放 → 内部非公開 `ChronoActionReceiver(exported=false)` と起動専用 `BootRecoveryReceiver(exported=true)` に完全分離。
- **OS-32 [Critical]**: 起動時二重 `restoreFromCheckpoint()` と非同期書込のファイル競合 → 冪等化＋重複呼出削除。
- **OS-33 [High]**: `onReceive()` の `goAsync()` 欠如により App Freezer がチェックポイント `fsync` 前にプロセス凍結するリスク → `goAsync()`＋`flushCheckpoint()`。
- **OS-34 [High]**: `ACTION_TOGGLE` 前の `tick()` 欠落と非ストップウォッチでの `ACTION_LAP` 誤記録 → エンジン原子処理へ統一。
- **OS-35 [Medium]**: 起動復帰時の `PAUSED` 無視・二重 IPC・FGS 失敗時サイレント停止 → 単一 `reconcileAfterBootOrUpgrade()`＋通知/アラームフォールバック。

### `ChronoTileService.kt`（5件）
- **OS-36 [High]**: QS パネル展開中に `ChronoListener` 未登録でタイルが更新されないバグ → `onStartListening`/`onStopListening` で購読。
- **OS-37 [High]**: ロック画面上の誤タップで `FINISHED` 記録が即リセットされるリスク → セキュアロック時は `unlockAndRun` 保護。
- **OS-38 [High]**: `onClick`/`refreshTile` 前の `tick()` 漏れ・TOCTOU 競合・二重振動 → `tick()`＋原子 `toggleStartPause()`。
- **OS-39 [Medium]**: `onTileAdded`/`onTileRemoved` 未実装と未追加端末/毎ラップ時の無駄な `requestListeningState` IPC → 追加フラグ永続化＋状態変化時のみ同期。
- **OS-40 [Medium]**: `PRESTART`/Overtime 誤表示・TalkBack 説明欠如・ハードコードラベル・`TOGGLEABLE_TILE` 意味不整合 → 全修正＋Manifest から削除。

### `ChronoWidgetProvider.kt` & Widget XML（7件）
- **OS-41 [Critical]**: Timer Overtime ゼロ境界でウィジェットが永久マイナス逆カウント固定になるバグ（`CORE-10` 連携修正）。
- **OS-42 [High]**: FGS 非稼働時にウィジェット `Chronometer` が 00:00 を超えて無限マイナス進行＆`buildViews()` の `tick()` 欠落 → `tick()`＋`ChronoAlarmScheduler` 連動。
- **OS-43 [High]**: 二重スナップショット競合＆負の `Chronometer` ベース → 単一スナップショット算出＋負ベース時静的表示フォールバック。
- **OS-44 [High]**: `minResizeWidth="160dp"` での時刻完全クリップ＆`minHeight` 矛盾＆レスポンシブ未対応 → `RemoteViews(Map<SizeF, RemoteViews>)`＋`widget_chrono_compact.xml`＋`onAppWidgetOptionsChanged()`＋`52dp` 整合。
- **OS-45 [Medium]**: `@android:id/background`・`system_app_widget_background_radius`・`previewLayout` 欠落 → Android 12–17 ランチャー標準対応。
- **OS-46 [Medium]**: ドット色 `#FF5500` 固定・暗色アクセント不可視・インターバル総セット数/`DONE` 欠如・精度/時間設定無視 → 動的 Tint・WCAG コントラスト・全設定反映。
- **OS-47 [Medium]**: 34dp タッチターゲット・非推奨 `singleLine`・ハードコード文字列・デッドクリック領域・`FLAG_RECEIVER_FOREGROUND` 欠落 → 48dp 確保・`maxLines="1"`・リソース化・全面クリック・即時ブロードキャスト。

### `FloatingOverlayService.kt`（10件）
- **OS-48 [Critical]**: `onConfigurationChanged()` 未実装による画面回転/折りたたみ時の画面外永久消失＆`density` 陳腐化 → 回転時再クランプ＋端スナップ＋動的 `density`。
- **OS-49 [Critical]**: 初回描画前停止時に `isAttachedToWindow == false` で `removeView` がスキップされゾンビ小窓が残るバグ → `isViewAdded`＋`removeViewImmediate()`。
- **OS-50 [Critical]**: 非 FGS のため Android 16/17・HyperOS 3 で約60秒後に小窓が強制終了されるバグ → `specialUse` FGS 昇格＋`onTimeout()`。
- **OS-51 [High]**: 非推奨 `displayMetrics`・固定マージン・カットアウト未対応によるパンチホール下潜り込み → `currentWindowMetrics`＋`displayCutout`/`systemBars` インセット＋`SHORT_EDGES`。
- **OS-52 [High]**: 長押し操作バー展開・`S+` 拡大で `"開く"`/`"✕"` が画面外へ押し出されるバグ → 再測定再クランプ＋下端近傍時は操作バーを上部へ自動反転。
- **OS-53 [High]**: タップ後即ドラッグでの誤 Start/Stop・マルチタッチワープ・非ストップウォッチ二重タップ誤ラップ＆二重フラッシュ・不要な 240ms 遅延・`performClick` 欠如 → 全修正。
- **OS-54 [High]**: `frameTimeNanos` 無視による 120Hz 2倍速スナップ＆秒精度/前面表示時の無駄な 120Hz 稼働 → `dt` 基準化・1Hz 間引き・前面時二重 `tick()` 回避。
- **OS-55 [High]**: 固定 156dp 幅による長時間/超過桁クリップ＆毎 120Hz フレームのフォント取得・文字列生成 → 動的幅計測・`Typeface` キャッシュ・`TimeCharBuffer` 描画。
- **OS-56 [Medium]**: `SettingsStore` 未購読・終了通知漏れ・`startActivity` 未保護・外側タップ収納なし・位置未保存 → 全実装（正規化座標永続化含む）。
- **OS-57 [Medium]**: 24dp チップ誤爆・`sp`/`dp` 不一致・アルファ上限250・`PRESTART`/Overtime/`REST` 色未区別 → 42dp DIP チップ・77..255 範囲・全状態色分け。

### Manifest, Build, ProGuard, Styles & Drawables（11件）
- **OS-58 [Critical]**: 署名設定の環境変数オーバーライド未対応 → `GETIME_KEYSTORE_*` 環境変数対応（ローカルゼロ設定ビルド互換維持）。
- **OS-59 [High]**: `allowBackup="true"` による端末固有チェックポイントのクラウド転送・ローカル専用原則逸脱 → `android:allowBackup="false"`。
- **OS-60 [High]**: `configChanges` の `density` 指定による DPI/折りたたみ遷移時の描画サイズ陳腐化 → `density` 除去。
- **OS-61 [Medium]**: Android 16/17 大画面での向きロック無効化に対する無案内＆冗長 `resizeableActivity` → 設定画面に自動案内表示＋冗長属性除去。
- **OS-62 [High]**: Release Lint 完全無効化＆Kotlin `jvmTarget` 未固定 → `checkReleaseBuilds=true`・`abortOnError=true`・`JvmTarget.JVM_21` 固定。
- **OS-63 [Medium]**: `kotlin/*.kotlin_builtins`（31.5KB）除外漏れ＆`META-INF/version-control-info.textproto` 混入 → 正しい除外グロブ追加＆`vcsInfo.include=false`。
- **OS-64 [High]**: 永続化 `com.getime.v1.model.**` enum の R8 保持ルール欠落＆過剰広域 `{ *; }` 保持 → enum 明示保持＋過剰ルール削除。
- **OS-65 [Medium]**: 非推奨 API 35+ `statusBarColor`/`navigationBarColor`＆3ボタンナビ灰色スクリム → 非推奨属性削除＋`enforceNavigationBarContrast=false`。
- **OS-66 [Medium]**: 全画面不透明ダイアログの透過 GPU 合成コスト＆カットアウト未設定 → 不透明 `Theme.Getime.Sheet` 新設＋`windowLayoutInDisplayCutoutMode=always`。
- **OS-67 [Low]**: 359.9° 単一円弧の 12時継ぎ目アーティファクト＆ステータスバー微細目盛りにじみ → 180° 二分割真円＋2.0dp 太線化＋専用通知アクション4アイコン新設。
- **OS-68 [Low]**: `supportsRtl="false"` と `start/end` 属性の矛盾 → `supportsRtl="true"`＋時刻表示のみ `layoutDirection="ltr"`。

---

## 4. MainActivity, UiKit & Sheet Dialogs（`UI-001` .. `UI-072`：72件）

### `MainActivity.kt`（20件）
- **UI-001 [High]**: `onPause()` での `SurfaceView`/リスナー停止による分割画面・システムダイアログ時の計時フリーズ → `onStart()`/`onStop()` へ移行。
- **UI-002 [High]**: オーバーレイ権限許可画面からの復帰時デシンク＆自動起動漏れ → `pendingOverlayAutoStart` で復帰時自動起動＋即時同期。
- **UI-003 [High]**: 通知権限許可コールバックの `PRESTART` 漏れ・拒否無反応・昇格設定遷移中断・設定画面未更新 → 全状態再同期＋拒否案内＋遷移継続＋`refreshSystemStatus()`。
- **UI-004 [High]**: 計測中無操作での自動ディム未発動（`DisplayGuard` タイマー連携）。
- **UI-005 [High]**: `decorView` インセット設置＆`setContentView()` 前 `insetsController` 呼出 → `setContentView()` 後 `rootFrame` 設置＋`requestApplyInsets()`。
- **UI-006 [High]**: `onPause()` 跨ぎの長押し Runnable リーク＆マルチタッチ無考慮 → ライフサイクル取消＋`activePointerId` 追跡。
- **UI-007 [High]**: `openTrackedDialog` の `isFinishing`/`isDestroyed` ガード・連打デバウンス欠落・`show()` 前参照代入 → 厳格ガード＋180ms デバウンス。
- **UI-008 [High]**: 上部バー7項目の狭幅溢れ・48dp未満タップ領域・アクセシビリティ属性欠落 → 44dp 領域確保・横スクロール安全吸収・`isSelected`/`contentDescription`。
- **UI-009 [High]**: 子 `AlertDialog` の `onDestroy()` リーク → 全ダイアログで子ダイアログ追跡＆確実解放。
- **UI-010 [Medium]**: `FULLSCREEN_TAP` + `ACTION_DOWN` 時の上スワイプ不可・リリース触覚欠落 → スワイプ併用＋リフト時リリース触覚対応。
- **UI-011 [Medium]**: `FULLSCREEN_TAP` + `ACTION_UP` の横スワイプ誤タップ → `dx < 18dp && dy < 18dp` 判定。
- **UI-012 [Medium]**: 「小窓」ボタン連打競合＆起動中ハイライト欠如 → `overlayStateListener` によるアクティブ強調。
- **UI-013 [Medium]**: 回転時インセット再適用漏れ＆`density` キャッシュ陳腐化 → `requestApplyInsets()`＋動的 `density`。
- **UI-014 [Medium]**: 計測中リセット連打トースト氾濫＆`PRESTART` 無反応 → 1.5s スロットル＋準備中専用案内。
- **UI-015 [Medium]**: ラップ打刻時の二重 `triggerChronoPulse()` → `onEvent(LAP)` 単一化。
- **UI-016 [Medium]**: 音量キー LAP 無効時の盤面キック＆Perf HUD タッチ遅延 `0ms` 上書き → 成功時のみキック＋`Float.NaN` 渡しでタッチ遅延保護。
- **UI-017 [Medium]**: `bottomThumbOffsetDp` の `-20..-12dp` 不感帯 → ベース `24dp` 化で `-24..68dp` 全域リニア動作。
- **UI-018 [Medium]**: 同一モードタブ再タップ無駄処理＆自動保存 OFF 時の計測中切替データ消失 → 同一タブ無視＋確認ダイアログ／自動保存通知。
- **UI-019 [Medium]**: 設定変更なし時の `applySettingsToUi()` 再レイアウト浪費 → 差分判定 `lastAppliedSettings == s`。
- **UI-020 [Low]**: ダイアログ操作時に `DisplayGuard` 無操作タイマーが更新されないバグ → 全4ダイアログ `dispatchTouchEvent` で `notifyUserInteraction()` 連動。

### `UiKit.kt`（10件）
- **UI-021 [High]**: `toggleRow` がコールバック・権限確認前に UI を先行反転するバグ → `toggleRowControlled()` 導入。
- **UI-022 [High]**: `sliderRow` に確定時 `onCommit` が無く初期値未クランプ → `onCommit` 追加＋初期値クランプ。
- **UI-023 [Medium]**: トグル/チップでコールバック前に触覚が鳴るバグ → コールバック後発火＋任意抑止 `playHaptic`。
- **UI-024 [Medium]**: `optionChipsRow` が選択中チップ再タップを再発火＆選択項目へスクロールしないバグ → 再タップ無視＋初期自動スクロール。
- **UI-025 [Medium]**: `copyToClipboard` の API 33+ 二重トースト＆巨大データ `TransactionTooLargeException` → 350KB 安全保護＋API 33+ 重複トースト抑止。
- **UI-026 [Medium]**: `SeekBar` の 0 起点オフセットによる TalkBack 誤読み上げ → ネイティブ `seek.min`/`max`＋`stateDescription`。
- **UI-027 [Medium]**: 小タップ領域・リップル欠如・選択状態未通知 → 40〜48dp 確保・`RippleDrawable`・`isSelected`/`stateDescription`。
- **UI-028 [Medium]**: `darkEditText` の `isSingleLine` による `inputType` 上書き＆文字数無制限 → `maxLines = 1`・`IME_ACTION_DONE`・`LengthFilter`。
- **UI-029 [Medium]**: `pillButton(selected=false)` が赤色削除ボタン等のアクセント色を無視 → `tintUnselected` 対応。
- **UI-030 [Low]**: `isLight()` のアルファ無視・Rec.601 誤差 → α不透明化 WCAG 2.1 判定へ統一。

### `SettingsDialog.kt`（13件）
- **UI-031 [High]**: 固定 `38dp` パディングによるノッチ/ナビ/IME 干渉 → `applySheetWindowInsets()`。
- **UI-032 [High]**: 136dp プレビューが常に横バー描画になり円形リング/ラップ点設定が確認不能だったバグ → `forceCircularMode = true` + 168dp 円形プレビュー。
- **UI-033 [High]**: `refreshAll()` でスクロール位置喪失＆タブ切替で古い `scrollY` 残留 → `preserveScroll` 切分け。
- **UI-034 [High]**: 横画面/分割画面で固定プレビューが設定領域を圧迫 → 横画面2ペイン自動分割。
- **UI-035 [High]**: ワンタップ即初期化（確認なし・エンジン/FGS 非同期） → 確認ダイアログ＋全同期。
- **UI-036 [High]**: カスタムカラーピッカーで `hexInput` カーソル飛び＆高頻度書込 → フラグ保護＋カーソル維持＋`SettingsStore` コアレス＋終了時 `flush()`。
- **UI-037 [High]**: Live Updates 再ON で FGS 未再起動 → 即時 `reconcileLiveUpdateService()`。
- **UI-038 [High]**: システムタブの権限・小窓状態が画面を開いたまま更新されないバグ → `refreshSystemStatus()` ライブ更新。
- **UI-039 [Medium]**: 初期表示/タブ切替/開閉だけで `onSettingsApplied()` を無駄連打 → 変更時のみ通知。
- **UI-040 [Medium]**: 触覚 OFF/0% 時のサブ設定無表示・テスト無反応 → 半透明化＋明示トースト。
- **UI-041 [Medium]**: 自動輝度ディムの常時点灯依存が不明瞭 → サブタイトル明示＋半透明化。
- **UI-042 [Medium]**: `String.format()` のデフォルトロケール依存 → `Locale.US` 固定。
- **UI-043 [Medium]**: ダイアログ内での向き変更にレイアウト未追従 → `OnLayoutChangeListener` 動的切替。

### `TimeAdjustDialog.kt`（11件）
- **UI-044 [High]**: WindowInsets 無視＆横画面高さ溢れ → `applySheetWindowInsets()`＋85%最大高制限。
- **UI-045 [High]**: `RUNNING` 中も偽「現在の停止タイム」を静止表示＆外部状態変化無視 → `ChronoListener`＋200ms ライブ更新＋状態別正確ラベル。
- **UI-046 [High]**: タイマーステッパー/プリセットが稼働中カウントダウンを無断 `reset(force=true)` 破棄 → 停止中は `adjustTimeNanos()` 非破壊調整、プリセットは確認ダイアログ。
- **UI-047 [High]**: インターバルスライダーが1ピクセルごとに `reset(force=true)`＆表示カード未更新 → ドラッグ中ライブ表示更新＋リリース時 `onCommit` 反映（非破壊）。
- **UI-048 [High]**: ステッパー連打ごとに全ビュー破棄再構築しタップ取りこぼし → `updateBigDisplayInPlace()` でテキストのみ即時更新。
- **UI-049 [High]**: マイルストーン間隔変更でエンジン基準未更新（`CORE-27` 連携修正）。
- **UI-050 [High]**: 6個横並びステッパーの狭幅/大文字折り返し崩壊 → 2行×3列グリッド化。
- **UI-051 [Medium]**: 1秒クランプ後の `+10s`/`+1m` が `:x1`（11秒/1:01）へ固定されるバグ → 1秒からの正加算は切りの良い値へスナップ。
- **UI-052 [Medium]**: 停止中ストップウォッチ減算のラップ下限到達無案内＆小数非表示 → 到達トースト＋1/100秒表示。
- **UI-053 [Medium]**: Overtime トグル切替が稼働/超過中エンジンへ即反映されないバグ → `onSettingsChanged()` 即再調整。
- **UI-054 [Low]**: リセット後冗長 `syncModeConfigFromSettings()` ＆特大数値折り返し → 削除＋`maxLines=1`。

### `LapAnalysisDialog.kt`（9件）
- **UI-055 [High]**: 未追跡メモ編集 `AlertDialog` のリーク/重複＆リセット後別セッション上書き → 追跡管理＋`recordedEpochMillis`/`splitNanos` 一致検証。
- **UI-056 [High]**: 300ms 距離デバウンス中のコピー/保存/終了/更新で古い距離が使われるバグ → `currentDistanceMeters` 直参照＋事前 `flushDistanceImmediately()`。
- **UI-057 [High]**: `updatePaceText` が `IDLE` タイマー残時間にフォールバックし偽ペース表示 → `totalElapsedNanos` 専用化。
- **UI-058 [High]**: 固定パディングによる WindowInsets 干渉 → `applySheetWindowInsets()`。
- **UI-059 [High]**: 履歴保存の二重タップ未防止＆UIスレッド同期 SQLite 書込 → `isSavingHistory` ガード＋専用スレッド非同期保存。
- **UI-060 [High]**: 固定幅 dp 列の μs/時間/#1000+ 折り返しクリップ → ウェイト配分列＋`maxLines=1`＋μs 自動縮小。
- **UI-061 [High]**: 計測中のライブペース静止＆2ラップ未満で空 `sparkBox` 枠が残留 → 500ms ライブ更新＋`sparkBox` ごと非表示。
- **UI-062 [Medium]**: 距離小数 `.toInt()` 切捨て＆`NaN`/`Infinity` 入力許容 → 小数保持整形＋有限値サニタイズ。
- **UI-063 [Medium]**: `hasStableIds` 欠落によるスクロール飛び＆6セル統計ビュー毎回全破棄 → `hasStableIds=true`＋インプレース更新。

### `HistoryDialog.kt`（9件）
- **UI-064 [High]**: 3種の未追跡子 `AlertDialog` リーク＆連打による多重詳細ダイアログ → `showTrackedChild()` 一元管理＋200ms 連打抑止。
- **UI-065 [High]**: 確認なしワンタップ永久削除＆削除ボタン赤色無効 → 確認ダイアログ＋鮮明レッド `tintUnselected`。
- **UI-066 [High]**: 検索・タグ絞り込みで比較選択が消えタグ横断比較不能 → 絞り込み時は選択維持（削除時のみ除去）。
- **UI-067 [High]**: 検索1文字ごとの UI スレッド同期 SQLite 実行＆`LIKE` 未エスケープ → 180ms デバウンス＋バックグラウンド `dbExecutor`＋世代キャンセル。
- **UI-068 [High]**: 詳細ダイアログの横画面溢れ・「閉じる」欠如・1万ラップ TextView OOM → 可変高スクロール＋「閉じる」追加＋画面表示200ラップ上限（コピーは全件）。
- **UI-069 [High]**: タグバーの毎回全再構築による横スクロール初期化＆WindowInsets 無視 → インプレース選択切替＋`applySheetWindowInsets()`。
- **UI-070 [Medium]**: 履歴2件未満での比較モード突入・null 詳細フォールバック破綻 → 件数チェック＋丁寧なトースト案内。
- **UI-071 [Medium]**: タグ編集で `#` 二重化 (`##tag`)・検索0件時の誤メッセージ → 先頭 `#` 自動トリム＋検索/空履歴メッセージ分離。
- **UI-072 [Medium]**: `SessionAdapter` のスクロール毎 `GradientDrawable` 新規生成・固定オレンジ色・`hasStableIds`/省略記号欠落 → キャッシュ Drawable 再利用・選択アクセント色動的ブレンド・`hasStableIds=true`・`ellipsize=END`。

---

## 参考：v2.0.0 初期監査で修正済みの 30 件（`BUG-01` .. `BUG-30`）

| 重大度 | 件数 | 主な修正内容 |
|---|---:|---|
| **Critical** | 12件 | `ChronoEngine` 同期化・ゼロコピーラップ・`BOOT_COUNT` フォールバック・Overtime 永続化・`Long` マイルストーン・O(1) インターバル・FGS 契約・小窓スレッド安全化/画面内クランプ/権限保護・`SQLiteStatement.use`・履歴 N+1 解消 |
| **High** | 11件 | モード切替自動保存・IDLE リセット no-op・ラップ下限保護・`DateTimeFormatter` 化・ダイアログリーク防止・音量キー保護・`ViewHolder`・比較ID同期・距離デバウンス・通知レート制御・Android 17 `MetricStyle` |
| **Medium** | 7件 | ウィジェット `PRESTART`/Overtime・QS タイル `FINISHED`・`DisplayGuard` 最適化・`FontManager` スレッド安全化・非同期チェックポイント・`TimeCharBuffer`・`SparklineView` フラットライン中央描画 |
