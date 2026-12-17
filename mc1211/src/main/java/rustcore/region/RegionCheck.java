package rustcore.region;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.region.ChunkCacheAccess;
import rustcore.mixin.region.ChunkMapAccess;
import rustcore.mixin.region.EntityManagerAccess;
import rustcore.mixin.region.LevelAccess;
import rustcore.mixin.region.SectionMapAccess;
import rustcore.mixin.region.ServerLevelAccess;
import rustcore.mixin.region.TickListAccess;

/** Proves before parallel starts that a worker gets the answers of the server thread, and checks on request that all lists of entities agree. */
final class RegionCheck {
    private RegionCheck() {}

    private static void same(Object expected, Object actual, String what) {
        if (expected != actual) throw new IllegalStateException(what + " gave " + actual + " instead of " + expected);
    }

    /**
     * An entity class takes the numbers of its data from one plain map for all when it is first used. For arrows or items that would be on
     * a worker, and two at once could break the map. A stop in there could lock up with a worker that waits for the same class.
     */
    static String loadEntityClasses() {
        Set<EntityType<?>> left = new HashSet<>();
        BuiltInRegistries.ENTITY_TYPE.forEach(left::add);
        try {
            for (Field field : EntityType.class.getFields()) {
                if (field.getType() != EntityType.class || !(field.getGenericType() instanceof ParameterizedType type) || !(type.getActualTypeArguments()[0] instanceof Class<?> entity)) continue;
                Class.forName(entity.getName(), true, entity.getClassLoader());
                left.remove(field.get(null));
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            return "cannot load all entity classes: " + e;
        }
        return left.isEmpty() ? null : "the classes of these entities are not known: " + left;
    }

    static String test(ServerLevel level) {
        BlockPos pos = level.players().isEmpty() ? level.getRespawnData().pos() : level.players().get(0).blockPosition();
        int x = pos.getX() >> 4, z = pos.getZ() >> 4;
        ServerChunkCache source = level.getChunkSource();
        LevelChunk chunk = level.getChunk(x, z);
        ChunkAccess biomes = level.getChunk(x, z, ChunkStatus.BIOMES, false);
        BlockEntity block = chunk.getBlockEntities().isEmpty() ? null : chunk.getBlockEntities().values().iterator().next();
        AABB box = new AABB(pos).inflate(48);
        List<Entity> near = level.getEntities((Entity) null, box, e -> true);
        Thread server = Thread.currentThread();
        String problem = Phase.onWorker(level, () -> {
            same(rustcore.Platform.get().serverSide(), rustcore.Platform.get().effectiveSide(), "the side");
            same(true, level.getServer().isSameThread(), "isSameThread");
            same(chunk, source.getChunk(x, z, ChunkStatus.FULL, true), "getChunk");
            same(chunk, source.getChunkNow(x, z), "getChunkNow");
            same(biomes, source.getChunk(x, z, ChunkStatus.BIOMES, false), "getChunk for biomes");
            if (block != null) same(block, level.getBlockEntity(block.getBlockPos()), "getBlockEntity");
            if (!near.equals(level.getEntities((Entity) null, box, e -> true))) throw new IllegalStateException("another answer from getEntities");
            if (!(level.random instanceof RegionRandom)) throw new IllegalStateException("Level.random is " + level.random);
            level.random.nextInt();
            same(server, ((ChunkCacheAccess) source).rustcore$mainThread(), "the main thread before a stop");
            Phase.hold(Why.TEST);
            same(Thread.currentThread(), ((ChunkCacheAccess) source).rustcore$mainThread(), "the lent main thread");
            same(chunk, source.getChunk(x, z, ChunkStatus.FULL, true), "the original getChunk");
            if (block != null) same(block, level.getBlockEntity(block.getBlockPos()), "the original getBlockEntity");
        });
        if (problem == null && !putBack(level, server)) problem = "the server thread was not put back";
        if (problem == null) Phase.LOG.info("[ruby] regions: the test on a worker is good ({} entities, block entity {})", near.size(), block != null);
        return problem;
    }

    private static boolean putBack(ServerLevel level, Thread server) {
        return ((ChunkCacheAccess) level.getChunkSource()).rustcore$mainThread() == server && ((LevelAccess) level).rustcore$thread() == server;
    }

    static List<String> audit(ServerLevel level) {
        List<String> problems = new ArrayList<>();
        ServerLevelAccess access = (ServerLevelAccess) level;
        Int2ObjectMap<Entity> ticking = ((TickListAccess) access.rustcore$tickList()).rustcore$active();
        Int2ObjectMap<?> tracked = ((ChunkMapAccess) level.getChunkSource().chunkMap).rustcore$tracked();
        Set<Mob> navigating = access.rustcore$navigating();
        Set<Entity> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> uuids = new HashSet<>();
        int visible = 0, shouldTick = 0, shouldTrack = 0, mobs = 0;
        Long2ObjectMap<EntitySection<?>> sections = ((SectionMapAccess) ((EntityManagerAccess) access.rustcore$manager()).rustcore$sections()).rustcore$map();
        for (Long2ObjectMap.Entry<EntitySection<?>> entry : sections.long2ObjectEntrySet()) {
            for (Object o : entry.getValue().getEntities().toList()) {
                Entity e = (Entity) o;
                if (!seen.add(e)) problems.add("in two sections or twice in one: " + e);
                else if (!uuids.add(e.getUUID())) problems.add("UUID twice: " + e.getUUID() + " " + e);
                if (e.isRemoved()) problems.add("removed but still in a section: " + e);
                if (SectionPos.asLong(e.blockPosition()) != entry.getLongKey()) problems.add("in the wrong section " + SectionPos.of(entry.getLongKey()) + ": " + e);
                Visibility status = e.isAlwaysTicking() ? Visibility.TICKING : entry.getValue().getStatus();
                if (status.isTicking()) shouldTick++;
                if (status.isTicking() != (ticking.get(e.getId()) == e)) problems.add("tick list and section " + status + " disagree: " + e);
                if (!status.isAccessible()) {
                    if (level.getEntity(e.getId()) == e) problems.add("known by id but in a hidden section: " + e);
                    continue;
                }
                visible++;
                if (level.getEntity(e.getId()) != e || level.getEntity(e.getUUID()) != e) problems.add("not found by id or UUID: " + e);
                if (e instanceof Mob mob) {
                    mobs++;
                    if (!navigating.contains(mob)) problems.add("not in the list of mobs: " + e);
                }
                if (!rustcore.Platform.get().isPartEntity(e) && e.getType().clientTrackingRange() != 0) {
                    shouldTrack++;
                    if (!tracked.containsKey(e.getId())) problems.add("not tracked for players: " + e);
                }
            }
        }
        int known = 0;
        for (Entity e : level.getAllEntities()) {
            known++;
            if (!seen.contains(e)) problems.add("in no section: " + e);
        }
        if (known != visible) problems.add(known + " entities are known by id, " + visible + " are in visible sections");
        if (ticking.size() != shouldTick) problems.add(ticking.size() + " entities in the tick list instead of " + shouldTick);
        if (tracked.size() != shouldTrack) problems.add(tracked.size() + " tracked entities instead of " + shouldTrack);
        if (navigating.size() != mobs) problems.add(navigating.size() + " in the list of mobs instead of " + mobs);
        if (!putBack(level, Phase.server)) problems.add("the server thread was not put back");
        return problems;
    }
}
