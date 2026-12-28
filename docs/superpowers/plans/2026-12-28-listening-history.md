# Listening History Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Clay approved the plan and chose that method on 2026-12-28. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Kiln records every listen on the device (what played, why it started, why it ended, how much was heard), keeps playing in the background on Android, and lets the listener see, export and delete the record.

**Architecture:** Each player reports what happens to a `PlaybackEventSink`, in order and without suspending. A shared, pure-Kotlin `ListenTracker` turns those events into `Listen` rows, and `ListenRecorder` saves them through the existing single-writer `DatabaseWriter`. The players never touch the database, and the tracker never touches a clock.

**Tech Stack:** Kotlin Multiplatform, SQLDelight 2.3.2 (sqlite-3-18 dialect), kotlinx-coroutines channels, Media3 1.10.1 (`exoplayer`, `session`), kotlinx-serialization, kotlin-inject, Compose Multiplatform, kotlin.test + JUnit4 + Robolectric.

**Spec:** [`../specs/2026-12-27-ai-assistant-and-listening-history-design.md`](../specs/2026-12-27-ai-assistant-and-listening-history-design.md), step 1 of §5: all of §6 except merge and `taste_action`, plus the backup rules in §11. Read §6 and §7.1 before Task 1.

## Before you start

1. PR #41 (spec and this plan) is merged. Work from the latest `main`.
2. **#37 comes before Task 6.** Task 6 is written against the desktop player on `phase-2b/issue-37-wasapi-shared`, which rewrites most of the code it hooks into. Clay confirmed on 2026-12-28 that this branch is what ships. It needs its smoke test (Task 9 of `docs/superpowers/plans/2026-09-23-issue-37-wasapi-shared.md`, on the branch) and a merge. Tasks 1–5 don't depend on it. If it isn't merged when you reach Task 6, stop and ask Clay. Don't write Task 6 against the old player.
3. Two pull requests. **PR A** (Tasks 1–8, branch `phase-2b/listening-history`) starts the recording, so it ships first. **PR B** (Tasks 9–13, branch `phase-2b/history-export`) adds export, delete and the history screen.

## Global Constraints

- **Gradle on Clay's desktop (PowerShell):** set `$env:JAVA_HOME = (Get-Item 'C:\Program Files\Eclipse Adoptium\jdk-21*')[-1].FullName` first. JDK 25 hangs the daemon. If every Android AAR fails to transform, run once with `--refresh-dependencies`.
- **Full build, after every task:** `.\gradlew :app-android:assembleDebug :app-desktop:assemble :data:library:build :audio:playback:build :ui:components:desktopTest :app-desktop:test :app-android:testDebugUnitTest`
- Every database write goes through `DatabaseWriter.write { }`. Its block never suspends.
- `PlaybackEventSink.report` never suspends, blocks or throws. A failed history write is logged and never affects playback.
- `PlatformPlayer` gets no new members.
- Store facts only. Opinions ("a real skip") belong to step 4.
- No `INTERNET` permission. Nothing leaves the device except files the listener asks for.
- Never commit a real history, a database pulled from a device, or an export. Test data is made up.
- SQL dialect is sqlite-3-18: no `ON CONFLICT DO UPDATE`, no window functions.
- JUnit4 `@Test` functions return `Unit`. No `Thread.sleep` in tests. `:ui:components` treats warnings as errors.
- One change per commit, with the trailers from the session's attribution reminder.

## Review Focus

1. **A song with no known length** (duration missing or 0): it must not count as heard after one second. Pinned in Task 1.
2. **Phone volume at zero, or Kiln muted:** the song moves but nothing is heard, so time heard doesn't grow. Pinned in Tasks 2 and 4.
3. **Pressing play on earbuds after a long pause with the app closed:** sound comes out and the listen is recorded. Pinned in Task 5, checked on the phone in Task 8.
4. **Deleting history while a song from it is still playing:** it stays deleted and isn't counted when it ends, and the next song records normally. Pinned in Tasks 1, 3 and 11.
5. **The weekly export folder is gone, or history is deleted after a weekly export:** the listener sees an error, and the weekly file doesn't keep what they deleted. Pinned in Tasks 10 and 11.

## Decisions this plan adds to the spec

- **A heard song is never also a skip.** §7.1's two definitions overlap for songs under a minute, for example 25 of 40 seconds heard and then Next. `completed` wins.
- **Unknown length:** `completed` needs 4 minutes heard, or reaching the end.
- **Interrupted rows** get `ended_at_ms = played_at_ms + play_duration_ms`, since the real end isn't known.
- **A table ships with the code that first writes it.** `taste_action` waits for step 3. The record of deletions arrives in Task 11 as its own migration.
- **`idle_ms`** counts from the last use of any player control, in the app, the notification or on headphones. It is 0 for `picked`, `next` and `previous`.
- **Turning recording back on** starts with the next song, not partway through the current one.
- **`context_ref` isn't exported yet.** It holds local ids, which mean nothing in another file, and nothing sets it before step 3.
- **The two player disagreements in §3 stay as they are** until step 3. The history records what each player really did.

## File map

`…/library/` is `data/library/src/commonMain/kotlin/com/clayworks/kiln/library/`. `…/playback/` is `audio/playback/src/<sourceSet>/kotlin/com/clayworks/kiln/audio/playback/`.

| File | Job |
|---|---|
| `…/library/history/PlayOrigin.kt`, `Listen.kt` | The vocabulary: enums, origin, one listen |
| `…/library/history/ListenStore.kt`, `ListeningHistoryStore.kt` | Saving rows and keeping the track counters right |
| `…/playback/history/PlaybackEvent.kt`, `ListenTracker.kt` (commonMain) | Events in, rows out |
| `…/playback/history/ListenRecorder.kt`, `ListenEnvironment.kt` (commonMain) | Queueing, timestamps, saving |
| `…/playback/history/ExoHistoryReporter.kt`, `AndroidListenEnvironment.kt` (androidMain) | ExoPlayer callbacks to events |
| `JavaSoundPlayerImpl.kt`, `…/playback/history/DesktopListenEnvironment.kt` (desktopMain) | Desktop actor to events |
| `app-android/…/playback/PlaybackService.kt`, `PlaybackServiceConnection.kt` | Background playback |
| `…/library/history/HistoryExporter.kt`, `WeeklyExport.kt`, `HistoryLog.kt` | Export, weekly export, reading and deleting |
| `ui/components/…/history/HistoryScreen.kt`, `HistoryUiState.kt` | The history screen |

---

# PR A: recording

### Task 1: The table, the types and the store

**Files:**
- Create: `data/library/src/commonMain/sqldelight/com/clayworks/kiln/data/library/db/migrations/4.sqm`, `data/library/src/commonMain/sqldelight/databases/5.db` (generated)
- Create: `…/library/history/PlayOrigin.kt`, `Listen.kt`, `DeviceId.kt`, `ListenStore.kt`, `ListeningHistoryStore.kt`
- Modify: `…/db/listening_history.sq` (rewrite; its current queries have no callers), `…/library/source/MediaItem.kt`
- Test: `data/library/src/commonTest/…/library/history/ListenTest.kt`, `data/library/src/desktopTest/…/library/history/ListeningHistoryStoreTest.kt`, `DeviceIdTest.kt`, `HistoryMigrationTest.kt`

**Interfaces:**
- Consumes: `DatabaseWriter.write`, `trackQueries.markPlayed(playedAtMs, id)`, `trackQueries.markSkipped(id)`.
- Produces, in package `com.clayworks.kiln.library.history`:

```kotlin
// Each enum carries `val stored: String`, the lowercase word from spec §6.1, and a
// companion `fromStored(String)`. Store `stored`, never `name`.
enum class ContextType { Library, Search, Album, Artist, Playlist, Assistant, Unknown }
enum class ChosenAs { Tapped, Collection, Queued, None }
enum class StartCause { Picked, Continued, Next, Previous, Repeated }
enum class EndCause { Finished, Next, Previous, Replaced, Stopped, Error, Interrupted }
enum class OutputKind { Speaker, Wired, Usb, Bluetooth, Unknown }

data class PlayOrigin(val contextType: ContextType, val contextRef: String? = null, val chosenAs: ChosenAs = ChosenAs.None) {
    companion object { val Unknown = PlayOrigin(ContextType.Unknown) }
}

data class Listen(
    val trackId: Long, val playedAtMs: Long, val utcOffsetMin: Int, val endedAtMs: Long?,
    val heardMs: Long, val trackDurationMs: Long?, val endPositionMs: Long,
    val origin: PlayOrigin, val startCause: StartCause, val endCause: EndCause?,
    val queueKey: String, val queueIndex: Int, val shuffle: Boolean,
    val restarts: Int, val skippedAheadMs: Long, val idleMs: Long, val output: OutputKind,
) { val completed: Boolean; val earlySkip: Boolean }

interface ListenStore {
    suspend fun closeInterrupted()
    /** Inserts when [rowId] is null, otherwise updates that open row. Returns the row id. */
    suspend fun save(rowId: Long?, listen: Listen): Long
}
/** Random, made once per install. Kept in a file, not in the database: see below. */
@JvmInline value class DeviceId(val value: String)
fun loadDeviceId(file: java.io.File): DeviceId   // reads it, or makes one and writes it

class ListeningHistoryStore(db: KilnDatabase, writer: DatabaseWriter, deviceId: DeviceId) : ListenStore
```

`MediaItem` gains a last property, `val origin: PlayOrigin = PlayOrigin.Unknown`.

The device id can't live in the database. A phone-to-phone copy carries the whole database, so both phones would then record under one id and overwrite each other's weekly export. Android keeps it in `context.noBackupFilesDir/device-id`, which no backup or transfer ever copies; desktop keeps it in `device-id` next to the database. Copied rows keep the id they were recorded under.

- [ ] **Step 1: Write `ListenTest`**

| Test | heard / length / end | `completed` | `earlySkip` |
|---|---|---|---|
| more than half | 91 s / 180 s / next | true | false |
| exactly half | 90 s / 180 s / next | false | false |
| over four minutes of a long song | 241 s / 3600 s / next | true | false |
| short song, both rules apply | 25 s / 40 s / next | true | false |
| early skip | 12 s / 180 s / next | false | true |
| early skip by picking another | 12 s / 180 s / replaced | false | true |
| 30 seconds isn't early | 30 s / 180 s / next | false | false |
| stopped early isn't a skip | 12 s / 180 s / stopped | false | false |
| no length, one second heard | 1 s / null / next, and 1 s / 0 / next | false | true |
| no length, reached the end | 100 s / null / finished | true | false |

- [ ] **Step 2: Write `ListeningHistoryStoreTest`** using `TestDb` and a `DatabaseWriter(db, Dispatchers.Unconfined)`

| Test | Asserts |
|---|---|
| `first save inserts an open row` | every column matches; enums stored as their `stored` text; `ended_at_ms` null; `source = 'local'` |
| `checkpoint updates the same row` | one row, new `play_duration_ms`, `play_count = 0` |
| `closing a heard song counts one play` | `play_count = 1`, `last_played_ms = playedAtMs`, `skip_count = 0` |
| `closing an early skip counts one skip` | `skip_count = 1`, `play_count = 0`, `last_played_ms` null |
| `a closed row never changes` | a second save with the same id changes neither the row nor the counters |
| `a deleted open row stays deleted` | delete the row, close it: no rows, counters 0 |
| `closeInterrupted closes and counts` | open row, 100 s of 180 s heard: `end_cause = 'interrupted'`, `ended_at_ms = played_at_ms + 100_000`, `play_count = 1` |
| `rows keep the id they were recorded under` | save a row with id `old`; a store with id `new` closes it and saves another: the first row still says `old`, the second says `new` |
| `finding open rows uses the index` | `EXPLAIN QUERY PLAN` for `selectOpen` mentions `history_open` |

- [ ] **Step 3: Write `DeviceIdTest`:** no file makes one and writes it; loading again gives the same id; a blank file is replaced; a file that can't be written still gives an id and doesn't throw. Write **`HistoryMigrationTest`**: copy `src/commonMain/sqldelight/databases/4.db` to a temp file, open it without a schema, insert an artist and a track, run `KilnDatabase.Schema.migrate(driver, 4, 5)`. Assert the track is still there and `ListeningHistoryStore.save(null, …)` works.

- [ ] **Step 4: Run them.** `.\gradlew :data:library:desktopTest --tests "*library.history*"`. Expected: compile failure, types missing.

- [ ] **Step 5: Write the schema.** `4.sqm` is `DROP TABLE listening_history;` followed by exactly this, and `listening_history.sq` starts with the same statements:

```sql
CREATE TABLE listening_history (
    id                 INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    track_id           INTEGER NOT NULL REFERENCES track(id),
    played_at_ms       INTEGER NOT NULL,
    utc_offset_min     INTEGER NOT NULL,
    ended_at_ms        INTEGER,
    play_duration_ms   INTEGER NOT NULL,
    track_duration_ms  INTEGER,
    end_position_ms    INTEGER NOT NULL,
    completed          INTEGER NOT NULL,
    chosen_as          TEXT    NOT NULL,
    start_cause        TEXT    NOT NULL,
    end_cause          TEXT,
    context_type       TEXT    NOT NULL,
    context_ref        TEXT,
    queue_key          TEXT    NOT NULL,
    queue_index        INTEGER NOT NULL,
    shuffle            INTEGER NOT NULL,
    restarts           INTEGER NOT NULL,
    skipped_ahead_ms   INTEGER NOT NULL,
    idle_ms            INTEGER NOT NULL,
    output             TEXT    NOT NULL,
    device_id          TEXT    NOT NULL,
    source             TEXT    NOT NULL DEFAULT 'local'
);
CREATE INDEX history_played_at_desc ON listening_history(played_at_ms DESC);
CREATE INDEX history_track_played_at_desc ON listening_history(track_id, played_at_ms DESC);
CREATE INDEX history_open ON listening_history(played_at_ms) WHERE ended_at_ms IS NULL;
```

Queries: `insert`, `lastInsertRowId`, `selectOpen` (all open rows), `selectOpenById`, `updateOpen` (`WHERE id = :id AND ended_at_ms IS NULL`; sets the end, heard, position, completed, end cause, restarts and skipped-ahead columns). Replace the header's "rows are immutable once written" with: an open row is updated until it closes, and a closed row never changes.

- [ ] **Step 6: Implement the types and the store.** `save` with an id reads `selectOpenById` first, inside the same `write { transaction { } }`, and does nothing if the row is gone or closed. That is what makes deletes stick and counts happen once.

- [ ] **Step 7: Generate the snapshot.** `.\gradlew :data:library:generateCommonMainKilnDatabaseSchema`. Expected: `databases/5.db` appears. Then `.\gradlew :data:library:verifyCommonMainKilnDatabaseMigration`. Expected: BUILD SUCCESSFUL.

- [ ] **Step 8: Run Step 4 again.** Expected: PASS. Run the full build. Commit `feat(library): listening history table, types and store`.

---

### Task 2: `ListenTracker`

**Files:**
- Create: `…/playback/history/PlaybackEvent.kt`, `ListenTracker.kt` (commonMain)
- Test: `audio/playback/src/commonTest/kotlin/com/clayworks/kiln/audio/playback/history/ListenTrackerTest.kt`

**Interfaces:**
- Consumes: Task 1 types.
- Produces, in package `com.clayworks.kiln.audio.playback.history`:

```kotlin
/** [origin] comes from the queue item. [durationMs] is null when unknown or 0. */
data class TrackRef(val trackId: Long, val durationMs: Long?, val origin: PlayOrigin)

sealed interface PlaybackEvent {
    /** [track] became current. [leftAtMs] is where the previous song was left, if the player knows. */
    data class SongChanged(
        val track: TrackRef?, val queueIndex: Int, val cause: StartCause,
        val startsQueue: Boolean, val playing: Boolean, val shuffle: Boolean, val leftAtMs: Long?,
    ) : PlaybackEvent
    data class PlayIntent(val playing: Boolean, val positionMs: Long, val byListener: Boolean) : PlaybackEvent
    data class Progress(val positionMs: Long, val audible: Boolean) : PlaybackEvent
    data class Seeked(val fromMs: Long, val toMs: Long) : PlaybackEvent
    data class Ended(val cause: EndCause, val positionMs: Long?) : PlaybackEvent
    /** Any other use of a control: volume, repeat, shuffle. Only resets the idle clock. */
    data object Touched : PlaybackEvent
}
fun interface PlaybackEventSink {
    fun report(event: PlaybackEvent)
    companion object { val None = PlaybackEventSink { } }
}
/** [output] is only read when a row opens. */
data class Moment(val wallMs: Long, val elapsedMs: Long, val utcOffsetMin: Int, val output: OutputKind)

class ListenTracker(newQueueKey: () -> String) {
    /** Row versions to save, oldest first. A version with endedAtMs set closes the row. */
    fun on(event: PlaybackEvent, at: Moment): List<Listen>
    fun setRecording(enabled: Boolean, at: Moment): List<Listen>
}
```

**Rules:**
1. A `SongChanged` closes the open row first. The new song's cause gives the old row's end: Picked → Replaced, Continued or Repeated → Finished, Next → Next, Previous → Previous.
2. A row opens when the current song is meant to play: at once if `playing`, otherwise at the next `PlayIntent(true)`. A song that never gets that far leaves no row.
3. After `Ended`, the same song can play again. The next `PlayIntent(true)` opens a new row with start cause Picked and the same origin.
4. The first `Ended` wins. With no open row it does nothing.
5. Time heard is the sum of forward movement while playing and audible, up to and including the closing position, and never more than the time spent playing since the row opened. Apply that cap to the running total, not to each step: timer jitter would otherwise lose about 2%.
6. `Progress.audible` sets the audible flag for the movement it reports and until the next `Progress`. It starts true.
7. `Seeked` moves the position without adding time heard. Forward adds to `skippedAheadMs`. Landing under 3 s after 30 s or more heard since the row opened or last restarted adds one to `restarts`.
8. A row is emitted when it opens, about every 15 s while playing, on pause, on seek, and when it closes.
9. Two rows never share a `playedAtMs`, because step 4's merge matches on it: if the clock hasn't moved since the previous row, add 1 ms. `endedAtMs` is never before `playedAtMs`.

- [ ] **Step 1: Write `ListenTrackerTest`.** Write a small script helper in the test file that holds the clock and offers `pick(track)`, `change(track, cause)`, `playTo(positionMs)` (a `Progress` every 250 ms, clock moving with it) and `wait(ms)`, and collects the last version of each row. Songs are 180 s unless noted.

| Test | Script | Asserts |
|---|---|---|
| `plays through to the next` | pick A, play to 180 s, Continued to B, play to 10 s, Ended Stopped | A heard 180 s, finished, completed. B continued, heard 10 s, stopped |
| `next and previous` | A to 12 s, Next to B, 5 s, Previous to A, Stopped | ends next, previous, stopped; starts picked, next, previous |
| `picking something else` | A to 20 s, pick B | A replaced; different `queueKey`; B `queueIndex` as reported |
| `one queue keeps its key` | A Continued to B | same `queueKey` |
| `rapid skipping keeps every song` | 6 Next with the clock standing still | 7 rows, heard 0, all `playedAtMs` different |
| `a pause isn't listening` | 20 s, pause, wait 60 s, resume, to 50 s | one row, heard 50 s |
| `skipping ahead` | 20 s, seek to 100 s, to 110 s | heard 30 s, skipped 80 s, restarts 0 |
| `going back` | 50 s, seek to 30 s, to 60 s | heard 80 s, skipped 0, restarts 0 |
| `restarting` | 40 s, seek to 0, 10 s, seek to 0 | restarts 1, heard 50 s |
| `silence isn't listening` | 20 s, 30 s inaudible, 10 s audible | heard 30 s |
| `repeating a song` | A to the end, Repeated to A | first finished, second start repeated |
| `next while paused` | A 10 s, pause, Next to B with `playing = false`, wait 5 s, PlayIntent true | A ends next; B starts next, `playedAtMs` at the play |
| `cued but never played` | SongChanged with `playing = false`, then pick B | no row for A |
| `won't open` | pick A, Ended Error at 0 | one row, error, heard 0, neither completed nor early skip |
| `first end wins` | Ended Finished, Ended Stopped | one row, finished |
| `played again after the end` | Ended Finished, PlayIntent true at 0 | second row, picked, same origin |
| `saves as it goes` | play to 40 s | open versions at 0, about 15 s and about 30 s |
| `saves on pause and seek` | pause at 7 s; seek at 9 s | a version at each |
| `never more than time passed` | position jumps 60 s in 1 s | heard at most 1 s |
| `timer jitter loses nothing` | 1000 steps of 250 ms, the clock alternating 240 and 260 ms | heard exactly 250 s |
| `idle time` | Touched, wait 3 h, Continued to B, then Next to C | B idle 10 800 000, C idle 0 |
| `focus regained isn't a touch` | pause and play with `byListener = false` | next Continued row's idle counts from the last real touch |
| `recording off` | off at 20 s, more events, on, more events, Next to B | A stopped at 20 s; nothing until B, which records |
| `no track id` | SongChanged with `track = null` while A plays | A closes; nothing opens |
| `clock set back` | wall clock drops an hour mid-song | `endedAtMs >= playedAtMs`, heard unaffected |

- [ ] **Step 2: Run.** `.\gradlew :audio:playback:desktopTest --tests "*ListenTrackerTest*"`. Expected: compile failure.
- [ ] **Step 3: Implement** the types and `ListenTracker`. No clock, no coroutines, no logging inside.
- [ ] **Step 4: Run again.** Expected: PASS. Full build. Commit `feat(player): ListenTracker turns playback events into listens`.

---

### Task 3: `ListenRecorder` and the setting

**Files:**
- Create: `…/playback/history/ListenRecorder.kt`, `ListenEnvironment.kt` (commonMain)
- Modify: `…/library/settings/SettingsRepository.kt`, `SettingsRepositoryImpl.kt`, `internal/Keys.kt`, and the three test stubs that implement the interface (`JavaSoundPlayerActorTest`, `JavaSoundPlayerImplTest`, `Media3ExoPlayerImplTest`)
- Test: `audio/playback/src/commonTest/…/history/ListenRecorderTest.kt`, `SettingsRepositoryImplTest.kt`

**Interfaces:**
- Consumes: `ListenStore`, `ListenTracker`.
- Produces:

```kotlin
interface ListenEnvironment {
    fun wallMs(): Long = System.currentTimeMillis()
    fun utcOffsetMin(wallMs: Long): Int = java.util.TimeZone.getDefault().getOffset(wallMs) / 60_000
    fun elapsedMs(): Long          // monotonic
    fun output(): OutputKind
}
class ListenRecorder(
    store: ListenStore, recordHistory: Flow<Boolean>, environment: ListenEnvironment,
    newQueueKey: () -> String = { java.util.UUID.randomUUID().toString() },
) : PlaybackEventSink {
    fun start(scope: CoroutineScope)
    /** Runs [block] after everything reported so far is saved and before anything reported later. */
    suspend fun runInOrder(block: suspend () -> Unit)
    suspend fun flush() = runInOrder { }
}
// SettingsRepository, stored as "record_history", default true
val recordHistory: Flow<Boolean>
suspend fun setRecordHistory(enabled: Boolean)
```

`report` stamps the `Moment` on the caller's thread and puts it on one unlimited channel with a single reader. It asks for `output()` only on `SongChanged` and `PlayIntent`; that call isn't free on Android, and `Progress` arrives four times a second. The reader first runs `closeInterrupted()`, then reads the setting, then takes events. Setting changes go through the same channel, and so does `runInOrder`: Task 11 deletes through it. Otherwise a song whose opening event is still waiting behind a library scan would be written back just after its history was deleted.

- [ ] **Step 1: Write `ListenRecorderTest`** (`runTest`, a `FakeListenStore` that records calls)

| Test | Asserts |
|---|---|
| `closes leftovers before anything else` | events reported before `start` are saved after `closeInterrupted` |
| `one row per song` | saves go null, 1, 1 for the first song, then null for the second |
| `a failing store doesn't stop recording` | the first save throws; the next checkpoint is saved |
| `off means nothing is saved` | setting false from the start: no saves |
| `turning it off closes the open row` | last save has end cause stopped |
| `report never waits` | the store hangs forever; 10 000 reports return |
| `flush waits for earlier events` | after `flush`, the last reported event is in the store |
| `runInOrder keeps the order` | hold the first save; report song A, call `runInOrder`, report song B, let go: the store sees A opened, then the block, then B opened |
| `a failing block doesn't stop recording` | the caller gets the exception; the next event is saved |

Add to `SettingsRepositoryImplTest`: `recordHistory` is true by default and reads back false after `setRecordHistory(false)`.

- [ ] **Step 2: Run.** `.\gradlew :audio:playback:desktopTest --tests "*ListenRecorderTest*" :data:library:desktopTest --tests "*SettingsRepositoryImplTest*"`. Expected: compile failure.
- [ ] **Step 3: Implement.** Catch and log everything except `CancellationException` around each store call.
- [ ] **Step 4: Run again.** Expected: PASS. Full build. Commit the setting and the recorder separately.

---

### Task 4: Android reports from ExoPlayer

**Files:**
- Create: `…/playback/history/ExoHistoryReporter.kt`, `AndroidListenEnvironment.kt` (androidMain)
- Modify: `Media3ExoPlayerImpl.kt`, `AndroidAppGraph.kt`, `KilnApplication.kt`, `gradle/libs.versions.toml`, `audio/playback/build.gradle.kts`
- Test: `audio/playback/src/commonTest/…/history/PlayerHistoryScenarios.kt`, `audio/playback/src/androidHostTest/…/history/Media3HistoryTest.kt`, `OutputKindTest.kt`

**Interfaces:**
- Consumes: `PlaybackEventSink`, `ListenRecorder`, `MediaItem.origin`.
- Produces:

```kotlin
class Media3ExoPlayerImpl(
    context: Context, source: MusicSource, settings: SettingsRepository, rgProcessor: ReplayGainProcessor,
    history: PlaybackEventSink,
    configurePlayer: ExoPlayer.Builder.() -> Unit = {},   // applied last; tests swap clock and renderers
) : PlatformPlayer { internal val exo: ExoPlayer }

internal class ExoHistoryReporter(
    exo: ExoPlayer, queueItems: () -> List<MediaItem>, sink: PlaybackEventSink, streamVolume: () -> Int,
) : Player.Listener {
    fun expectPick()   // skipTo calls this right before exo.seekTo
    fun tick()         // the existing 250 ms position ticker calls this
}
class AndroidListenEnvironment(context: Context) : ListenEnvironment   // SystemClock.elapsedRealtime()
internal fun outputKind(deviceTypes: List<Int>): OutputKind            // bluetooth > usb > wired > speaker
// AndroidAppGraph
abstract val listenRecorder: ListenRecorder
```

Shared test contract, reused by Task 6:

```kotlin
data class TestSong(val id: Long, val origin: PlayOrigin = PlayOrigin.Unknown, val playable: Boolean = true)  // 40 s each
interface PlayerHarness {
    val player: PlatformPlayer
    fun listens(): List<Listen>                    // last version of each row, in start order
    suspend fun load(songs: List<TestSong>, startIndex: Int = 0)
    suspend fun playTo(positionMs: Long)           // returns with a fresh Progress reported
    suspend fun finishSong()
    suspend fun close()
}
abstract class PlayerHistoryScenarios { abstract fun newHarness(): PlayerHarness }
```

**What reports what:**

| ExoPlayer callback | Event |
|---|---|
| `onPositionDiscontinuity`, same item, reason SEEK or SEEK_ADJUSTMENT | `Seeked(old, new)` |
| `onPositionDiscontinuity`, anything else | none; remember the old index and position for the transition that follows |
| `onMediaItemTransition`, PLAYLIST_CHANGED | `SongChanged(Picked, startsQueue = true)` |
| … AUTO / REPEAT | `Continued` / `Repeated` |
| … SEEK | `Picked` after `expectPick()`; otherwise compare with the timeline's next and previous index: `Next`, `Previous`, else `Picked`. Ask with REPEAT_MODE_ALL when that mode is on and REPEAT_MODE_OFF otherwise, because repeat-one would name the same song |
| … with a null item | `Ended(Replaced)` |
| `onPlayWhenReadyChanged` | `PlayIntent`; `byListener` for USER_REQUEST and REMOTE |
| state ENDED | `Ended(Finished)` |
| state IDLE | `Ended(Error)` if `exo.playerError != null`, else `Ended(Stopped)` |
| state leaves IDLE or ENDED while `playWhenReady` | `PlayIntent(true, byListener = true)` |
| repeat, shuffle, Kiln's volume | `Touched` |
| `tick()` while `isPlaying` | `Progress`; audible when `exo.volume > 0` and `STREAM_MUSIC` volume > 0 |

`SongChanged.playing` is `exo.playWhenReady`, except it is false when the player is idle and this isn't a new queue: after an error Next moves on but nothing plays until step 2 adds skip-ahead on Android.

- [ ] **Step 1: Add test dependencies:** `androidx.media3:media3-test-utils` and `media3-test-utils-robolectric` at the `androidx-media3` version, to `androidHostTest` only.

- [ ] **Step 2: Write `PlayerHistoryScenarios`** (each is a `@Test` in the abstract class; times ±1 s)

| Scenario | Expected rows |
|---|---|
| three songs play through | picked, continued, continued; all finished, 40 s; one queue key; indexes 0, 1, 2 |
| Next at 10 s, Previous at 5 s, stop | next 10 s; previous 5 s; stopped |
| another queue loaded at 15 s | replaced 15 s; new queue key |
| an empty queue loaded at 15 s (the same path as nothing resolving) | one row, replaced; state is `Idle` |
| pause at 10 s, resume, to 20 s | one row, 20 s |
| 5 s, seek to 30 s, to 35 s | heard 10 s, skipped 25 s |
| 35 s, seek to 0, to 5 s | heard 40 s, restarts 1 |
| repeat-one, let it finish once | finished, then repeated |
| 10 s, mute, to 20 s, unmute, to 30 s | heard 20 s |
| songs from different places in one queue | each row has its own song's origin |
| the only song won't open | one row, error, heard 0 |
| pause, Next, play | first ends next; second starts next |

- [ ] **Step 3: Write `Media3HistoryTest : PlayerHistoryScenarios`** under Robolectric. It builds the player with `FakeClock(true)` and `CapturingRenderersFactory`, uses the `ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()` rule, plays silent 40 s WAV files it writes to a temp folder, and moves with `TestPlayerRunHelper.advance(exo).untilPositionAtLeast(…)`. The harness feeds events to a `ListenTracker` directly and moves its own elapsed clock 60 s before each event, so the cap never decides a result here (Task 2 covers it). Release every player in `@After`: two sessions can't share an id. Add Android-only tests:
  - `headphone next is recorded`: `exo.seekToNextMediaItem()` without going through Kiln gives end cause next.
  - `next during repeat-one moves on`: second row is the next song, start next.
  - `phone volume at zero hears nothing`: `STREAM_MUSIC` set to 0 with `AudioManager`, play to 20 s, heard 0.
  - `skipTo is a pick`: `skipTo(1)` from index 0 gives start picked.

  `OutputKindTest`: each `AudioDeviceInfo.TYPE_*` maps as named; USB headset plus speaker is `usb`; an empty list is `unknown`.

- [ ] **Step 4: Run.** `.\gradlew :audio:playback:testAndroidHostTest --tests "*history*"`. Expected: compile failure.
- [ ] **Step 5: Implement.** In `loadQueue`, when nothing resolves, call `exo.clearMediaItems()`, then `exo.stop()`, then publish the empty queue, so the transition callback can't overwrite its index. Today the old song keeps playing under an empty queue. Also set `MediaMetadata.title` on each item, since Task 5's notification needs it; artist and art come from the file's own tags. On API 33+ `AndroidListenEnvironment` asks `getAudioDevicesForAttributes` for media usage, below that `getDevices(GET_DEVICES_OUTPUTS)`.
- [ ] **Step 6: Wire it.** The graph provides one `DeviceId` from `noBackupFilesDir` (exposed as `abstract val deviceId`; `AndroidAppGraphTest` checks that file holds it, which is what keeps it out of transfers), one `ListeningHistoryStore`, one `ListenRecorder`, and passes the recorder to the player. `KilnApplication.onCreate` calls `graph.listenRecorder.start(appScope)` right after `graph.player`.
- [ ] **Step 7: Run Step 4 again** plus `Media3ExoPlayerImplTest` (its players now take `PlaybackEventSink.None`) and `AndroidAppGraphTest`. Expected: PASS. Full build. Commit the nothing-resolves fix on its own, then the reporting.

---

### Task 5: Background playback and backup rules

**Files:**
- Create: `app-android/src/main/kotlin/com/clayworks/kiln/playback/PlaybackService.kt`, `PlaybackServiceConnection.kt`
- Create: `app-android/src/main/res/xml/data_extraction_rules.xml`, `xml/backup_rules.xml`, `xml-v28/backup_rules.xml`
- Modify: `AndroidManifest.xml`, `MainActivity.kt`, `KilnApplication.kt`, `AndroidAppGraph.kt`, `Media3ExoPlayerImpl.kt`
- Test: `app-android/src/test/kotlin/com/clayworks/kiln/playback/PlaybackServiceConnectionTest.kt`, `AndroidAppGraphTest.kt`

**Interfaces:**
- Consumes: `Media3ExoPlayerImpl` from Task 4.
- Produces:

```kotlin
// Media3ExoPlayerImpl: constructor gains `sessionActivity: PendingIntent? = null` before configurePlayer
val session: MediaSession
val wantsToPlay: StateFlow<Boolean>   // playWhenReady, and buffering or ready

class PlaybackService : MediaSessionService()   // onGetSession returns graph.mediaSession
interface ServiceLink { fun connect(); fun release() }
class MediaControllerLink(context: Context) : ServiceLink
class PlaybackServiceConnection(wantsToPlay: StateFlow<Boolean>, link: ServiceLink, scope: CoroutineScope) {
    fun onActivityStarted(); fun onActivityStopped()
}
// AndroidAppGraph
abstract val mediaSession: MediaSession
```

The graph provides the concrete player once and binds `PlatformPlayer` to it, so there is only ever one. The app keeps owning the player and session. `PlaybackService.onDestroy` calls `removeSession` and never releases either.

The connection holds a `MediaController` while the activity is started **or** the player wants to play. The first is what lets playback become a foreground service. The second covers earbuds: after ten paused minutes the service may be gone, and on Android 17 sound without one is silenced with no error. While nothing holds a controller the service can stop, which it must.

- [ ] **Step 1: Write `PlaybackServiceConnectionTest`** with a fake link and `runTest`

| Test | Asserts |
|---|---|
| `connects while the app is open` | started: connect once |
| `stays connected when playing in the background` | started, playing, stopped: no release |
| `lets go when paused in the background` | then pause: release once |
| `reconnects for a play from earbuds` | stopped and released, then `wantsToPlay` true: connect again |
| `opening the app twice connects once` | started, stopped while playing, started: one connect |

Add to `AndroidAppGraphTest`: `graph.mediaSession.player` is the player behind `graph.player`.

- [ ] **Step 2: Run.** `.\gradlew :app-android:testDebugUnitTest`. Expected: compile failure.
- [ ] **Step 3: Implement.** `MediaControllerLink` builds `SessionToken(context, ComponentName(context, PlaybackService::class.java))`, uses `MediaController.Builder(…).buildAsync()` and lets go with `MediaController.releaseFuture`. `MainActivity.onStart/onStop` call the connection held by `KilnApplication`. The session activity is an immutable `PendingIntent` for `MainActivity` with `FLAG_ACTIVITY_SINGLE_TOP`.
- [ ] **Step 4: Manifest.** Permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `WAKE_LOCK`. Service `com.clayworks.kiln.playback.PlaybackService`, `exported="true"`, `foregroundServiceType="mediaPlayback"`, intent filter actions `androidx.media3.session.MediaSessionService` and `android.media.browse.MediaBrowserService`. No `POST_NOTIFICATIONS`: media notifications don't need it.
- [ ] **Step 5: Backup rules.** Keep `allowBackup="true"`. Add `dataExtractionRules="@xml/data_extraction_rules"` and `fullBackupContent="@xml/backup_rules"`.

```xml
<!-- xml/data_extraction_rules.xml, Android 12+. No <device-transfer>, so a phone-to-phone copy keeps everything. -->
<data-extraction-rules><cloud-backup><exclude domain="database" path="."/></cloud-backup></data-extraction-rules>
<!-- xml/backup_rules.xml, Android 6 to 8.1 -->
<full-backup-content><exclude domain="database" path="."/></full-backup-content>
<!-- xml-v28/backup_rules.xml, Android 9 to 11. An include leaves everything else out; Kiln has nothing else to copy. -->
<full-backup-content><include domain="database" path="." requireFlags="deviceToDeviceTransfer"/></full-backup-content>
```

- [ ] **Step 6: Run Step 2 again.** Expected: PASS. Full build. Commit the service and the backup rules separately.

---

### Task 6: Desktop reports from the actor

Needs #37 merged (see "Before you start").

**Files:**
- Create: `…/playback/history/DesktopListenEnvironment.kt` (desktopMain), `app-desktop/src/main/kotlin/com/clayworks/kiln/desktop/Shutdown.kt`
- Modify: `JavaSoundPlayerImpl.kt`, `DesktopAppGraph.kt`, `Main.kt`
- Test: `audio/playback/src/desktopTest/…/history/DesktopHistoryTest.kt`, `app-desktop/src/test/…/ShutdownTest.kt`

**Interfaces:**
- Consumes: `PlayerHistoryScenarios`, `PlayerHarness` from Task 4; `FakeOutputLine`, `FakeDecodedStream` from `PlayerTestDoubles.kt`.
- Produces: `createJavaSoundPlayer(…, history: PlaybackEventSink)`; `JavaSoundPlayerImpl(…, history: PlaybackEventSink, lineFactory = …)`; `class DesktopListenEnvironment : ListenEnvironment` (`System.nanoTime()`, output always `Unknown`); `abstract val listenRecorder` on the graph; `suspend fun closeDown(player: PlatformPlayer, recorder: ListenRecorder)`.

**What reports what** (all on the actor, before the matching `StateFlow` changes):

| Where | Event |
|---|---|
| `handleLoadQueue`, queue resolved | `SongChanged(Picked, startsQueue = true, playing = autoPlay)`, before opening |
| `handleLoadQueue`, nothing resolved | `Ended(Replaced)` |
| `openWithSkip`, before each attempt | `SongChanged`: `Next` or `Previous` for a command; `Continued` from `advanceOnEof`, or `Repeated` when the index is unchanged. Later attempts keep the cause, except `Repeated` becomes `Continued` |
| `handleSkip`, explicit `SkipTo` | `SongChanged(Picked)` |
| `handleSkip`, nowhere to go | `Touched` |
| any `OpenResult` other than `Opened` | `Ended(Error, 0)` |
| `onFrameResult`, every 250 ms tick | `Progress`; audible when not muted and volume > 0 |
| `onFrameResult`, decode or write failure; failed seek; failed resume | `Ended(Error)` |
| `handleSeek`, `resumePlayback`, `pausePlayback` | `Seeked`, `PlayIntent(true)`, `PlayIntent(false)`, `byListener = true` |
| `advanceOnEof`, no next song | `Ended(Finished)` |
| `Stop`; the end of `runActor` | `Ended(Stopped)` |
| volume, mute, repeat, shuffle | `Touched`; volume and mute also a `Progress` so silence counts from that moment |

Positions come from a new actor field, `lastWrittenMs`: the end of the last frame written (`timestampMs` plus the frame's length). Teardown doesn't clear it; opening and seeking set it. In `advanceOnEof`, report after the tail wait, so the time cap covers the end of the song.

- [ ] **Step 1: Write `DesktopHistoryTest : PlayerHistoryScenarios`.** The harness uses `Dispatchers.Unconfined`, a decoder that makes a fresh `FakeDecodedStream` per open (repeat needs one), `awaitDrained()` after each command, and the same 60 s clock step. `playTo` emits one frame per 250 ms with matching timestamps. Desktop-only tests:
  - `a broken song is passed over`: songs 1, broken 2, 3. Song 1 finishes: rows are finished; continued and error with 0 heard; continued.
  - `next during repeat-one replays`: start next, same track. Step 3 changes this.
  - `release closes the row`: `player.release()` at 12 s gives stopped, 12 s.
  - `a dead output closes the row`: `writeFailure` set at 10 s gives error, 10 s.
- [ ] **Step 2: Write `ShutdownTest`:** with a player whose `release()` never returns, `closeDown` still flushes the recorder and returns within 2 s of virtual time.
- [ ] **Step 3: Run.** `.\gradlew :audio:playback:desktopTest --tests "*DesktopHistoryTest*" :app-desktop:test`. Expected: compile failure.
- [ ] **Step 4: Implement.** `closeDown` allows 1.5 s for `release()` and then 0.5 s for `flush()`. The graph loads its `DeviceId` from the user data folder. `Main.kt` runs `closeDown` in `onCloseRequest` inside `runBlocking`, then exits, and starts the recorder on `appScope` before the window opens.
- [ ] **Step 5: Run Step 3 again** plus the whole `:audio:playback:desktopTest`. Existing player tests take `PlaybackEventSink.None`. Expected: PASS, every existing actor test included. Full build. Commit `feat(player): desktop player reports listening history`.

---

### Task 7: Where songs came from, and the switch

**Files:**
- Modify: `LibraryTab.kt`, `SearchTab.kt`, `SettingsScreen.kt`, `SettingsState.kt`, `MainActivity.kt`, `Main.kt`, `…/library/history/PlayOrigin.kt`
- Test: `LibraryTabReloadTest.kt`, `SearchTabReloadTest.kt`, `SettingsScreenTest.kt`, `FakePlatformPlayer.kt` (remember the last `loadQueue` arguments)

**Interfaces:**
- Produces: `fun List<MediaItem>.asQueueFrom(type: ContextType, tappedIndex: Int, ref: String? = null): List<MediaItem>`; `SettingsState.recordHistory: Boolean`; `SettingsScreen(…, onRecordHistoryChange: (Boolean) -> Unit)`.

- [ ] **Step 1: Write the tests.** Tapping the second of three songs in Library loads all three from index 1: item 1 has `PlayOrigin(Library, chosenAs = Tapped)`, items 0 and 2 have `chosenAs = None`. The same for Search with `Search`. In Settings, the switch labelled "Record what I listen to" shows the state and reports `false` when turned off.
- [ ] **Step 2: Run.** `.\gradlew :ui:components:desktopTest`. Expected: FAIL.
- [ ] **Step 3: Implement.** Settings gets a "Listening history" section under Library with the switch and one line below it: "Kept on this device." Wire both apps to `settings.recordHistory`.
- [ ] **Step 4: Run again.** Expected: PASS. Full build. Commit origins and the switch separately.

---

### Task 8: Check it for real, then PR A

The session does what it can over adb (taps, media keys, volume, force-stop) and reads the database. Clay is needed for earbuds, headset, USB dongle and anything judged by ear, plus the desktop clicks if the session can't control the desktop. Do the rest first and ask for those in one sitting. Copy databases to `$env:TEMP`, never into the repo:

```powershell
$adb = 'C:/Users/chawo/Desktop/platform-tools/adb.exe'
# Both files, together. If SQLite calls the copy malformed, Kiln wrote in between: copy again.
foreach ($f in 'kiln.db','kiln.db-wal') { cmd /c "`"$adb`" exec-out run-as com.clayworks.kiln cat databases/$f > `"$env:TEMP\$f`"" }
```

- [ ] **Step 1: Pixel 7 Pro (Android 17 beta).** Turn on strict checking with `adb shell cmd audio set-enable-hardening throw` and watch logcat for `AudioHardening`.

| Do | Expect |
|---|---|
| Play from Library, lock the phone, wait 3 songs | keeps playing; three rows, two `continued` |
| Next and pause from the lock screen, the notification and a headset | rows end `next`; the notification shows title, artist and art |
| Swipe the app away while playing | keeps playing and recording |
| Swipe it away while paused | notification goes; no crash |
| Pause, leave it 12 minutes with the app closed, press play on earbuds | sound, a notification, and a row that keeps growing |
| Phone volume to 0 for 30 s | `play_duration_ms` doesn't grow |
| Force-stop mid-song, reopen | that row is `interrupted`, at most 15 s short |
| Earbuds, USB dongle, speaker | `output` is `bluetooth`, `usb`, `speaker` |
| Recording off for two songs, then on | no rows for those two |

Then `adb shell cmd audio set-enable-hardening enable`.

- [ ] **Step 2: Moto G Play (Android 16).** Repeat the first four rows. **Ask Clay before the next part, because it erases Kiln's data on that phone:** `adb shell bmgr backupnow com.clayworks.kiln`, uninstall, reinstall. Expect an empty library and no history.
- [ ] **Step 3: Desktop.** A 16-bit and a 24-bit song, Next, Previous, seek, pause, a song that won't open (AAC), a full album, and closing the window mid-song. Rows match what was done, and the last one is `stopped`.
- [ ] **Step 4: Docs.** Add to `CLAUDE.md`'s gotchas what this work taught, at least: all player changes must report history, the service connection rule, the row lifecycle. Update its status line.
- [ ] **Step 5: Open PR A** with the smoke results. No real song titles or history in the PR text.
- [ ] **Step 6: Outside review, then merge.** Give Clay one prompt to carry to both Gemini 4 Carbon and GPT Astra-6.3 ("Working with Clay" in `CLAUDE.md` says how), with the PR link and this plan. Ask for ways a listen could be lost, counted twice or logged with the wrong reason, and for background-playback failures on Android 14 to 17. Fix what's real, then ask Clay for the merge.

---

# PR B: export, delete and the history screen

### Task 9: Export

**Files:**
- Create: `…/library/history/HistoryExporter.kt`, `ExportFormat.kt`
- Modify: `listening_history.sq`, `playlist_track.sq`, `SettingsScreen.kt`, `SettingsState.kt`, `MainActivity.kt`, `Main.kt`, both graphs
- Test: `data/library/src/desktopTest/…/history/HistoryExporterTest.kt`, `SettingsScreenTest.kt`

**Interfaces:**
- Produces: `class HistoryExporter(db: KilnDatabase) { fun writeTo(out: Appendable, nowMs: Long): ExportSummary }`; `data class ExportSummary(val listens: Int, val playlists: Int)`; `sealed interface ExportUiState { Idle; Working; Done(listens: Int); Failed(message: String) }`; `SettingsScreen(…, onExportHistory: () -> Unit)`.

JSON Lines, one object per line, so a cut-off file still reads up to the cut. Later steps add line types and never change these:

```json
{"type":"kiln-export","version":1,"exportedAtMs":0}
{"type":"listen","deviceId":"","playedAtMs":0,"utcOffsetMin":0,"endedAtMs":0,"heardMs":0,"trackDurationMs":0,"endPositionMs":0,"completed":true,"title":"","artist":"","album":"","chosenAs":"","startCause":"","endCause":"","context":"","queueKey":"","queueIndex":0,"shuffle":false,"restarts":0,"skippedAheadMs":0,"idleMs":0,"output":"","source":""}
{"type":"playlist","name":"","description":"","tracks":[{"title":"","artist":"","album":""}]}
```

- [ ] **Step 1: Write `HistoryExporterTest`:** header first; every value of a closed listen survives a parse; an open row is left out; a soft-deleted track's listens are kept; titles with quotes, newlines, emoji and Japanese survive; a playlist keeps its order; 1 200 listens all appear (reads are paged by 500); no line contains the test file path, a track id field or `context_ref`; the summary counts match.
- [ ] **Step 2: Run.** `.\gradlew :data:library:desktopTest --tests "*HistoryExporterTest*"`. Expected: compile failure.
- [ ] **Step 3: Implement**, paging by `id > :after`.
- [ ] **Step 4: Settings button** "Export history". Android uses `CreateDocument("application/octet-stream")`, desktop a save dialog; suggested name `kiln-history-YYYY-MM-DD.jsonl`; work runs on IO in `appScope`. Test that `Done(1200)` shows "Exported 1200 listens" and `Failed` shows its message.
- [ ] **Step 5: Run both test tasks.** Expected: PASS. Full build. Commit exporter and button separately.

---

### Task 10: Weekly export

**Files:**
- Create: `…/library/history/WeeklyExport.kt`, `ExportFolder.kt`; `SafExportFolder.kt` in `app-android/…/saf/`; `PathExportFolder.kt` in `app-desktop/…/desktop/`
- Modify: `SafFolderPicker.kt` (`rememberSafFolderPicker(writable: Boolean = false, onPicked)`, which keeps read and write access when writable), Settings files, both app entry points, both graphs
- Test: `data/library/src/desktopTest/…/history/WeeklyExportTest.kt`, `ExportFolderTest.kt`, `app-desktop/src/test/…/PathExportFolderTest.kt`, `SettingsScreenTest.kt`

**Interfaces:**
- Consumes: `HistoryExporter`.
- Produces:

```kotlin
/** The four things a platform supplies. Any of them may throw. */
interface ExportFolder {
    suspend fun exists(name: String): Boolean
    suspend fun write(name: String, write: (Appendable) -> Unit)   // creates or overwrites
    suspend fun rename(from: String, to: String): Boolean
    suspend fun delete(name: String)
}
/** Shared by both platforms. Throws if it can't finish. A complete export always survives. */
suspend fun ExportFolder.replace(fileName: String, write: (Appendable) -> Unit)
data class WeeklyExportStatus(val folder: String?, val lastExportMs: Long?, val lastError: String?)
class WeeklyExport(
    db: KilnDatabase, writer: DatabaseWriter, exporter: HistoryExporter,
    deviceId: DeviceId, openFolder: (String) -> ExportFolder, nowMs: () -> Long = System::currentTimeMillis,
) {
    val status: Flow<WeeklyExportStatus>
    suspend fun setFolder(folder: String?)   // a folder exports right away; null turns it off
    suspend fun runIfDue()                   // 7 days since the last success, or the last try failed
    suspend fun runNow()                     // no folder: does nothing
}
```

The status lives in one settings row, `weekly_export`, as JSON. The file is `kiln-history-<first 8 characters of the device id>.jsonl`, so a phone and a desktop can share a synced folder without overwriting each other.

`replace` never deletes the old export until the new one is in place:

1. Clean up after an earlier failure: if `<name>.old` exists without `<name>`, rename it back. If both exist, delete `.old`.
2. Write `<name>.new`, overwriting any leftover.
3. If `<name>` exists, rename it to `.old`. If that fails, throw.
4. Rename `.new` to `<name>`. If that fails, rename `.old` back and throw.
5. Delete `.old`. If that fails, throw: the new export is in place, but `.old` may hold history the listener deleted, so it has to show as an error and be retried.

- [ ] **Step 1: Write the tests.** `WeeklyExportTest` with a fake folder and clock: choosing a folder exports at once; not due at 6 days, due at 7; a missing folder sets `lastError`, keeps `lastExportMs`, doesn't throw, and is retried at the next `runIfDue`; a success clears the error; null folder does nothing; two device ids give two file names.

  `ExportFolderTest` runs `replace` on an in-memory folder that already holds a good export, and fails one operation per run, once by throwing and once by `rename` returning false, for every operation in turn. After each failure a complete export, old or new, is there under `<name>` or `<name>.old`, and the next `replace` succeeds and leaves only `<name>` with the new content. A first export into an empty folder works too.

  `PathExportFolderTest`: the four operations work on a real temporary folder, and `rename` returns false when the source is missing.
- [ ] **Step 2: Run.** `.\gradlew :data:library:desktopTest --tests "*WeeklyExportTest*" :app-desktop:test`. Expected: compile failure.
- [ ] **Step 3: Implement.** Both apps loop `runIfDue()` then `delay(6.hours)` on `appScope`. `SafExportFolder` and `PathExportFolder` hold no logic of their own beyond the four operations. A storage app that can't rename shows an error as soon as the folder is chosen, because choosing one exports at once.
- [ ] **Step 4: Settings:** "Export every week", the folder, the last export date, any error, and the line "Pick a folder that syncs to another device. A copy that stays on this one is lost with it." Test that the error text shows.
- [ ] **Step 5: Run again.** Expected: PASS. Full build. Commit.

---

### Task 11: Read and delete

**Files:**
- Create: `…/library/history/HistoryLog.kt`, `…/db/history_deletion.sq`, `migrations/5.sqm`, `databases/6.db` (generated)
- Modify: `listening_history.sq`, `track.sq`, both graphs
- Test: `data/library/src/desktopTest/…/history/HistoryLogTest.kt`, `HistoryMigrationTest.kt`; `app-desktop/src/test/…/DeleteWhilePlayingTest.kt`

**Interfaces:**
- Consumes: `WeeklyExport.runNow()`, `ListenRecorder.runInOrder`.
- Produces:

```kotlin
data class HistoryEntry(val id: Long, val title: String, val artist: String, val playedAtMs: Long, val utcOffsetMin: Int, val heardMs: Long, val completed: Boolean, val endCause: EndCause?)
data class HistoryDay(val epochDay: Long, val listens: Int, val heardMs: Long)
data class HistoryArtist(val artistId: Long, val name: String, val listens: Int, val heardMs: Long)
class HistoryLog(
    db: KilnDatabase, writer: DatabaseWriter, io: CoroutineDispatcher,
    inOrder: suspend (suspend () -> Unit) -> Unit,   // ListenRecorder.runInOrder
    afterDelete: suspend () -> Unit,                 // WeeklyExport.runNow
    nowMs: () -> Long = System::currentTimeMillis,
) {
    fun recent(limit: Long = 200): Flow<List<HistoryEntry>>
    fun days(): Flow<List<HistoryDay>>
    fun artists(): Flow<List<HistoryArtist>>
    suspend fun deleteDay(epochDay: Long)
    suspend fun deleteArtist(artistId: Long)
    suspend fun deleteEverything()
}
```

A day is the listener's local day when they listened: `(played_at_ms + utc_offset_min * 60000) / 86400000`. Each delete runs inside `inOrder` and does three things in one transaction: removes the listens (an open one too), rebuilds the counters from what's left, and remembers what was deleted:

```sql
CREATE TABLE history_deletion (
    id             INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    kind           TEXT    NOT NULL,   -- 'day', 'artist' or 'all'
    ref            TEXT,               -- the epoch day or the artist's name; null for 'all'
    deleted_at_ms  INTEGER NOT NULL
);
```

Step 4's merge will drop matching listens with `played_at_ms <= deleted_at_ms`, so listening again later that day is safe. Later steps add their own tables to `deleteEverything`.

- [ ] **Step 1: Write `HistoryLogTest`:**
  - `deleting a day uses local time`: two listens an hour apart on either side of local midnight, offset −480; only the right one goes.
  - `deleting an artist` leaves others, and records the name, not the id.
  - `counters are rebuilt`: after a delete, `play_count`, `skip_count` and `last_played_ms` equal a fresh count of the remaining rows, null when none are left.
  - `deleting while it plays`: open a row through `ListeningHistoryStore`, `deleteEverything()`, close it: no rows, `play_count` 0. Then a new save inserts normally.
  - `the delete runs inside inOrder`: with an `inOrder` that holds its block, nothing is deleted until it runs. `afterDelete` comes after `inOrder` returns, so a slow export never holds up recording.
  - `afterDelete runs once per delete`, and if it throws the delete still holds.
  - `recent` is newest first and includes the open row with `endCause` null.
  - Extend `HistoryMigrationTest`: `5.db` migrates to 6 with its listens intact.
  - `DeleteWhilePlayingTest` joins the real store, `ListenRecorder` and `HistoryLog` on a temporary database. The writer thread is held busy, a song's opening event is reported, and `deleteEverything()` is called. When the writer is let go and the song ends, there are no rows and `play_count` is 0; the next song records.
- [ ] **Step 2: Run.** `.\gradlew :data:library:desktopTest --tests "*History*" :app-desktop:test`. Expected: compile failure.
- [ ] **Step 3: Implement** and generate `6.db` as in Task 1, Step 7. Rebuild only rows whose counters are set or that have listens. Both graphs pass `listenRecorder::runInOrder` and `{ weeklyExport.runNow() }`.
- [ ] **Step 4: Run again.** Expected: PASS. Full build. Commit.

---

### Task 12: The history screen

**Files:**
- Create: `ui/components/src/commonMain/…/history/HistoryScreen.kt`, `HistoryUiState.kt`
- Modify: `SettingsScreen.kt` ("See your history" button), `MainActivity.kt`, `Main.kt`
- Test: `ui/components/src/desktopTest/…/history/HistoryScreenTest.kt`

**Interfaces:**
- Consumes: `HistoryLog` types.
- Produces: `data class HistoryUiState(val recent: List<HistoryEntry>, val days: List<HistoryDay>, val artists: List<HistoryArtist>)`; `@Composable fun HistoryScreen(state: HistoryUiState, onDeleteDay: (Long) -> Unit, onDeleteArtist: (Long) -> Unit, onDeleteEverything: () -> Unit, onBack: () -> Unit)`.

Three views: Recent, By day, By artist. Recent rows show title, artist, when, and what happened in plain words: "Heard", "Skipped after 12 s", "Stopped after 1:40", "Wouldn't play", "Playing now". Day and artist rows have a delete button. "Delete everything" sits at the bottom. Every delete asks first, naming what goes, for example "Delete 14 listens from Dec 28? This can't be undone. Files you exported yourself aren't changed." It opens from Settings the same way Settings opens from home, and the back gesture returns to Settings.

- [ ] **Step 1: Write `HistoryScreenTest`:** each status text above appears for a matching entry; deleting a day calls back only after confirming, and not after cancelling; the same for an artist and for everything; an empty history says "Nothing recorded yet."
- [ ] **Step 2: Run.** `.\gradlew :ui:components:desktopTest --tests "*HistoryScreenTest*"`. Expected: compile failure.
- [ ] **Step 3: Implement** and wire both apps. Collect the flows only while the screen is open, but run deletes on `appScope`, so leaving the screen can't stop one before the weekly file is rewritten.
- [ ] **Step 4: Run again.** Expected: PASS. Full build. Commit.

---

### Task 13: Check it for real, then PR B

- [ ] **Step 1: On the Pixel 7 Pro and the desktop,** split with Clay as in Task 8: the screen matches what was played; export opens in a text editor with no paths in it; weekly export writes at once into a chosen folder, and a second one a minute later (turn it off and on) replaces the file and leaves no `.old` or `.new`; rename that folder and the error shows; delete one artist and both the screen and the weekly file lose them; delete everything while a song plays, let it finish, and it doesn't come back.
- [ ] **Step 2: Speed on the desktop,** on a copy of the database with 200 000 made-up listens added by a throwaway script that isn't committed. Skip through 20 songs and open the history screen: no stutter in sound or scrolling.
- [ ] **Step 3: Docs.** Update `CLAUDE.md` status and gotchas, and mark step 1 done in the spec's §5.
- [ ] **Step 4: Open PR B** with the results, without real history.
