package dinkplugin.notifiers;

import com.google.inject.testing.fieldbinder.Bind;
import dinkplugin.domain.CollectionLogRank;
import dinkplugin.util.ItemSearcher;
import dinkplugin.util.KillCountService;
import net.runelite.api.GameState;
import net.runelite.api.StructComposition;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.ItemID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;

import static dinkplugin.notifiers.CollectionNotifier.TOTAL_ENTRIES;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CollectionClipWiringTest extends MockedNotifierTest {

    @Bind
    @InjectMocks
    CollectionNotifier notifier;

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
        Thread thread = Thread.currentThread();
        Mockito.doAnswer(invocation -> Thread.currentThread() == thread).when(client).isClientThread();
        when(client.getVarbitValue(VarbitID.OPTION_COLLECTION_NEW_ITEM)).thenReturn(1);
        when(client.getVarpValue(VarPlayerID.COLLECTION_COUNT_MAX)).thenReturn(TOTAL_ENTRIES);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);

        when(client.getVarpValue(VarPlayerID.COLLECTION_COUNT)).thenReturn(0);
        VarbitChanged init = new VarbitChanged();
        init.setVarpId(VarPlayerID.COLLECTION_COUNT);
        init.setValue(0);
        notifier.onVarPlayer(init);

        int[] thresholds = {0, 100, 300, 500, 700, 900, 1000, 1100, 1200, 1300, 1400};
        CollectionLogRank[] ranks = CollectionLogRank.values();
        for (int i = 0; i < ranks.length; i++) {
            StructComposition s = mock(StructComposition.class);
            when(s.getIntValue(CollectionLogRank.THRESHOLD_PARAM)).thenReturn(thresholds[i]);
            when(client.getStructComposition(ranks[i].getStructId())).thenReturn(s);
        }
        notifier.onTick();

        when(config.notifyCollectionLog()).thenReturn(true);
        when(config.collectionNotifyMessage()).thenReturn("%USERNAME% has added %ITEM% to their collection");
        when(config.collectionDenylist()).thenReturn("");
    }

    @ParameterizedTest(name = "image={0} clip={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void clipOnlyWhenImageAndClipAreOn(boolean image, boolean clip) {
        when(config.collectionSendImage()).thenReturn(image);
        when(config.collectionSendClip()).thenReturn(clip);
        String item = "Seercull";
        when(itemSearcher.findItemId(item)).thenReturn(ItemID.DAGANOTH_CAVE_MAGIC_SHORTBOW);
        mockItem(ItemID.DAGANOTH_CAVE_MAGIC_SHORTBOW, 23_000, item);

        notifier.onChatMessage("New item added to your collection log: " + item);

        ClipWiring.assertRoute(messageHandler, image, clip);
    }
}
