# 5-second clips: design notes

> **Format:** clips are **MP4 (H.264)** by default, encoded by a local ffmpeg, and **GIF** is the fallback. MP4 has full
> colour, and on the benchmark it was about 9× smaller (0.46 MB vs 4.1 MB) and encoded in 0.08 s. The MP4 path runs an
> external program, so this fork is **no longer Plugin Hub eligible** while MP4 is used. Set *Clip Format* = GIF for a pure-Java build.

This fork adds one feature to [Dink](https://github.com/pajlads/DinkPlugin): for the **Loot**, **Pet**,
**Collection Log** and **Death** notifiers, the screenshot can be replaced by a 5-second animated GIF
covering **4 seconds before** the notification and **1 second after** it. Everything else in Dink is unchanged.

## Settings

| Where | Key | Default | Meaning |
|---|---|---|---|
| Loot / Pet / Collection Log / Death | `lootSendClip`, `petSendClip`, `collectionSendClip`, `deathSendClip` | **off** (opt-in) | Send a clip instead of the screenshot. Only applies when that notifier's **Send Image** is on (and, for loot, the *Screenshot Min Value* is met). |
| Video Clips | `clipFormat` | MP4 | MP4 via ffmpeg (falls back to GIF when ffmpeg is missing or fails) or GIF. |
| Video Clips | `ffmpegPath` | blank | Optional path to ffmpeg; blank = PATH, then a winget install. |
| Video Clips | `clipFps` | 10 | Frames per second recorded (5–60), on a fixed-rate schedule. The game draws 50 fps unless the GPU plugin's *Unlock FPS* is on, so a clip never has more than that. GIF tops out at 50 fps (2 cs delays), so a 60 fps recording is thinned to ~30 fps for GIF; MP4 keeps all 60. |
| Video Clips | `clipMaxWidth` | 560 px | Frames are downscaled to this width when they are recorded. It is lowered automatically so that 6 s always fit in *Clip Memory* (frames are 24-bit, 3 B/px) (16:9 at 96 MB: about 980 px at 10 fps, 570 px at 30 fps, 410 px at 60 fps). |
| Video Clips | `clipMemoryMb` | 96 MB | Memory for the rolling buffer (64–1024 MB). 16:9 at 60 fps: 256 MB ≈ 660 px, 512 MB ≈ 940 px. Must stay well under RuneLite's max heap. |
| Video Clips | `clipInsideEmbed` | on | On Discord URLs, an MP4 clip is sent as a **components v2** message (`?with_components=true`, flag `1<<15`): the embed is rebuilt as a container tinted with the embed colour (author, title, description and thumbnail in a section; fields as one text block; the video in a media gallery via `attachment://`; item-icon embeds as a second gallery; footer and timestamp as `-#` subtext). Dink's own fields (`type`, `extra`, ...) stay in the payload. If Discord answers 400, the classic embed plus a separate video attachment is sent instead. Other hosts always get the classic payload. |
| Video Clips | `clipAudio` | off | MP4 clips get an AAC 128 kbps sound track. `AudioRecorder` runs the bundled `dink-loopback.exe` (Windows process loopback on this JVM's pid, process tree included; 48 kHz stereo s16le on stdout, silence written while RuneLite is quiet so the stream stays real-time) and keeps an 8 s ring buffer. Audio is lined up with frame timestamps by the least-delayed chunk arrival over the last 5 s. The PCM for exactly the resampled video range goes to ffmpeg as a second input (temp file). Live check: `DINK_AUDIO_LIVE=1` runs `AudioRecorderLiveTest`. Rebuild the helper with `tools/loopback/build.ps1`. |

## Flow

```
client thread, every frame                  capture thread              encode thread
DrawManager everyFrame ─► FrameRecorder.onEveryFrame
   throttle to clipFps; skip unless logged in and a clip notifier is on
   bank PIN open → clear buffer, skip
   read chat/PM widget bounds (privacy masks)
   requestNextFrameListener ───────────────► toFrame(): downscale, black out masks,
                                              15-bit RGB ─► rolling buffer (≤ 6 s, ≤ 360 frames, ≤ Clip Memory)
   region load (LOADING) → pause, keep history; logout / login screen → clear
   frame size changes (resize, mode switch) → clear (one GIF = one size)

Notifier fires → BaseNotifier.createMessage(sendImage, sendClip, body)
  → DiscordMessageHandler: grab a normal screenshot now (fallback),
    FrameRecorder.captureGif() waits 1.15 s ─► window [t-4 s, t+1 s] ─► ClipFitter.fit ─► GIF bytes
  → GIF fits: POST multipart with `<name>.gif` (embed image = attachment://<name>.gif)
  → no clip (too few frames, too big, error): POST the screenshot, embed image renamed to .png
```

## MP4 encoder (`Mp4Encoder`)

- **Encoding:** raw 24-bit RGB frames are piped to `ffmpeg -f rawvideo -pix_fmt rgb24 … -c:v libx264 -preset veryfast -crf N -pix_fmt yuv420p -movflags +faststart`. The playback rate is the measured capture rate (the schedule is fixed-rate).
- **Output file:** written to a temporary `dink-clip-*.mp4`, read back, and deleted at once (`deleteOnExit` as a backstop). MP4 needs a seekable output for `+faststart`, which lets Discord start playing straight away.
- **Fitting the limit:** CRF 20, then 26, then 30 at 75 % size. If ffmpeg fails (missing, exit code, 30 s timeout), the GIF encoder is used instead.
- **In Discord:** a video can't be an embed image, so the embed keeps its text and the MP4 appears as a playable attachment in the same message.
- **Finding ffmpeg:** the configured path, else PATH, else `%LOCALAPPDATA%\Microsoft\WinGet\Links` / `Packages\Gyan.FFmpeg*`. That last check means a winget install is found without restarting Windows.

## GIF encoder (`GifEncoder`)

The encoder is pure Java with no native code, so the plugin stays eligible for the Plugin Hub (which forbids bundling ffmpeg).

- **Global palette:** one 255-colour palette for the whole clip, built by median cut over every pixel of every frame. Because the palette is shared, a pixel that doesn't change keeps the same index from frame to frame.
- **Delta frames:** after the first frame, only the bounding box of changed pixels is written, and unchanged pixels inside it are transparent (index 255, disposal "leave in place"). Identical frames are folded into a 1×1 delay frame, so timing stays exact.
- **Delays:** taken from the real capture timestamps, in centiseconds, carrying the rounding error forward; minimum 2 cs.
- **LZW:** standard GIF variable-width LZW, with a clear code once the table reaches 4096 entries.

## Fitting under Discord's limit (`ClipFitter`)

The limit is `Embed.MAX_IMAGE_SIZE`, the same 8 MB Dink uses for screenshots. Attempts run in order: as recorded → 75 % size → 75 % size at half the frame rate → 50 % size at half the frame rate. If none fits, the notification falls back to the screenshot.

Benchmark on a real 1.5 MP screenshot (`ClipBenchmarkTest`, opt-in with `DINK_CLIP_BENCH=<png>`), 50 frames at 560 px:

| Scene | GIF | MP4 |
|---|---|---|
| Camera panning the whole clip (worst case) | 4.1 MB, ~0.24 s | 0.46 MB, ~0.08 s |
| Static camera, small animation | 0.08 MB, ~0.02 s | 0.07 MB, ~0.06 s |
| 60 fps camera pan, 301 frames at ~600 px | 4.2 MB after fitting (thinned to ~30 fps), ~2.3 s | 0.28 MB at 60/1 fps, ~0.21 s |

## Cost when idle

If no clip notifier is enabled, `onEveryFrame` returns after a clock comparison and a few config reads, at most `clipFps` times a second. Frames are only requested while a clip is wanted.

While recording, capture is throttled to `clipFps`, and each capture is a full-frame readback on the client thread. With the GPU plugin that means a synchronous `glReadPixels` of the whole canvas, the same thing a Dink screenshot costs, but done `clipFps` times a second. On most PCs this doesn't show; on weak GPUs or at 4K, lower *Clip Frame Rate*. That cost is why clips are **off by default**.

Downscaling happens off the client thread. At most 2 frames are in flight: extra frames are skipped, never queued, and a request whose callback never arrives is forgotten after 1 s. The buffer is capped at 360 frames and *Clip Memory* (96 MB by default). At the defaults (560×315, 10 fps), the 6 s window holds 60 frames, about 21 MB.

If the plugin stops while a clip is pending, the clip completes empty and the notification still goes out with its screenshot.

## Files

- `src/main/java/dinkplugin/clip/ClipFrame.java`: a frame stored as 15-bit RGB
- `src/main/java/dinkplugin/clip/FrameRecorder.java`: capture, the rolling buffer, privacy masking, and the trigger window
- `src/main/java/dinkplugin/clip/GifEncoder.java`: the animated GIF encoder
- `src/main/java/dinkplugin/clip/ClipFitter.java`: the size-limit fallbacks
- `DiscordMessageHandler.createMessage(url, sendImage, sendClip, body)`: clip-or-screenshot upload
- `BaseNotifier.createMessage(..., sendClip, ...)`: used by Loot, Pet, Collection and Death notifiers

## Known limits

- **Split private messages** are masked line by line (the visible text widgets inside the PM layer), not the whole PM layer. The layer is invisible and spans much of the game view, and masking it blacked out half the clip (fixed 2026-12-14).

- GIF means 256 colours. Gradients band slightly; game art survives well.
- The clip shows what RuneLite draws, overlays included (the same as Dink screenshots).
- When the 5 seconds span a login or a bank PIN screen, the clip only contains the frames after it. If there are fewer than 2 frames, the screenshot is sent instead.
- Notifications that bring their own image (for example Trade) keep their screenshot.
