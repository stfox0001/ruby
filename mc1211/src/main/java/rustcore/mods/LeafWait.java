package rustcore.mods;

import com.mojang.logging.LogUtils;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * Tree Harvester decays leaves next to a block that became air, a few per tick, from one list per level. An explorer is often gone when
 * the turn of a leaf comes, and the mod then loads its chunk again while the whole server waits. Here leaves whose land is not loaded
 * wait aside and go back to the mod's list when it is loaded again. Server thread only. -Druby.mods.leafWait=false turns it off.
 */
public final class LeafWait {
    private static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.mods.leafWait")));
    private static final int MOST = 200_000;
    public static final AtomicLong waited = new AtomicLong(), back = new AtomicLong();
    private static final Map<ServerLevel, Map<Long, Set<BlockPos>>> WAITING = new WeakHashMap<>();
    private static Map<?, ?> lists;
    private static boolean failed, full;

    public static void tick(ServerLevel level) {
        if (!ON || failed || rustcore.free.Lockstep.on()) return;
        try {
            update(level);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            failed = true;
            LogUtils.getLogger().warn("[ruby] Tree Harvester leaf queue unavailable, leaving it unchanged ({})", e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private static void update(ServerLevel level) throws ReflectiveOperationException {
        if (lists == null) {
            lists = (Map<?, ?>) Class.forName("com.natamus.treeharvester_common_forge.data.Variables", true, LeafWait.class.getClassLoader())
                .getField("processTickLeaves").get(null);
        }
        if (!(lists.get(level) instanceof List<?> raw)) return;
        List<BlockPos> list = (List<BlockPos>) raw;
        // The mod never lets go of a level; a stopped server's leaves are dropped here.
        if (!WAITING.containsKey(level)) WAITING.keySet().removeIf(l -> l.getServer() != level.getServer());
        Map<Long, Set<BlockPos>> waiting = WAITING.computeIfAbsent(level, l -> new LinkedHashMap<>());
        if (!list.isEmpty()) {
            Map<Long, Boolean> seen = new java.util.HashMap<>();
            Set<BlockPos> far = new HashSet<>();
            int look = level.getGameTime() % 20 == 0 ? Integer.MAX_VALUE : 256; // the mod takes the first ones of the list
            for (BlockPos pos : list) {
                if (look-- <= 0 || full) break;
                long chunk = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
                if (seen.computeIfAbsent(chunk, c -> loaded(level, c))) continue;
                far.add(pos);
                waiting.computeIfAbsent(chunk, c -> new LinkedHashSet<>()).add(pos);
            }
            if (!far.isEmpty()) {
                list.removeAll(far);
                waited.addAndGet(far.size());
            }
        }
        if (waiting.isEmpty() || level.getGameTime() % 20 != 0) return;
        Set<BlockPos> there = new HashSet<>(list);
        List<BlockPos> again = new java.util.ArrayList<>();
        int left = 0;
        for (Iterator<Map.Entry<Long, Set<BlockPos>>> it = waiting.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Set<BlockPos>> e = it.next();
            if (loaded(level, e.getKey())) {
                for (BlockPos pos : e.getValue()) if (!there.contains(pos)) again.add(pos);
                back.addAndGet(e.getValue().size());
                it.remove();
            } else left += e.getValue().size();
        }
        if (!again.isEmpty()) list.addAll(again);
        full = left > MOST; // then the mod handles the rest itself, as without Ruby
    }

    /** The chunk and its neighbours: a leaf that goes tells the blocks next to it. */
    private static boolean loaded(ServerLevel level, long chunk) {
        int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                if (level.getChunkSource().getChunkNow(x + dx, z + dz) == null) return false;
        return true;
    }

    private LeafWait() {}
}
