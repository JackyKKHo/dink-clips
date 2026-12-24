package dinkplugin.notifiers;

import com.google.inject.testing.fieldbinder.Bind;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.SkullIcon;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.gameval.VarbitID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

class DeathClipWiringTest extends MockedNotifierTest {

    @Bind
    @InjectMocks
    DeathNotifier notifier;

    @Override
    @BeforeEach
    protected void setUp() {
        super.setUp();
        when(config.notifyDeath()).thenReturn(true);
        when(config.deathNotifPvpEnabled()).thenReturn(true);
        when(config.deathIgnoreSafe()).thenReturn(true);
        when(config.deathNotifyMessage()).thenReturn("%USERNAME% has died, losing %VALUELOST% gp");
        when(config.deathNotifPvpMessage()).thenReturn("%USERNAME% has been PKed by %PKER% for %VALUELOST% gp");
        when(client.getVarbitValue(VarbitID.INSIDE_WILDERNESS)).thenReturn(1);
        mockNpcs(new NPC[0]);
        mockPlayers(new Player[0]);
        when(localPlayer.getWorldLocation()).thenReturn(new WorldPoint(0, 0, 0));
        when(localPlayer.getLocalLocation()).thenReturn(new LocalPoint(0, 0));
        when(localPlayer.getSkullIcon()).thenReturn(SkullIcon.NONE);
        when(npcManager.getHealth(anyInt())).thenReturn(50);
    }

    @ParameterizedTest(name = "image={0} clip={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void clipOnlyWhenImageAndClipAreOn(boolean image, boolean clip) {
        when(config.deathSendImage()).thenReturn(image);
        when(config.deathSendClip()).thenReturn(clip);

        plugin.onActorDeath(new ActorDeath(localPlayer));

        ClipWiring.assertRoute(messageHandler, image, clip);
    }
}
