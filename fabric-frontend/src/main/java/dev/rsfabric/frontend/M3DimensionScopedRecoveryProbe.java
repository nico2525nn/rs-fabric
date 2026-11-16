package dev.rsfabric.frontend;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

/** Opt-in read-only proof that an End recovery leaves same-position cells in other dimensions intact. */
final class M3DimensionScopedRecoveryProbe {
    private static final String CAPTURE_PROPERTY = "rsfabric.m3.testDimensionScopedRecovery";
    private static final String POSITION_PROPERTY = "rsfabric.m3.playerActionPersistencePreparePosition";
    private static final String EXPECTATIONS_PROPERTY = "rsfabric.m3.dimensionScopedRecoveryExpectations";
    private static final String[] OTHER_DIMENSIONS = {
        M3WorldDimension.OVERWORLD,
        M3WorldDimension.NETHER,
    };
    private static final Map<MinecraftServer, BlockPos> CAPTURED_POSITIONS = new WeakHashMap<>();
    private static final Map<MinecraftServer, BlockPos> VERIFIED_POSITIONS = new WeakHashMap<>();

    private M3DimensionScopedRecoveryProbe() {}

    static synchronized void reset() {
        CAPTURED_POSITIONS.clear();
        VERIFIED_POSITIONS.clear();
    }

    static void captureOtherDimensionBaseline(MinecraftServer server) {
        if (!Boolean.getBoolean(CAPTURE_PROPERTY)) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || !M3DimensionTravelProbe.isDurableEndActionProfile()) {
            throw new IllegalStateException(
                    "M3 dimension-scoped recovery baseline requires the exact End action server thread");
        }
        BlockPos position = parsePosition(System.getProperty(POSITION_PROPERTY, ""));
        synchronized (CAPTURED_POSITIONS) {
            BlockPos previous = CAPTURED_POSITIONS.putIfAbsent(server, position.toImmutable());
            if (previous != null) {
                if (!previous.equals(position)) {
                    throw new IllegalStateException(
                            "M3 dimension-scoped recovery baseline position changed during one server run");
                }
                return;
            }
        }

        for (String dimension : OTHER_DIMENSIONS) {
            ServerWorld world = M3WorldDimension.resolve(server, dimension);
            if (world == null || world.getServer() != server) {
                throw new IllegalStateException(
                        "M3 dimension-scoped recovery baseline could not resolve " + dimension);
            }
            world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            if (!world.isChunkLoaded(position)) {
                throw new IllegalStateException(
                        "M3 dimension-scoped recovery baseline chunk did not load in " + dimension);
            }
            BlockState state = world.getBlockState(position);
            String block = Registries.BLOCK.getId(state.getBlock()).toString();
            int stateId = Block.STATE_IDS.getRawId(state);
            System.out.printf(
                    "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_BASELINE dimension=%s position=%d,%d,%d "
                            + "block=%s state_id=%d cell_setter_called=false%n",
                    dimension,
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    block,
                    stateId);
        }
    }

    static void verifyOtherDimensionsAfterRecovery(
            MinecraftServer server, M3WorldCommitPersistentState.Snapshot snapshot) {
        String configured = System.getProperty(EXPECTATIONS_PROPERTY);
        if (configured == null) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || snapshot == null
                || snapshot.revision() != 1
                || !M3WorldDimension.END.equals(snapshot.dimension())) {
            throw new IllegalStateException(
                    "M3 dimension-scoped recovery readback requires the first durable End receipt on the server thread");
        }
        BlockPos position = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
        Map<String, ExpectedCell> expectations = parseExpectations(configured);
        synchronized (VERIFIED_POSITIONS) {
            BlockPos previous = VERIFIED_POSITIONS.putIfAbsent(server, position.toImmutable());
            if (previous != null) {
                throw new IllegalStateException("M3 dimension-scoped recovery cells were verified more than once");
            }
        }

        for (String dimension : OTHER_DIMENSIONS) {
            ExpectedCell expected = expectations.get(dimension);
            ServerWorld world = M3WorldDimension.resolve(server, dimension);
            if (world == null || world.getServer() != server) {
                throw new IllegalStateException(
                        "M3 dimension-scoped recovery could not resolve " + dimension);
            }
            world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            if (!world.isChunkLoaded(position)) {
                throw new IllegalStateException(
                        "M3 dimension-scoped recovery chunk did not load in " + dimension);
            }
            BlockState state = world.getBlockState(position);
            String block = Registries.BLOCK.getId(state.getBlock()).toString();
            int stateId = Block.STATE_IDS.getRawId(state);
            if (!expected.block().equals(block) || expected.stateId() != stateId) {
                throw new IllegalStateException(
                        "M3 End recovery changed same-position cell in " + dimension
                                + ": expected=" + expected.block() + "/" + expected.stateId()
                                + " actual=" + block + "/" + stateId);
            }
            System.out.printf(
                    "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_RECOVERED dimension=%s position=%d,%d,%d "
                            + "block=%s state_id=%d unchanged=true cell_setter_called=false%n",
                    dimension,
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    block,
                    stateId);
        }
    }

    static Map<String, ExpectedCell> parseExpectations(String encoded) {
        if (encoded == null || encoded.length() > 512) {
            throw new IllegalArgumentException("M3 dimension-scoped recovery expectations are absent or oversized");
        }
        String[] entries = encoded.split(",", -1);
        if (entries.length != OTHER_DIMENSIONS.length) {
            throw new IllegalArgumentException("M3 dimension-scoped recovery requires exactly Overworld and Nether");
        }
        Map<String, ExpectedCell> expectations = new LinkedHashMap<>();
        for (int index = 0; index < OTHER_DIMENSIONS.length; index++) {
            String[] binding = entries[index].split("=", -1);
            if (binding.length != 2 || !OTHER_DIMENSIONS[index].equals(binding[0])) {
                throw new IllegalArgumentException(
                        "M3 dimension-scoped recovery expectations are not in canonical dimension order");
            }
            String[] cell = binding[1].split("\\|", -1);
            if (cell.length != 2) {
                throw new IllegalArgumentException("M3 dimension-scoped recovery cell has an invalid encoding");
            }
            Identifier block = Identifier.tryParse(cell[0]);
            int stateId;
            try {
                stateId = Integer.parseInt(cell[1]);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("M3 dimension-scoped recovery state ID is invalid", error);
            }
            if (block == null
                    || !block.toString().equals(cell[0])
                    || stateId < 0
                    || !Integer.toString(stateId).equals(cell[1])) {
                throw new IllegalArgumentException("M3 dimension-scoped recovery cell is not canonical");
            }
            expectations.put(binding[0], new ExpectedCell(cell[0], stateId));
        }
        return Map.copyOf(expectations);
    }

    private static BlockPos parsePosition(String encoded) {
        String[] components = encoded.split(",", -1);
        if (components.length != 3) {
            throw new IllegalArgumentException("M3 dimension-scoped recovery position must contain x,y,z");
        }
        int[] values = new int[3];
        for (int index = 0; index < components.length; index++) {
            try {
                values[index] = Integer.parseInt(components[index]);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("M3 dimension-scoped recovery position is invalid", error);
            }
            if (!Integer.toString(values[index]).equals(components[index])) {
                throw new IllegalArgumentException("M3 dimension-scoped recovery position is not canonical");
            }
        }
        if (values[0] < -29_999_984 || values[0] > 29_999_984
                || values[1] < -64 || values[1] > 319
                || values[2] < -29_999_984 || values[2] > 29_999_984) {
            throw new IllegalArgumentException("M3 dimension-scoped recovery position is out of bounds");
        }
        return new BlockPos(values[0], values[1], values[2]);
    }

    record ExpectedCell(String block, int stateId) {}
}
