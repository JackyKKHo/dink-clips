# How this fork was built and reviewed

One orchestrator (the main Claude Code session) wrote the feature, then ran two agents on it in parallel:

| Agent | Prompt | Allowed to edit | Job |
|---|---|---|---|
| Reviewer | [`agents/reviewer.md`](../agents/reviewer.md) | nothing | Find defects backed by quoted code and a concrete failure. It verifies the fixes in later rounds. |
| Tester | [`agents/tester.md`](../agents/tester.md) | `src/test/` only | Prove behaviour by running it. Bugs it finds stay in as `@Disabled("BUG: …")` tests until fixed. |

The prompts follow the structure researched for the earlier KC Drop Log project: XML-tagged role, context, instructions, rules and output format. Findings must cite evidence, style nits are banned, and there is a fixed verdict format. The orchestrator applies every fix, so the agents never race each other on `src/main`.

## Round 1

**Reviewer: SHIP AFTER FIXES.** All six findings were fixed in `bc8d0cb`.

| # | Finding | Fix |
|---|---|---|
| F1 | The in-flight frame counter could leak (dropped callbacks after a failed GPU readback, or `shutdownNow`), disabling capture until restart. | The counter resets in `start()`, and a request with no callback after 1 s is forgotten. |
| F2 | `LOADING` (any teleport or region load) wiped the 4 s history. | Loading pauses capture; only a real logout clears the buffer. |
| F3 | Stopping the plugin while a clip was pending meant the notification was never sent. | Pending clips complete with `null` on stop, so the screenshot fallback still goes out. |
| F4 | The memory bound didn't hold at maximum settings, and the docs figure was wrong. | A 48 MB byte budget; the docs are corrected. |
| F5 | Clips defaulted to on, which costs everyone with Send Image a full-frame readback 10 times a second. | Clips are opt-in, and the cost is documented. |
| F6 | A window resize inside the clip dropped the frames around the trigger. | The buffer resets on a size change, and the encoder uses the last frame as its reference. |

**Tester:** added 84 tests: the full message path compared byte for byte with a verbatim copy of upstream's handler, notifier wiring, encoder stress, recorder concurrency and privacy masks. It found 2 bugs, both fixed in `bc8d0cb`:

| # | Finding | Fix |
|---|---|---|
| B1 | **Upstream bug:** `%CLAN%` in the screenshot filename template threw an NPE and dropped the notification. Upstream builds embeds before the clan name is set. | Embeds are computed from the enriched body. |
| B2 | Folded identical-frame delays could overflow GIF's 16-bit delay field. | Long delays are split. |

## Round 2

**Reviewer: SHIP AFTER FIXES.** It confirmed all 8 round-1 fixes, and that computing embeds from the enriched body changes no other upstream field and doesn't duplicate embeds. It raised 2 new findings:

| # | Finding | Fix |
|---|---|---|
| F1 | At a high *Clip Max Width* or *Clip Frame Rate*, the 48 MB cap evicted the "4 s before" part of the clip. | The recording width is clamped so that a full 6 s window always fits the budget (about 855 px at 10 fps and 605 px at 20 fps for 16:9). Tests check every fps from 5 to 20. |
| F2 | (low) The stale-request reset could write off a merely slow worker, letting full-size images pile up. | Requested and queued frames are counted separately. Only requests whose callback never arrived are written off, never queued work, and a generation counter ignores late callbacks. |

## Round 3

**Reviewer: SHIP.** It confirmed both round-2 fixes. One low finding: the width clamp used the game's aspect ratio rather than the stretched canvas's. Fixed: the clamp now uses `getStretchedDimensions()` when stretched mode is on.

## Round 4: MP4 clips (user asked for "AVIF quality")

No free pure-Java AV1 encoder exists, and Discord transcodes AVIF anyway. The user chose **MP4 (H.264) via a local ffmpeg**, with GIF as the fallback.

**Reviewer: SHIP AFTER FIXES.** All five findings were fixed:

| # | Finding | Fix |
|---|---|---|
| F1 | (high) The 30 s timeout did not cover the stdin write, so a stalled ffmpeg could wedge the encoder thread forever. | A watchdog kills ffmpeg after 30 s; the broken pipe then ends the write, and the clip falls back to GIF. |
| F2 | The lazily cached 15-bit pixels added about 2 B/px to buffered frames that the budget did not count. | No cache on buffered frames: GIF encoding converts once into a local copy (`to15Bit`). |
| F3 | (low) The constant-rate MP4 sped up the whole clip across a loading gap. | Frames are laid on a fixed grid at the median interval, so a gap holds the last image for its real length. |
| F4 | (low) A missing ffmpeg was searched for again on every clip. | "Not found" is cached for 60 s. |
| F5 | (low) `deleteOnExit` leaked an entry per encode, and the temp file could survive a timeout. | `deleteOnExit` is removed; after a kill, the encoder waits up to 2 s, then deletes. |
