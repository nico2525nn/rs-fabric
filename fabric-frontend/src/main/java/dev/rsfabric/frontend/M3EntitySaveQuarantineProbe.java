package dev.rsfabric.frontend;

import net.minecraft.entity.EntityType;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.world.Heightmap;

import java.util.List;
import java.util.UUID;

/** Test-only loaded entity used to prove shutdown cannot persist a rejected tick's entity state. */
public final class M3EntitySaveQuarantineProbe {
    private static final String PROPERTY = "rsfabric.m3.entitySaveQuarantineProbe";
    private static final String BASELINE_NAME = "RS_FABRIC_M3_ENTITY_BASELINE";
    private static final String UNCOMMITTED_NAME_PREFIX = "RS_FABRIC_M3_ENTITY_UNCOMMITTED_";
    private static final double SEARCH_RADIUS = 256.0;

    private static MinecraftServer boundServer;
    private static ArmorStandEntity boundEntity;
    private static BlockPos targetPosition;

    private M3EntitySaveQuarantineProbe() {}

    public static void prepareBaseline(ServerWorld world, BlockPos target) {
        if (!enabled()) {
            return;
        }
        List<ArmorStandEntity> existing = findProbeEntities(world, target);
        if (!existing.isEmpty()) {
            throw new IllegalStateException("M3 entity quarantine fixture refuses to reuse a prior marker entity");
        }
        int chunkOriginX = target.getX() & ~15;
        int chunkOriginZ = target.getZ() & ~15;
        int entityX = chunkOriginX + ((target.getX() + 8) & 15);
        int entityZ = chunkOriginZ + ((target.getZ() + 8) & 15);
        int entityY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, entityX, entityZ);
        ArmorStandEntity marker = EntityType.ARMOR_STAND.create(world);
        if (marker == null) {
            throw new IllegalStateException("M3 entity quarantine fixture could not create its marker entity");
        }
        marker.refreshPositionAndAngles(entityX + 0.5, entityY, entityZ + 0.5, 0.0F, 0.0F);
        marker.setNoGravity(true);
        marker.setInvulnerable(true);
        marker.setCustomName(Text.literal(BASELINE_NAME));
        if (!world.spawnEntity(marker)) {
            throw new IllegalStateException("M3 entity quarantine fixture could not add its marker entity");
        }
        boundServer = world.getServer();
        boundEntity = marker;
        targetPosition = target.toImmutable();
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_QUARANTINE_BASELINE_SPAWNED entity_uuid=%s target_position=%d,%d,%d "
                        + "chunk=%d,%d custom_name=%s%n",
                marker.getUuid(),
                target.getX(),
                target.getY(),
                target.getZ(),
                marker.getChunkPos().x,
                marker.getChunkPos().z,
                BASELINE_NAME);
    }

    public static void bindBaseline(ServerWorld world, BlockPos target) {
        if (!enabled()) {
            return;
        }
        ArmorStandEntity marker = requireUniqueBaseline(world, target);
        boundServer = world.getServer();
        boundEntity = marker;
        targetPosition = target.toImmutable();
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_QUARANTINE_BASELINE_LOADED entity_uuid=%s target_position=%d,%d,%d "
                        + "chunk=%d,%d custom_name=%s%n",
                marker.getUuid(),
                target.getX(),
                target.getY(),
                target.getZ(),
                marker.getChunkPos().x,
                marker.getChunkPos().z,
                BASELINE_NAME);
    }

    public static void verifyBaselineAfterRestart(ServerWorld world, BlockPos target) {
        if (!enabled()) {
            return;
        }
        ArmorStandEntity marker = requireUniqueBaseline(world, target);
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_QUARANTINE_RELOAD_VERIFIED entity_uuid=%s target_position=%d,%d,%d "
                        + "chunk=%d,%d custom_name=%s restored=true%n",
                marker.getUuid(),
                target.getX(),
                target.getY(),
                target.getZ(),
                marker.getChunkPos().x,
                marker.getChunkPos().z,
                BASELINE_NAME);
    }

    /** Mutates the loaded marker during the exact failing transaction before quarantine is armed. */
    public static void mutateBeforeWorldWriteFailure(MinecraftServer server, long sequence) {
        if (!enabled()) {
            return;
        }
        if (server == null
                || server != boundServer
                || sequence <= 0
                || boundEntity == null
                || boundEntity.isRemoved()
                || boundEntity.getWorld() != server.getOverworld()
                || targetPosition == null
                || !BASELINE_NAME.equals(customName(boundEntity))) {
            throw new IllegalStateException("M3 entity quarantine fixture lost its exact loaded baseline entity");
        }
        String failedName = UNCOMMITTED_NAME_PREFIX + sequence;
        UUID entityId = boundEntity.getUuid();
        boundEntity.setCustomName(Text.literal(failedName));
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_QUARANTINE_UNCOMMITTED_MUTATION sequence=%d entity_uuid=%s "
                        + "target_position=%d,%d,%d before=%s after=%s%n",
                sequence,
                entityId,
                targetPosition.getX(),
                targetPosition.getY(),
                targetPosition.getZ(),
                BASELINE_NAME,
                failedName);
    }

    private static ArmorStandEntity requireUniqueBaseline(ServerWorld world, BlockPos target) {
        List<ArmorStandEntity> markers = findProbeEntities(world, target);
        if (markers.size() != 1 || !BASELINE_NAME.equals(customName(markers.get(0)))) {
            throw new IllegalStateException(
                    "M3 entity quarantine fixture did not reload exactly one baseline marker entity");
        }
        return markers.get(0);
    }

    private static List<ArmorStandEntity> findProbeEntities(ServerWorld world, BlockPos target) {
        Box searchArea = new Box(target).expand(SEARCH_RADIUS);
        return world.getEntitiesByType(
                TypeFilter.instanceOf(ArmorStandEntity.class),
                searchArea,
                entity -> {
                    String name = customName(entity);
                    return BASELINE_NAME.equals(name) || (name != null && name.startsWith(UNCOMMITTED_NAME_PREFIX));
                });
    }

    private static String customName(ArmorStandEntity entity) {
        return entity.getCustomName() == null ? null : entity.getCustomName().getString();
    }

    private static boolean enabled() {
        return Boolean.getBoolean(PROPERTY);
    }
}
