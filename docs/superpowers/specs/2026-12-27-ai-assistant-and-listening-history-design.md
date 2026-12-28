# AI Assistant and Listening History: Design

**Date:** 2026-12-27 · **Modules touched:** `:audio:playback`, `:data:library`, `:ui:components`, both apps, one new `:assistant` module
**Status:** approved by Clay on 2026-12-28. Each step in §5 gets its own implementation plan before any code. Step 1: [`../plans/2026-12-28-listening-history.md`](../plans/2026-12-28-listening-history.md).

This replaces the "AI / LLM features" line in the anti-roadmap (`2026-05-18-kiln-rebuild-design.md` §11). Clay agreed to drop that rule on 2026-12-27.

---

## 1. What this is and why

Two things that depend on each other:

1. **Listening history.** Kiln records, on the device, what gets played and how: what the listener went out of their way to play, what they skipped, which albums they heard front to back.
2. **An assistant** that uses that history to build playlists, suggest what to play, and help the listener explore a library they haven't fully heard. It runs on the user's own API key.

Clay's reason, in their words: "I like to think my taste is always evolving, and would love for the assistant to learn what I like as fast or faster than I learn what I like." They also asked that it not be scoped too narrowly: playlists are the starting point, not the limit.

The history comes first because it can't be recreated later. Any day without it is a day the assistant never learns from. It is also useful with no AI at all: Recently Played, Most Played and "What Kiln has noticed" (§7.4) all run on it.

## 2. Goals, non-goals, anti-goals

**Goals**

- Record enough about each listen to answer: did they choose this, did it come on by itself, did they finish it, did they skip it, and how early?
- Notice a change in taste within days, not months.
- Let the listener see, correct and delete everything Kiln believes about their taste.
- Answer open-ended requests about the library, not only "make me a playlist".
- Tell "I own this" apart from "I like this". Many libraries, Clay's included, hold everything the listener might want to hear someday.
- Play from the user's own files only.

**Non-goals**

- Streaming, or recommending music the user doesn't have. The assistant may name an album that's missing. It can't fetch it.
- Automatic sync between phone and desktop. A file can be exported and merged by hand (§6.6).
- On-device models, embeddings, or audio analysis for mood.
- Writing tags or touching music files. The library stays read-only.

**Anti-goals: it has failed if**

- Playback, search or browsing ever needs a key, a network connection or the assistant.
- Listening data leaves the device without the user starting a request.
- It treats a large discography as a favorite artist, or decides someone "outgrew" an artist because of the genre or the year.
- It plays the same safe songs forever.
- It spends the user's money without them asking for something.

## 3. What exists today

- `listening_history` exists in the schema, but nothing has ever written to it. The same goes for `track.play_count`, `skip_count` and `last_played_ms`. Queries for Recently Played and Most Played exist, but no screen uses them.
- `PlatformPlayer` exposes `StateFlow`s only. They drop intermediate values, so they can't be used to log what happened. `loadQueue` doesn't say where the music was started from.
- Tapping a song in Library or Search queues the whole visible list. Only the tapped song was chosen; the rest just come on.
- There is no album page, artist page, playlist screen or shuffle/repeat control, and Library shows only the first 500 songs. Playlist tables and queries exist.
- The players can only replace the whole queue. "Play next" and "add to queue" don't exist on either one. On desktop, shuffle only sets a flag; the play order ignores it.
- The two players disagree in two cases. Pause then Next starts playing on desktop and stays paused on Android. Next during repeat-one replays the song on desktop and moves on in Media3.
- Android has no `MediaSessionService` and no foreground service. Android 17 silences background audio from apps without one, whatever SDK they target, and reports no error ([Android docs](https://developer.android.com/about/versions/17/changes/bg-audio)). The player could keep advancing with no sound and log songs nobody heard.
- The Android app has no `INTERNET` permission. `android:allowBackup="true"` means the database can be copied to the user's Google backup.
- On desktop, closing the window exits immediately without telling the player.

## 4. Approaches considered

**How the assistant works**

| Approach | Good | Bad |
|---|---|---|
| Fixed pipeline: Kiln picks candidates with SQL, the model ranks them, Kiln saves the list | Cheap, predictable | Only makes playlists. Every new kind of request needs new code |
| **Model with a small set of library tools (picked)** | Handles open-ended requests; new abilities come from better tools, not new pipelines | Costs more per request; needs limits in code |
| Hosted agent that keeps its own copy of the library and memory | Least code in the app | Listening data would live on a server; needs a second setup; too much for public users |

The second is what Claude recommended when Clay talked this through, before asking for this spec. It's what this design builds. Rules that must always hold (no repeated songs, no invented songs, spending limits) live in Kiln's code, not in the prompt. The hosted agent can be added later behind the same tools (§14).

**How taste is learned**

| Approach | Good | Bad |
|---|---|---|
| Send raw logs to the model each time | Simple | Expensive, slow, and the model counts badly |
| Train a recommender on the device | No AI cost | One person's data is too little; can't explain itself |
| **Kiln does the counting, the model does the interpreting (picked)** | Exact numbers, cheap requests, useful with no key, explainable | The scoring rules need tuning |

## 5. Order of work

Each step ships on its own.

1. **Listening history** (§6): the log, Android background playback, export, delete. It starts logging from the screens that exist today.
2. **Fix #37 and #32.** Songs that can't play on desktop log as errors, and duplicate rows split one song's plays in two. When a song can't be opened, auto-advance skips to the next one and stops after 3 failures in a row.
   - **#37 is already built** on the unmerged branch `phase-2b/issue-37-wasapi-shared`: desktop output through WASAPI shared mode, which plays 24- and 32-bit files at full precision and includes the skip-and-stop rule. Clay chose it over dithering on 2026-09-23. It needs its smoke test on the desktop, then a merge, before the desktop half of step 1.
   - On 2026-12-28 Clay said yes to dithered 16-bit, but this spec had wrongly presented that as the only fix available. It stays the fallback until Clay confirms.
   - What's left for this step is #32, and the skip-and-stop rule on Android.
3. **The screens the rest depends on.** The largest step, so it ships in two parts:
   - *Playing:* album and artist pages, the full library list, Recently Played and Most Played, working shuffle and repeat, "play next" and "add to queue", like and "not for me", and the two player disagreements in §3 settled. Next while paused moves on and stays paused. Next during repeat-one moves on.
   - *Playlists:* create, rename, reorder, delete, add a song, add an album, play, and import (§10). This is where song matching (§7.2) gets built.
4. **What Kiln works out** (§7), plus a fourth tab, **For You**, holding "What Kiln has noticed" and the taste notes (§8), written by the user or by Kiln. Also merging a history file from another device (§6.6). No AI yet.
5. **Assistant, first version** (§9): key setup, one provider (Claude), library tools, proposals, and notes written by the assistant.
6. **Exploring and learning faster:** test picks (§9.6), album notes (§9.7), hit-rate reporting, then OpenAI and Google as providers.
7. **Spotify history import** (§10). Can land any time after step 4.
8. **Hosted agent option** (§14).

Steps 1–5 are the target for the coming month. Step 3 is the most likely to slip. If it does, step 5 can ship after the *Playing* half plus playlist import, with the rest of the playlist screens following. Phase 2b-B (bit-perfect Android) comes after step 5.

---

## 6. Listening history

### 6.1 One row per listen

A row opens when a song becomes current and the player intends to play it. It closes when the song stops being current. Kiln stores **facts only**. Anything that is an opinion ("this was a real skip", "this was cover to cover") is worked out later in §7, so the rules can change without losing data.

Migration `4.sqm` replaces `listening_history`. The table is empty on every install because no code has ever written to it, so dropping and recreating it loses nothing and avoids a table where half the columns are bolted on.

| Column | Meaning |
|---|---|
| `id`, `track_id` | As today. Tracks are soft-deleted, so history always has something to point to |
| `played_at_ms`, `utc_offset_min` | Start time, and the local offset so "late at night" still means that after travelling |
| `ended_at_ms` | Null while the song is still playing |
| `play_duration_ms` | Time actually heard (§6.2) |
| `track_duration_ms`, `end_position_ms` | Song length at the time, and where they left it |
| `completed` | 1 if heard for more than half the song or more than 4 minutes (the existing rule) |
| `chosen_as` | How this song got into the queue: `tapped`, `collection` (they pressed play on an album, playlist or assistant list), `queued` (added by hand), `none` (it was just in the list around the song they tapped) |
| `start_cause` | Why it started now: `picked` (the queue began with it, or they jumped to it), `continued` (came on by itself), `next`, `previous`, `repeated` |
| `end_cause` | `finished`, `next`, `previous`, `replaced` (they picked something else), `stopped`, `error`, `interrupted` (app died) |
| `context_type`, `context_ref` | Where this song came from: `library`, `search`, `album`, `artist`, `playlist`, `assistant`, `unknown`, plus the album, artist, playlist or assistant-request id |
| `queue_key`, `queue_index` | Ties together everything from one queue, in order |
| `shuffle` | 0 or 1 |
| `restarts` | Times they jumped back to the start after hearing at least 30 seconds |
| `skipped_ahead_ms` | Total jumped forward |
| `idle_ms` | Time since the listener last touched anything, measured when the song started |
| `output` | `speaker`, `wired`, `usb`, `bluetooth`, `unknown`. The type only, never the device name |
| `device_id` | Random id made once per install, so merged histories don't double count |
| `source` | As today (`local`) |

The text of a search isn't stored, only that the song was found by searching.

### 6.2 Rules for recording

- **Time heard** is how far playback moved forward while playing, not clock time. Pauses, seeks and time spent muted or at zero volume don't count.
- **One open row at a time.** It is updated about every 15 seconds and on every pause, seek and end. If the app dies, at most about 15 seconds are lost. On the next launch any open row is closed as `interrupted`.
- **Closed rows never change.** This replaces the old "rows are immutable once written" comment.
- A song that was current for almost no time still gets a row. Flicking past six songs is information; §7 decides how much.
- When a row closes, the same write updates `play_count`, `skip_count` and `last_played_ms` on the track, using the definitions in §7.1. Those columns are a cache and can be rebuilt from history.
- All writes go through `DatabaseWriter`. A failed history write is logged and never affects playback.
- **Pause recording** in Settings stops all of it at once, including the open row.

### 6.3 How the players report it

- Both players get a `PlaybackEventSink` that they call directly, in order, without suspending. It feeds an unlimited channel, the same shape as the desktop command actor. It must not be a `StateFlow` or a `SharedFlow` that can drop events.
- **Every queue item carries its own `PlayOrigin`**: the context type and id, and the `chosen_as` value. A queue can mix songs from different places, so one origin for the whole queue isn't enough. It defaults to `unknown`, so other callers keep working.
- A pure-Kotlin `ListenTracker` in `commonMain` turns events into rows. Both platforms share it, and it has no clock or database of its own, so it can be tested with scripted events.
- **Android** must listen to ExoPlayer, not to Kiln's own `skipToNext()`, because headphone buttons and the lock screen go straight to ExoPlayer once there is a media session. `onPositionDiscontinuity` gives the exact position being left, and `onMediaItemTransition` gives the reason: automatic, seek, repeat or new queue. Moving one place forward is `next`, one back is `previous`, anything else is `picked`. Read the position before `setMediaItems` replaces a queue.
- **Desktop** reports from inside the actor: load, skip, end of file, seek, pause, resume, error and teardown. Closing the window closes the open row before exit, with a short time limit.

### 6.4 Other things worth recording

A second append-only table, `taste_action`, records deliberate choices that aren't plays:

- like, "not for me", and undoing either (on a song, album or artist)
- "not now" and "more like this" (on a suggestion, §9.1)
- adding a song to a playlist by itself, adding a whole album or a batch, and removing a song
- adding to the queue
- answers to "What Kiln has noticed" (§7.4)

Songs added one at a time are recorded differently from songs added in bulk, because they mean different things. Adding an album says "I like this album". Adding one song says "I like this song".

### 6.5 Background playback on Android

Step 1 includes a Media3 `MediaSessionService` with the `mediaPlayback` foreground type, media-button support and a notification. Kiln needs it regardless, but the history needs it more: without it, background listens on Android 17 are silent and the log is wrong.

### 6.6 Where it lives

- Local database only. Expect a few megabytes a year for a heavy listener.
- **Export** writes one plain file holding everything the user made or earned: history, likes and "not for me", playlists and taste notes. It uses song, artist and album names instead of ids and paths. It never includes the API key. Optionally, Kiln rewrites it once a week to a folder the user picks.
- **Merge** (step 4) reads such a file from another device. Songs are matched by name (§7.2), and rows already present for the same `device_id` and start time are ignored. Listens to songs this device doesn't have are kept in `external_listen`, so nothing is lost. If the song turns up later, it picks up its old plays.
- **Delete** by day, by artist, or everything. It covers listens, `external_listen`, `taste_action` and all stored assistant requests, since those can repeat the deleted data. Derived numbers are rebuilt, and notes by Kiln or the assistant that no longer have their evidence are removed. Playlists and the user's own notes stay unless they choose to delete those too.
- Kiln remembers *that* a day or artist was deleted, not what was in it, so merging an older file can't bring it back.

---

## 7. What Kiln works out from the history

Plain Kotlin over the history. No AI, no network. It updates each time a listen closes, so the next assistant request already knows about the last song.

All numbers below are starting values. They live in one file and get tuned after a month of real use.

### 7.1 What each listen is worth

Terms used from here on:

- **Heard:** `completed = 1`. Also what `play_count` counts.
- **Early skip:** ended with `next` or `replaced` with under 30 seconds heard. Also what `skip_count` counts.
- **Chosen play:** a heard song that was tapped, jumped to, queued by hand, gone back to or repeated. The first song of a collection doesn't count by itself, because they chose the collection. Pressing play on an album also counts as one chosen play for its artist and album, and hearing it cover to cover counts as three.
- **Known:** Kiln has evidence the user has heard it: heard at least once here, liked, in an imported or hand-made playlist, or in `external_listen`. A song they flicked past isn't known.
- **No plays recorded:** everything else. In the first weeks this includes songs they've loved for years, so Kiln says "no plays recorded" and not "new to you" until it has 30 days of history.

A song's points also count in full toward its album and its artist. Fading (§7.3) only affects ranking. It's never read as someone losing interest.

| What happened | Points |
|---|---|
| Found by searching, then heard | +3 |
| Tapped in a list, album or playlist, or queued by hand, then heard | +2 |
| Went back to it, restarted it, or repeated it | +2 |
| Heard as part of an album they pressed play on | +1 |
| Any other song that came on by itself or was reached with Next, then heard | +0.5 |
| Pressed play on an album | +2 album and artist |
| Album heard cover to cover | +5 album, +2 artist |
| Liked | +5 |
| "More like this" | +3 |
| Added to a playlist by itself | +3 |
| Added to a playlist with its album or a batch | +0.5 song, +2 album |
| Skipped between 30 seconds and halfway | −0.5 |
| Early skip of a song that came on by itself | −1 |
| Early skip while hunting (3 or more skips in a row within a minute) | −0.25 |
| Tapped, then left early | 0. They were sampling |
| Error, muted, or interrupted before halfway | 0 |

- "Not for me" isn't a score. It keeps the song, album or artist out of suggestions until undone. "Not now" does the same for 30 days and says nothing about taste.
- If nobody has touched the player for 3 hours, songs that come on by themselves count a quarter as much. They may have left the room.
- Skipping a song they have chosen many times before reads as "not now". It only counts against the song if it keeps happening: 3 early skips in its last 5 times on.

### 7.2 Which rows are the same song

The same song often exists several times: single and album cut, clean and explicit, deluxe editions. A pure function gives each track a `song_key` (main artist plus title with "feat.", "remastered", "explicit" and similar removed) and a `version` (`original`, `live`, `remix`, `acoustic`, `instrumental`, `demo`).

- Plays are counted per `song_key`.
- A suggested list never holds two tracks with the same `song_key`, unless the user asks for versions or it's a whole album. Playlists the user makes by hand can hold anything.
- This doesn't fix #32. It keeps #32 from distorting the counts.

Skits are left out of suggestions: titles marked skit, intro, outro or interlude that run under 90 seconds. A longer interlude, or any track the user picked or added by itself, counts as a song.

### 7.3 Two clocks

Every score is kept twice, fading at different speeds:

- **Now:** half the weight is gone after 14 days. Catches what they're into this month.
- **Staple:** half the weight is gone after 180 days. Catches what has lasted.

The clocks rank things. Changes in taste are found by comparing the listener with their own past, because on a young history the two clocks give nearly the same answer:

| View | Definition |
|---|---|
| Staples, Now | Top songs, albums and artists on each clock |
| **New interest** | An artist first played at least 7 days after recording began and within the last 14 days, not in any import, with 3 or more chosen plays on at least 2 days, or 5 in one day |
| **Playing more than usual** | At least 28 days recorded. 5 or more chosen plays on at least 2 of the last 14 days, and at least 3 times that artist's own 14-day average before then |
| **Skipping lately** | A top-50 staple with 3 early skips in its last 5 times on |
| **Quiet lately** | A top-50 staple with no chosen play in 45 days. A neutral fact. By starting rule 2 (§8) it never means they've moved on |
| **Most skipped** | Early skips divided by times it came on by itself, at least 3 times on. Smoothed as `(skips + 1) / (times on + 4)` so one bad day doesn't top the list |
| **Cover to cover** | At least 80% of the album's songs (skits aside) heard, in order, with at most one skip, in an album of 5 or more songs. Stopping and picking up at the next song within 12 hours still counts |
| **Dropped albums** | Started twice or more, never got past 60% |
| **Follow-through** | Heard one song by an artist they rarely play, then played that artist's album or 3 more songs within a week. The clearest sign of a new interest |
| **Forgotten favorites** | High lifetime score, nothing in 90 days, and not skipped lately |
| **No plays recorded** | In the library and not known (§7.1) |
| **Habits** | Top artists by weekday or weekend and time of day, once there are 20 listens in that slot |
| **What follows what** | Songs and artists they choose right after others |

A "sitting" is a run of listens with no gap over 30 minutes.

Both change rules were tried on made-up steady listeners (80 artists, 5 to 25 chosen plays a day). A new artist played 3 times over 2 days was flagged on the second day, and a rarely played artist now played daily was flagged within about a week. After day 60, steady listeners averaged under one false flag at a time for up to 12 chosen plays a day, and about one at 25. In weeks 2 to 4, New interest over-fires on artists the user already knew. Importing playlists reduces that, and the card asks instead of claiming.

Every number is shown and sent with its sample size. Under 50 listens, Kiln says it doesn't know the listener well yet.

### 7.4 "What Kiln has noticed"

A screen of short observations, made by the rules above, each with its evidence and a one-tap answer:

> You've picked songs by *(artist)* 6 times this week, and Kiln hadn't seen them before. **[New favorite] [Old favorite] [Not really]**

Answers become taste notes (§8). This is one of the two ways Kiln gets ahead of the listener instead of trailing them: it says what the numbers show before they've put it into words. The other is test picks (§9.6). It works with no key.

---

## 8. Taste notes

A list of short statements about the listener's taste, shown in the app as **What Kiln thinks you like**. Not a hidden profile.

Each note has its text, a kind (`favorite`, `avoid`, `rule`, `context`, `hunch`), an optional song, album or artist, its evidence, who wrote it (user, Kiln or assistant), whether it's pinned, and dates.

- The user can add, edit, pin or delete any note. Their own notes always win, and the assistant can't change them.
- The assistant can add or revise only its own notes, and must cite evidence from §7. Kiln checks the cited numbers and rejects the note if they don't match.
- A hunch with no fresh support for 90 days moves to "past". Taste that changed is still worth remembering.
- A deleted note isn't written again unless there is new evidence since the deletion.
- Notes are about music only. No guesses about mood, health, relationships or anything else personal, even when listening times suggest it.

**Rules every install starts with**, taken from what Clay corrected while we worked through this:

1. Owning music isn't liking it. Playlists and plays show taste; the library shows what's available.
2. Never decide someone has moved on from an artist because of era, genre or style. Only their skips or their word count.
3. People play music for the words, for the sound, or both. Don't assume lyrics matter in every case.
4. Suggest whole albums as well as songs.

**Setup asks one question:** "Is your library mostly favorites, or everything you might want to hear?" The answer decides whether rule 1 applies. There's an optional box for describing their taste in their own words.

---

## 9. The assistant

### 9.1 What the user sees

The assistant lives in the **For You** tab that step 4 adds. Without a key, the tab shows §7.4, the taste notes and a short setup card. Everything else in Kiln looks and works the same.

```
┌─ For You ──────────────────────────────────┐
│ What Kiln has noticed                      │
│   6 plays of (artist) this week.           │
│   [New favorite] [Old favorite] [Not really]│
│                                            │
│ [ Play what I love ]  [ Help me explore ]  │
│   Familiar ●──────────○ New to me          │
│                                            │
│ Ask for anything…                      [→] │
│ About $0.41 of your $5.00 this month       │
└────────────────────────────────────────────┘

┌─ Late drive · 18 songs · 1 h 6 min ────────┐
│  1  Song · Artist   you play this most weeks│
│  2  Song · Artist   no plays recorded: same │
│                     producer as (album)     │
│ 17  Song · Artist   trying this: you finish │
│                     (A) but skip (B)        │
│  [Play]  [Save]  [Change it…]               │
└─────────────────────────────────────────────┘
```

Each song has a one-line reason. Each has "more like this", "not now" and "not for me" on it, during playback too. "More like this" is the only one that calls the model: it asks for similar songs. The assistant can also be opened from a song, album, artist or playlist, already pointed at it.

### 9.2 Two starting points, plus anything else

- **Play what I love.** Built from staples, Now, new interests and forgotten favorites. The slider sets how much has no plays recorded: 10% by default, 0–50%. If Kiln knows too few songs to fill the rest, it ignores the slider, says so, and suggests importing playlists.
- **Help me explore.** A way into something the user owns but hasn't heard, starting from what they already love. Example: they play *Madvillainy* a lot and own *Piñata* but have never played it. Same producer, so start there: three songs first, then the album. It suggests albums at least as often as songs.
- **Anything else in their words.** "What have I been into lately?" "Split this playlist by mood." "What did I love last spring and forget about?" "Why did you pick this?" "Take the slow ones out."

### 9.3 What each request contains

In this order, so the unchanging part can be cached and costs less:

1. Instructions and tool definitions
2. Taste notes and the setup answer
3. A library overview: counts, top genres, years, playlists
4. A digest of §7: top staples, Now, what changed lately, most skipped, cover to cover, forgotten favorites, habits, the last 30 listens and how they ended, and how the assistant's recent picks did. About 3,000 tokens at most
5. The conversation

The model asks for anything more through tools. Raw history is never sent in bulk.

### 9.4 Tools

| Tool | Does |
|---|---|
| `search_library` | Find songs or albums by text, artist, genre, year, length, plays, last played, in or not in a playlist, no plays recorded. Up to 200 short rows |
| `get_album`, `get_artist` | Track list or discography, with plays and skips per song and any album note |
| `listening_stats` | Any view from §7.3, for a chosen period |
| `get_playlists`, `get_playlist` | Names, sizes, contents |
| `propose` | Offer a list of songs, whole albums, or both, with a reason each. Kiln expands an album into its tracks in order. Kiln checks it (§9.5) and shows the card. Nothing is saved until the user taps Save |
| `edit_playlist` | Offer changes to an existing playlist, shown as added and removed songs. The user confirms, and can undo |
| `queue_songs` | Play now, play next or add to the end. Only when the user asked to play something |
| `update_notes` | Add or revise the assistant's own taste notes. Shown afterwards with undo |
| `web_search` | The provider's own search, for facts tags don't hold, such as producers and samples. Off by default |

There is deliberately no tool that deletes music or history, changes settings, edits tags, or sees the API key.

### 9.5 Rules enforced in code

Kiln checks every proposal. If it breaks a rule, the tool returns what's wrong and the model fixes it, at most 3 times. After that Kiln drops the bad entries and says so.

| Rule | Applies to |
|---|---|
| Every song exists in the library and can be played | Everything |
| Nothing marked "not for me" or "not now" | Everything, unless the user names it in the request |
| No repeated songs by `song_key` | Everything, except inside a whole album |
| No skits | Single songs. A whole album keeps its skits |
| Length and count match what was asked, within one song | When the user gave a length or count |
| No more than 3 songs in a row by one artist | "Play what I love" only |
| The share with no plays recorded matches the slider, within 5 points | "Play what I love" only, when Kiln knows enough songs |

Every request also has a limit of 12 rounds of tool calls, and counts toward the monthly spending limit (§9.8).

Song titles, tags and web pages are data, not instructions. If one contains text aimed at the model, the worst it can do is suggest a bad playlist, because no tool can do more.

### 9.6 Learning on purpose

Waiting for the user to stumble on new favorites is slow. In "Play what I love", up to 2 songs in 20 are **test picks**, chosen because the answer would teach something: "You finish her slow songs and skip the fast ones. This one is both." They're labelled "Trying this". They come out of the slider's share, and at 0% there are none.

Every pick is stored with its reason and its type (known, no plays recorded, test). A saved playlist remembers which request made it, so picks still count when it's played weeks later. Songs the user adds to it themselves don't. How a pick turned out comes from the history: heard, skipped early, skipped late, never came on, chosen again later. The next request sees the results.

**Hit rate**, shown in Settings:

- of the picks that came on, how many were heard, next to the same number for songs that came on without the assistant
- of the picks with no plays recorded, how many they came back to by choice within 30 days

If its picks aren't heard more often than songs that come on without it, it isn't helping, and Kiln should show that plainly.

### 9.7 Album notes

Tags don't say what music sounds like. As an optional one-time job, the model writes a short note for each album: how it sounds, energy from 1 to 5, a few mood words, notable producers, and **whether it actually knows the album**. Unknown albums are marked and left without a description.

- Kiln shows the estimated cost first and only runs it if the user agrees. It can be stopped and picked up again.
- New albums are added on request, not automatically.
- Notes are stored locally, searchable by the assistant, and always labelled as the model's description.

### 9.8 Provider, key and cost

- An `AssistantBackend` interface hides the provider: send the conversation, get text and tool calls back, return tool results. It must not assume Kiln stores the conversation, so a hosted agent fits later.
- **Claude first**, through the official Java SDK. It needs Java 8+ and ships shrinker rules, but its docs don't mention Android, and it brings in Jackson and Kotlin reflection. So the first task in step 5 is a check on Android 6 (API 23) with a release build: stream a reply, make a tool call, and measure the added app size. If it fails, or adds more than 5 MB, use a small HTTP client behind the same interface.
- The SDK is JVM-only, so it can't sit in `commonMain`. The loop, tools, checks and prompts do.
- **Model:** picked from the list the provider returns. The default is chosen at build time and isn't hard-coded elsewhere.
- **Current Claude API behavior to design for:** tool use can't be forced on the newest models, so prompts must ask for `propose`; past turns must be sent back unchanged; a reply can be a refusal.
- **Key storage:** encrypted, never in the `settings` table, logs, exports or error messages. Android: an AES key in Android Keystore. Windows: DPAPI through `jna-platform`, which is already a dependency. The UI shows the last 4 characters and a delete button.
- **Cost:** Kiln shows an estimate per request and per month from the token counts the provider reports. The default limit is $5 a month and the user can change it. At the limit, the assistant stops until they raise it or the month ends.
- **No background spending.** The model is called only when the user asks for something. If 25 or more listens have built up since the notes were last revised, the next request also asks the model to revise them.

### 9.9 When things go wrong

| Case | What happens |
|---|---|
| No connection | Says so. §7.4 and saved playlists still work |
| Key rejected, out of credit, rate limited | Plain message naming the cause, with a link to the provider's page |
| Refusal | Shown as a refusal, with the option to reword |
| App closed mid-request | Marked as interrupted, with a retry. Nothing half-saved |
| User cancels | Stops at once. Tokens already used still count |
| Library too small for the request | Fewer songs, and it says why. Never pads |

---

## 10. A head start

New history starts empty, so Kiln can bring in evidence from elsewhere. Setup offers playlist import before the first assistant request:

- **Playlists** from M3U8 or a CSV with title, artist and album, matched by `song_key`. Songs that don't match are listed. Imported songs become known (§7.1) and count toward the staple clock only: +2 when added by themselves, +0.5 as part of a run of 6 or more by one artist. Runs like that are usually album dumps.
- **Spotify extended streaming history.** The export includes the username, IP address, country, user agent and platform ([Spotify's field list](https://support.spotify.com/us/article/understanding-your-data/)). The importer reads only the song, artist, album, track link, end time, time played, start and end reasons, shuffle and skipped. It ignores the rest, and drops podcasts and private sessions entirely.
  - Spotify gives the time a stream **ended**, so the start is that minus the time played.
  - These go in `external_listen` (§6.6), because many songs won't be in the library.
  - Old plays fade on the same clocks. Five-year-old favorites barely affect "now", but still show up under forgotten favorites.

## 11. Privacy and security

- With no key set, Kiln makes no network calls. This is tested. Step 5 adds the `INTERNET` permission, and all network code lives in `:assistant`.
- **Sent when the user makes a request:** their message, taste notes, the digest, the library overview, and whatever rows the tools return. **Never sent:** file paths, device id, output device, exact timestamps (rounded to day and part of day), or the full history. With web search on, the provider also runs searches that can name songs and artists.
- **"See what was sent"** on any request shows its exact contents. Request records are kept for 30 days, then only the cost and picks remain.
- Setup says in plain words that the provider receives this data and links to its terms.
- **Android backup:** the database is left out of cloud backup and kept in device-to-device transfer. The API key is left out of both. Leaving the database out covers everything in it, playlists and settings included. Cloud backup stops at 25 MB anyway, which a large library plus history can pass, so the weekly export (§6.6) is the backup to rely on. Older Android versions need the older rules file as well.
- The repository never holds anyone's real history, playlists or keys. Test data is made up.

## 12. Testing

- **`ListenTracker`:** scripted events for every start and end cause, rapid skipping, seeking, muting, repeat-one, app death and pause-recording. Time heard never exceeds time passed.
- **Both players:** one shared set of scenarios must produce the same rows on Media3 and on the desktop actor. Includes skipping from a headphone button on Android, Next while paused, Next during repeat-one, and a queue with songs from different places.
- **Migration:** from the committed `4.db`.
- **Export, merge, delete:** merging the same file twice changes nothing, and deleted days stay deleted after merging an older file.
- **Taste rules:** made-up listeners with known behavior. One has a few weeks of history, falls for a new artist, and New interest must show it after 3 chosen plays over 2 days. One listens steadily and must see almost no false changes. One listens only by album and must still show up under New interest and Playing more than usual. One owns 300 songs by an artist and never plays them, and that artist must not appear as a favorite anywhere. One leaves the player running overnight, and it must barely matter.
- **Proposal checks:** every rule in §9.5, against deliberately bad proposals.
- **Provider:** recorded replies, including a refusal, a cut-off stream and a malformed tool call. No live calls in CI.
- **Speed:** with 200,000 listens and 40,000 tracks, closing a listen never blocks playback or the UI, and the digest is ready within 300 ms on the phone.

**It's working when**, after a month of Clay's use: the log matches what they remember playing, "What Kiln has noticed" tells them something true they hadn't said, and picks are heard more often than songs that come on by themselves.

## 13. Who decided what

**Clay:** the assistant uses the user's own key; the no-AI rule goes; it isn't limited to playlists; history is stored locally; it tracks songs chosen on purpose, albums heard cover to cover and songs skipped most, plus whatever else helps; the library means availability, not taste.

**Claude's calls, for Clay to check:**

1. History ships before the assistant, together with Android background playback.
2. Phone and desktop histories stay separate, merged by file rather than synced.
3. Kiln's database is left out of Google's cloud backup. A lost phone means losing history, playlists, likes and notes unless the export is on.
4. "Play what I love" defaults to 10% songs with no plays recorded, with up to 2 test picks in 20, always labelled.
5. $5 a month default limit, and nothing is ever spent in the background.
6. Claude first, others in step 6.
7. Web search is off by default.
8. All the numbers in §7.
9. Next while paused stays paused, and Next during repeat-one moves on. Auto-advance skips a song that won't open.

**Still Clay's to confirm:** that #37 ships as the finished WASAPI branch, not as dithered 16-bit (§5, step 2).

**Left to the builder:** class and file layout, exact SQL and indexes, caching of derived numbers, prompt wording, screen layout within the Spec Sheet look, how tool results are trimmed, and the split of `:assistant` into source sets.

## 14. Later

- **Hosted agent.** A personal agent on the provider's side, chosen in Settings as another backend, using the same tools and history. Clay plans one for their own use. Anything it does before being asked, such as a playlist waiting in the morning, is still cut by §11 of the main spec and would need its own decision.
- **Audio analysis on the device** (tempo, energy) if album notes prove too coarse.
- **Automatic sync** between devices. It touches the cross-device entry in the anti-roadmap and would need its own discussion.
