package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.Test;

final class M3SpawnPreparationRegistrationTest {
    @Test
    void theLoadListenerExistsOnlyInTheTickGatedMode() {
        assertFalse(M3SpawnPreparationRegistration.registersAtLoad(false));
        assertTrue(M3SpawnPreparationRegistration.registersAtLoad(true));
    }

    @Test
    void onlyTheOverworldRegistersItsState() {
        assertTrue(M3SpawnPreparationRegistration.isOverworldLoad(M3WorldDimension.OVERWORLD));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad("minecraft:the_nether"));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad("minecraft:the_end"));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad(null));
    }

    @Test
    void inTheTickGatedModeTheListenerIsRegisteredOnceAndRegistersOnlyTheOverworldBeforeSpawn() throws Exception {
        MinecraftServer server = M3OffThreadTestServer.allocate(Path.of("unused"), false);
        List<M3SpawnPreparationRegistration.WorldLoadListener> listeners = new ArrayList<>();
        List<MinecraftServer> registered = new ArrayList<>();

        M3SpawnPreparationRegistration.registerLoadListener(true, listeners::add, registered::add);
        assertEquals(1, listeners.size(), "the LOAD event must receive exactly one listener");

        listeners.get(0).onWorldLoad(server, M3WorldDimension.OVERWORLD);
        assertEquals(1, registered.size(), "the overworld must register its state on LOAD");
        assertSame(server, registered.get(0));

        listeners.get(0).onWorldLoad(server, "minecraft:the_nether");
        listeners.get(0).onWorldLoad(server, "minecraft:the_end");
        assertEquals(1, registered.size(), "other dimensions must not register the overworld's state");
    }

    @Test
    void outsideTheTickGatedModeNoListenerIsRegistered() {
        List<M3SpawnPreparationRegistration.WorldLoadListener> listeners = new ArrayList<>();
        List<MinecraftServer> registered = new ArrayList<>();
        M3SpawnPreparationRegistration.registerLoadListener(false, listeners::add, registered::add);
        assertTrue(listeners.isEmpty());
        assertTrue(registered.isEmpty());
    }

    /**
     * The Fabric event itself cannot run in a unit test, so the mod's wiring is checked in its source. Comments and
     * whitespace are removed first. The whole wiring expression must match exactly, which pins the gate argument, the
     * overworld dimension source and the state registrar. A statically dead block is rejected separately.
     */
    @Test
    void theModWiresTheFabricLoadEventIntoTheTestedRegistrar() throws IOException {
        String source = withoutComments(
                Files.readString(Path.of("src/main/java/dev/rsfabric/frontend/Phase4EventProbeMod.java")));
        String wiring = "M3SpawnPreparationRegistration.registerLoadListener("
                + "Boolean.getBoolean(M3_TICK_GATE_PROPERTY),"
                + "listener->ServerWorldEvents.LOAD.register((server,world)->"
                + "listener.onWorldLoad(server,M3WorldDimension.id(world))),"
                + "M3PlayerSessionBridge::registerWorldCellStateBeforeSpawnPreparation);";
        assertTrue(source.contains(wiring), "the LOAD wiring must match exactly");
        assertFalse(source.contains("if(false)"), "the LOAD wiring must not sit in a dead block");
    }

    private static String withoutComments(String source) {
        return Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL).matcher(source).replaceAll("")
                .replaceAll("(?m)//.*$", "").replaceAll("\\s+", "");
    }
}
