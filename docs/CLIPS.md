# 5-second clips: design notes

This fork adds one feature to [Dink](https://github.com/pajlads/DinkPlugin): for the **Loot**, **Pet**,
**Collection Log** and **Death** notifiers, the screenshot can be replaced by a 5-second animated GIF
covering **4 seconds before** the notification and **1 second after** it. Everything else in Dink is unchanged.

## Settings

| Where | Key | Default | Meaning |
|---|---|---|---|
| Loot / Pet / Collection Log / Death | `lootSendClip`, `petSendClip`, `collectionSendClip`, `deathSendClip` | **off** (opt-in) | Send a clip instead of the screenshot. Only applies when that notifier's **Send Image** is on (and, for loot, the *Screenshot Min Value* is met). |
| Video Clips | `clipFps` | 10 | Frames per second recorded (5–30). |
| Video Clips | `clipMaxWidth` | 560 px | Frames are downscaled to this width when they are recorded. It is lowered automatically so that 6 s always fit in 64 MB (16:9: about 990 px at 10 fps, 700 px at 20 fps, 570 px at 30 fps). |

## Flow

```
client thread, every frame                  capture thread              encode thread
DrawManager everyFrame ─► FrameRecorder.onEveryFrame
   throttle to clipFps; skip unless logged in and a clip notifier is on
   bank PIN open → clear buffer, skip
   read chat/PM widget bounds (privacy masks)
   requestNextFrameListener ───────────────► toFrame(): downscale, black out masks,
                                              15-bit RGB ─► rolling buffer (≤ 6 s, ≤ 180 frames, ≤ 64 MB)
   region load (LOADING) → pause, keep history; logout / login screen → clear
   frame size changes (resize, mode switch) → clear (one GIF = one size)

Notifier fires → BaseNotifier.createMessage(sendImage, sendClip, body)
  → DiscordMessageHandler: grab a normal screenshot now (fallback),
    FrameRecorder.captureGif() waits 1.15 s ─► window [t-4 s, t+1 s] ─► ClipFitter.fit ─► GIF bytes
  → GIF fits: POST multipart with `<name>.gif` (embed image = attachment://<name>.gif)
  → no clip (too few frames, too big, error): POST the screenshot, embed image renamed to .png
```

## Encoder (`GifEncoder`)

The encoder is pure Java with no native code, so the plugin stays eligible for the Plugin Hub (which forbids bundling ffmpeg).

- **Global palette:** one 255-colour palette for the whole clip, built by median cut over every pixel of every frame. Because the palette is shared, a pixel that doesn't change keeps the same index from frame to frame.
- **Delta frames:** after the first frame, only the bounding box of changed pixels is written, and unchanged pixels inside it are transparent (index 255, disposal "leave in place"). Identical frames are folded into a 1×1 delay frame, so timing stays exact.
- **Delays:** taken from the real capture timestamps, in centiseconds, carrying the rounding error forward; minimum 2 cs.
- **LZW:** standard GIF variable-width LZW, with a clear code once the table reaches 4096 entries.

## Fitting under Discord's limit (`ClipFitter`)

The limit is `Embed.MAX_IMAGE_SIZE`, the same 8 MB Dink uses for screenshots. Attempts run in order: as recorded → 75 % size → 75 % size at half the frame rate → 50 % size at half the frame rate. If none fits, the notification falls back to the screenshot.

Benchmark on a real 1.5 MP screenshot (`ClipBenchmarkTest`, opt-in with `DINK_CLIP_BENCH=<png>`), 50 frames at 560 px:

| Scene | GIF size | Encode time |
|---|---|---|
| Camera panning the whole clip (worst case) | 4.1 MB | ~0.24 s |
| Static camera, small animation | 0.08 MB | ~0.02 s |

## Cost when idle

If no clip notifier is enabled, `onEveryFrame` returns after a clock comparison and a few config reads, at most `clipFps` times a second. Frames are only requested while a clip is wanted.

While recording, capture is throttled to `clipFps`, and each capture is a full-frame readback on the client thread. With the GPU plugin that means a synchronous `glReadPixels` of the whole canvas, the same thing a Dink screenshot costs, but done `clipFps` times a second. On most PCs this doesn't show; on weak GPUs or at 4K, lower *Clip Frame Rate*. That cost is why clips are **off by default**.

Downscaling happens off the client thread. At most 2 frames are in flight: extra frames are skipped, never queued, and a request whose callback never arrives is forgotten after 1 s. The buffer is capped at 180 frames and 64 MB. At the defaults (560×315, 10 fps), the 6 s window holds 60 frames, about 21 MB.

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
