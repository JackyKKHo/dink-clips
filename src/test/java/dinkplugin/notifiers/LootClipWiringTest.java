package dinkplugin.notifiers;

import com.google.inject.testing.fieldbinder.Bind;
import dinkplugin.util.KillCountService;
import dinkplugin.util.RaidTracker;
import net.runelite.api.NPC;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.ItemID;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.game.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;

import java.util.Collections;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LootClipWiringTest extends MockedNotifierTest {

    private static final int RUBY_PRICE = 900;

    @Bind
    @InjectMocks
    LootNotifier notifier;

    @Bind
    @InjectMocks
    RaidTracker raidTracker;

    @Bind
    @InjectMocks
    KillCountService killCountService;

    @Override
    @BeforeEach
    protected void setUp() {
        super.setUp();
        when(config.notifyLoot()).thenReturn(true);
        when(config.lootIcons()).thenReturn(false);
        when(config.minLootValue()).thenReturn(500);
        when(config.includePlayerLoot()).thenReturn(true);
        when(config.lootIncludeClueScrolls()).thenReturn(true);
        when(config.lootNotifyMessage()).thenReturn("%USERNAME% has looted: %LOOT% from %SOURCE% for %TOTAL_VALUE% gp");
        when(localPlayer.getWorldLocation()).thenReturn(new WorldPoint(0, 0, 0));
        mockItem(ItemID.RUBY, RUBY_PRICE, "Ruby");
    }

    private void dropRuby() {
        NPC npc = mock(NPC.class);
        when(npc.getName()).thenReturn("Rasmus");
        when(npc.getId()).thenReturn(9999);
        mockNpcs(new NPC[] {npc});
        plugin.onNpcLootReceived(new NpcLootReceived(npc, Collections.singletonList(new ItemStack(ItemID.RUBY, 1))));
    }

    @ParameterizedTest(name = "image={0} clip={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void clipOnlyWhenImageAndClipAreOn(boolean image, boolean clip) {
        when(config.lootSendImage()).thenReturn(image);
        when(config.lootSendClip()).thenReturn(clip);
        when(config.lootImageMinValue()).thenReturn(0);

        dropRuby();

        ClipWiring.assertRoute(messageHandler, image, clip);
    }

    @Test
    void imageMinValueStillGatesTheClip() {
        when(config.lootSendImage()).thenReturn(true);
        when(config.lootSendClip()).thenReturn(true);
        when(config.lootImageMinValue()).thenReturn(RUBY_PRICE + 1);

        dropRuby();

        // below the screenshot threshold: no image and no clip
        ClipWiring.assertRoute(messageHandler, false, true);
    }

    @Test
    void imageMinValueMetSendsTheClip() {
        when(config.lootSendImage()).thenReturn(true);
        when(config.lootSendClip()).thenReturn(true);
        when(config.lootImageMinValue()).thenReturn(RUBY_PRICE);

        dropRuby();

        ClipWiring.assertRoute(messageHandler, true, true);
    }
}
