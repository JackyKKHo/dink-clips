package dinkplugin.notifiers;

import com.google.inject.testing.fieldbinder.Bind;
import dinkplugin.util.ItemSearcher;
import dinkplugin.util.KillCountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;

import java.util.stream.IntStream;

import static dinkplugin.notifiers.PetNotifier.MAX_TICKS_WAIT;
import static org.mockito.Mockito.when;

class PetClipWiringTest extends MockedNotifierTest {

    @Bind
    @InjectMocks
    PetNotifier notifier;

    @Bind
    @Mock
    ItemSearcher itemSearcher;

    @Bind
    @InjectMocks
    KillCountService killCountService;

    @Override
    @BeforeEach
    protected void setUp() {
        super.setUp();
        when(config.notifyPet()).thenReturn(true);
        when(config.petIncludeDuplicates()).thenReturn(true);
        when(config.petNotifyMessage()).thenReturn("%USERNAME% got a pet");
    }

    @ParameterizedTest(name = "image={0} clip={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void clipOnlyWhenImageAndClipAreOn(boolean image, boolean clip) {
        when(config.petSendImage()).thenReturn(image);
        when(config.petSendClip()).thenReturn(clip);

        notifier.onChatMessage("You feel something weird sneaking into your backpack.");
        IntStream.rangeClosed(0, MAX_TICKS_WAIT).forEach(i -> notifier.onTick());

        ClipWiring.assertRoute(messageHandler, image, clip);
    }
}
