# Testing the clips fork

## Automated

```
./gradlew test                      # upstream Dink tests + clip tests
DINK_CLIP_BENCH="C:\path\to\a\screenshot.png" ./gradlew test --tests "*ClipBenchmarkTest" -i
```
The benchmark prints the GIF size and encode time, and writes `build/clip-bench/pan.gif` and `still.gif` for you to look at.

## In game (dev client)

1. **Start the dev client:** use the desktop or Start menu shortcut **RuneLite dev (Dink clips)**, or run
   `powershell -ExecutionPolicy Bypass -File tools\start-dev-client.ps1`.
   It builds the plugin, copies the jar to `~/.runelite/dink-clips/dev-client/` and starts that copy, so a
   rebuild can't disturb a client you are playing on.
2. **Turn the Plugin Hub Dink off in this client:** open *Plugin Hub* and toggle off **Dink**, so only the fork runs.
   Otherwise you get every notification twice. Both share the `dinkplugin` settings, so your
   webhooks and options carry over. Turn the Hub Dink back on in your normal client.
3. Put a **throwaway test channel's** webhook in *Primary Webhook URLs*.
4. Run the checks:

| # | Do | Expect |
|---|---|---|
| 1 | Loot section: *Send Image* on, *Send 5s Clip* on, *Min Loot value* 1. Kill anything. | An MP4 that plays in Discord (embed text above it): the kill, then the drop appearing, about 5 s long. |
| 1b | *Clip Format* = GIF, or set *ffmpeg Path* to a wrong path | A looping GIF instead (the fallback). |
| 2 | Same, *Send 5s Clip* off | A normal screenshot, exactly as upstream Dink. |
| 3 | Die somewhere safe (Death notifier on) | A GIF of the last 4 s before death. |
| 4 | *Hide Chat in Images* = Hide All, then trigger loot | Chat box black in every frame, with no flicker in game. |
| 5 | Open the bank PIN, enter it, and trigger loot within 4 s | The clip starts after the PIN screen closed (or a screenshot if fewer than 2 frames). |
| 6 | Log in and trigger loot within 1 s | Screenshot fallback (no history yet). |
| 7 | Resize the window and use stretched mode, then trigger | The clip still looks right and the chat mask is still in the right place. |
| 8 | Turn off all four *Send 5s Clip* options | No CPU change versus upstream; nothing recorded. |
| 9 | *Clip Frame Rate* 30, *Clip Max Width* 1280, pan the camera, trigger | It still arrives, shrunk if it had to be, and is never rejected by Discord. |

If something fails, the client log (`~/.runelite/logs/client.log`) has lines from `dinkplugin.clip`.
