package dinkplugin.clip;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum ClipFormat {
    MP4("MP4 video (needs ffmpeg)"),
    GIF("Animated GIF");

    private final String displayName;

    @Override
    public String toString() {
        return displayName;
    }
}
