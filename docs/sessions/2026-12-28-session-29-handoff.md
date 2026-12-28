# Session 29 Handoff: finish #37, then build listening history

**Authored:** 2026-12-28 (Session 29, a cloud session: docs only, no code, no Gradle run)
**Since the last handoff:** Session 28 (2026-09-23/24) closed #28 and #38 and built the #37 fix. This session designed the listening history and AI assistant and planned step 1. Both are in PR #41.
**For:** a session on Clay's Windows desktop (Cortex). The laptop won't do for job 1, which needs the desktop's audio output and the `D:\tiddl` library.

## Where things stand

| Item | State |
|---|---|
| #28, #31, #38 | Closed |
| **#37** (24/32-bit files won't play on desktop) | Fixed on `phase-2b/issue-37-wasapi-shared` @ `017ddca`. No PR yet, and CI has never run on it. Merged cleanly with PR #41's branch on 2026-12-28 |
| **Listening history** | Plan approved. Not started |
| #32 (duplicate rows on Android) | Not started. Next after listening history |
| PR #40 (`/review` bot) | Open since October. Not part of this work; leave it alone |

## How to work

Read "Working with Clay" in `CLAUDE.md` first. In short: technical decisions are yours, Clay does the listening and hands-on checks, and when confidence isn't high you ask Clay to carry a prompt to Gemini 4 Carbon and GPT Astra-6.3.

## Job 1: finish #37

Plan: `docs/superpowers/plans/2026-09-23-issue-37-wasapi-shared.md`, on the branch. Its checkboxes were never ticked, but the commits show Tasks 1–8 done, plus Task 9's `CLAUDE.md` edits (Steps 3–4) and the fixes from a final review. What's left:

1. Merge the latest `main` into the branch. Don't rebase: the history is pushed.
2. **Step 1:** the plan's canonical build, then the device tests with `--rerun`. `WasapiFormatProbeTest` and `WasapiDeviceTest` must show `skipped="0"` in their XML reports. A skip isn't a pass.
3. **Step 2:** the nine-row smoke. Find all the test songs first, so Clay can do it in one sitting. If you can control the desktop, do the clicking and leave Clay the sound.
4. Open the PR, let CI and the Codex bot finish, fix what's real, and ask Clay for the merge.
5. **Step 5:** post the smoke results on #37, close it, and file the exclusive-mode issue.

## Job 2: listening history, PR A

Plan: `docs/superpowers/plans/2026-12-28-listening-history.md`, Tasks 1–8, from the latest `main`, with `superpowers:subagent-driven-development`.

- If job 1 is waiting on Clay, start with Tasks 1–5. They don't depend on it. Task 6 does.
- Task 8 ends with an outside review by both models before the merge. A listen that's logged wrong can't be recorded again.

## Job 3: listening history, PR B

Same plan, Tasks 9–13, once PR A is merged. The approval covers both pull requests, so carry on without asking. If the context is getting long, write a handoff and let a new session take it.

## After that

Follow the order in §5 of [the assistant spec](../superpowers/specs/2026-12-27-ai-assistant-and-listening-history-design.md): #32 and the skip-and-stop rule on Android, then the screens the assistant depends on. Each step gets its own plan first.

Still open outside that spec: the Spec Sheet redesign, Phase 2b-B B1, Robolectric tests for the Android `loadQueue` guards, and backfill progress that only updates every 100 tracks. The last two are described in the [Session 27 handoff](2026-09-23-session-27-handoff.md), along with device serials and environment notes.

## Not verified

- Nothing in the listening-history plan has been compiled. Its SQL was run against a copy of the committed `4.db`, and the files it names were checked to exist.
- Device state is from September. Run `adb devices` before planning around a phone.
- After three months away, Gradle may have dropped the Android libraries from its cache. If every AAR fails to transform, run once with `--refresh-dependencies`.
- A red Android check in CI can be a failed download, seen twice on 2026-12-28: once in Robolectric (`MavenArtifactFetcher`), once as `429 Too Many Requests` from Maven Central. PR builds only read the Gradle cache that `main`'s builds save, and it was empty after three months without one. The build that follows PR #41's merge should refill it. If you see this again, re-run the job once.

## Prompt for the next session

> Pick up Kiln from `docs/sessions/2026-12-28-session-29-handoff.md` on the latest `main`. Read it and "Working with Clay" in `CLAUDE.md`, then do jobs 1, 2 and 3 in order. Make the technical calls yourself. Come to me for listening tests, hands-on checks, merges, and prompts to carry to Gemini 4 Carbon or GPT Astra-6.3.
