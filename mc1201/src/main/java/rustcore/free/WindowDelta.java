package rustcore.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.entity.Entity;

/** Exact ordered snapshot reuse for the server-thread preparation; -Druby.free.windowDelta=off restores full rebuilding. */
final class WindowDelta {
    static final boolean ON = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.windowDelta", false));

    private WindowDelta() {}

    /** The next value in original encounter order: identical entries do not need another write. */
    static <T> void write(List<T> list, int at, T value) {
        if (at == list.size()) list.add(value);
        else if (list.get(at) != value) list.set(at, value);
    }

    /** An authoritative pass may have become shorter. Drop just its old suffix. */
    static void end(List<?> list, int size) {
        if (size < list.size()) list.subList(size, list.size()).clear();
    }

    /** Server-thread-only memo of the immutable section-to-region map. Positions are always reread. */
    static final class Owners {
        private static final int SIZE = 128;
        private final long[] keys = new long[SIZE];
        private final RegionData[] values = new RegionData[SIZE];
        private Long2ObjectOpenHashMap<RegionData> map;
        private RegionData none;

        void begin(FreeLevel level) {
            Long2ObjectOpenHashMap<RegionData> now = level.owners();
            if (map == now) return;
            map = now;
            none = level.VOID;
            Arrays.fill(values, null);
        }

        RegionData at(Entity entity) {
            long section = FreeLevel.sectionOf(entity);
            int slot = (((int) section ^ Integer.rotateLeft((int) (section >>> 32), 13)) * 0x9e3779b9) >>> 25;
            RegionData value = values[slot];
            if (value != null && keys[slot] == section) return value;
            value = map.get(section);
            if (value == null) value = none;
            keys[slot] = section;
            values[slot] = value;
            return value;
        }
    }
}
