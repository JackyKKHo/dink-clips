# Privacy policy: Dink clips fork

This fork behaves exactly like [Dink](https://github.com/pajlads/DinkPlugin) except for video clips.
Everything Dink sends, and to where, is unchanged: notifications go **only to the webhook URLs you
enter**, and no data goes to the authors of Dink or of this fork.

## What clips record

- While at least one notifier has both **Send Image** and **Send 5s Clip** on, the plugin keeps the last few seconds of the game window in memory. The frames are downscaled, at most about 6 seconds, 180 frames and 64 MB.
- When one of those notifications fires, the plugin takes the frames from 4 s before to 1 s after it, encodes them as a GIF, and uploads it with the notification to **your** webhook(s), just as Dink uploads a screenshot.

## What clips never do

- **Nothing is kept on disk.** With *Clip Format* = MP4, the finished clip is written to a temporary file for under a second, so the local ffmpeg can produce it, and is deleted as soon as it has been read. Recorded frames never touch the disk. The buffer lives only in memory and is dropped when you log out, when you disable clips or the plugin, and whenever the bank PIN keypad is open. That way no frame of a PIN entry, or of what led up to it, is ever kept.
- No frames are recorded on the login screen.
- Nothing is uploaded unless a notification you enabled fires.

## Chat privacy

Clips follow Dink's **Hide Chat in Images** setting (Advanced section). Instead of hiding the
chat widget, which would make it flicker 10 times a second, the chat box and/or split private
messages are **blacked out in every recorded frame**:

| Setting | Clips |
|---|---|
| Hide None | nothing masked |
| Hide Split PMs (default) | each visible split private message line blacked out |
| Hide All | chat box and split private messages blacked out |

Anything else on screen, such as overlays, your inventory, or other players' names, is shown, just as in a Dink screenshot. If that is a concern, turn the clip option off for that notifier.

## ffmpeg

MP4 clips are encoded by **ffmpeg running on your own PC**. Nothing is sent to ffmpeg's authors or anyone else.

## Sound (Clip Audio, off by default)

With *Clip Audio* on, MP4 clips include sound. Only **RuneLite's own sound** is recorded: game sounds and music, at your in-game volume. A small helper bundled with the plugin (`dink-loopback.exe`, source in `tools/loopback/Loopback.cs`) uses Windows' per-process loopback capture on the RuneLite process, so **your microphone, Discord voice chat, music players, browsers and every other program are never captured**.

The last 8 seconds of sound are kept in memory only. When a clip is made, the clip's 5 seconds are written to a temporary file for under a second so ffmpeg can add them, then deleted. The helper runs only while clips with sound are wanted (logged in, a clip notifier on, Clip Audio on, MP4 format) and stops when you log out or turn the setting or the plugin off. It is copied to `.runelite/dink-clips/` so Windows can run it.

## Third parties

Discord, or whichever server your webhook points to, receives the GIF and handles it under its own privacy policy.
