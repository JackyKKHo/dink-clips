package dinkplugin.notifiers;

import dinkplugin.message.DiscordMessageHandler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Shared assertion: the clip overload is used if and only if both Send Image and Send Clip are on. */
final class ClipWiring {
    private ClipWiring() {
    }

    static void assertRoute(DiscordMessageHandler handler, boolean expectImage, boolean expectClip) {
        if (expectImage && expectClip) {
            verify(handler, times(1)).createMessage(any(), eq(true), eq(true), any());
            verify(handler, never()).createMessage(any(), anyBoolean(), any());
        } else {
            verify(handler, times(1)).createMessage(any(), eq(expectImage), any());
            verify(handler, never()).createMessage(any(), anyBoolean(), anyBoolean(), any());
        }
    }
}
