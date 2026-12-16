package rustcore;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.SortedArraySet;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.free.Land;
import rustcore.free.Pins;

/**
 * Pinned areas: the boxes of config/ruby/pinned-areas and the force-loaded chunks, as boxes of sections (4 x 4
 * chunks) for one level. The free regions keep each group of them in one region; the cells (rustcore.cells) can be told to leave them
 * alone. Server thread only. The file is read again when it changes, looked at once per second at most.
 */
public final class Pinned {
    private static final Logger LOG = LoggerFactory.getLogger("ruby");
    /** -Druby.pins=off: no pinning at all, not even of forced chunks. */
    public static final boolean OFF = "off".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.pins"), "on").trim());
    /**
     * -Druby.pins.cells=off: the cells leave pinned areas alone, as "cells off" in the file; =on: the cells run there. Null when
     * not given: then the file decides, and without a "cells" line the loader (off on Fabric, on on Forge, see cellsOff).
     */
    private static final Boolean CELLS_OFF_PROPERTY = property();

    private static Boolean property() {
        String v = System.getProperty(rustcore.RubyProperties.key("ruby.pins.cells"));
        Boolean b = onOff(v);
        if (v != null && b == null) LOG.warn("[pins] -Druby.pins.cells={} not understood (on or off); the file or the loader decides", v);
        return b;
    }
    public static final Path FILE = RubyPaths.config(Path.of("")).resolve("pinned-areas");
    /** The most sections one box may cover (a box of about 4000 x 4000 blocks). */
    static final long MAX_BOX_SECTIONS = 4096;

    /** Which tickets pin their chunk. */
    public enum Tickets {
        /** None. */
        OFF,
        /** /forceload and the loader's forcing API (Forge: ForgeChunkManager), see Platform.forcingTicket. The default. */
        FORCED,
        /** Also any ticket of a mod whose type never times out. */
        ALL
    }

    /** One line of the file: a dimension (or * for all) and a box in blocks, inclusive. */
    record Box(String dimension, int x1, int z1, int x2, int z2) {}

    /** cellsOff: true for "cells off", false for "cells on", null when the file has no "cells" line. */
    record Config(List<Box> boxes, Boolean cellsOff, Tickets tickets) {}

    private static final Config EMPTY = new Config(List.of(), null, Tickets.FORCED);
    private static Config config = EMPTY;
    private static long checkedAt = Long.MIN_VALUE;
    private static long fileTime = Long.MIN_VALUE;

    private Pinned() {}

    /** The file as last read; read again when it changed, at most once per second. */
    static Config config() {
        long now = System.currentTimeMillis();
        if (checkedAt != Long.MIN_VALUE && now - checkedAt < 1000) return config;
        checkedAt = now;
        long t;
        try {
            t = Files.exists(FILE) ? Files.getLastModifiedTime(FILE).toMillis() : Long.MIN_VALUE;
        } catch (IOException e) {
            t = Long.MIN_VALUE;
        }
        if (t == fileTime) return config;
        fileTime = t;
        if (t == Long.MIN_VALUE) {
            if (config != EMPTY) LOG.info("[pins] {} is gone: no pinned boxes", FILE);
            config = EMPTY;
            return config;
        }
        try {
            config = parse(Files.readAllLines(FILE, StandardCharsets.UTF_8));
            LOG.info("[pins] read {}: {} boxes, cells {} inside, tickets {}", FILE, config.boxes.size(), config.cellsOff == null ? "default (" + (loaderCellsOff() ? "off" : "on") + ")" : config.cellsOff ? "off" : "on",
                config.tickets.name().toLowerCase(Locale.ROOT));
        } catch (IOException e) {
            LOG.warn("[pins] cannot read {}: {}", FILE, e.toString());
        }
        return config;
    }

    static Config parse(List<String> lines) {
        List<Box> boxes = new ArrayList<>();
        Boolean cellsOff = null;
        Tickets tickets = Tickets.FORCED;
        int n = 0;
        for (String raw : lines) {
            n++;
            int hash = raw.indexOf('#');
            String line = (hash >= 0 ? raw.substring(0, hash) : raw).trim();
            if (line.isEmpty()) continue;
            String[] w = line.split("\\s+");
            try {
                String head = w[0].toLowerCase(Locale.ROOT);
                if (head.equals("cells") && w.length == 2 && onOff(w[1]) != null) {
                    cellsOff = onOff(w[1]);
                    continue;
                }
                if (head.equals("tickets") && w.length == 2) {
                    tickets = Tickets.valueOf(w[1].toUpperCase(Locale.ROOT));
                    continue;
                }
                String dim = w[0].equals("*") || w[0].contains(":") ? w[0] : "minecraft:" + w[0];
                String kind = w.length > 1 ? w[1].toLowerCase(Locale.ROOT) : "";
                int[] v = new int[w.length - 2];
                for (int i = 0; i < v.length; i++) v[i] = Integer.parseInt(w[i + 2]);
                Box b;
                if ((kind.equals("chunk") || kind.equals("chunks")) && v.length == 2) {
                    b = new Box(dim, v[0] << 4, v[1] << 4, (v[0] << 4) + 15, (v[1] << 4) + 15);
                } else if ((kind.equals("chunk") || kind.equals("chunks")) && v.length == 4) {
                    b = new Box(dim, Math.min(v[0], v[2]) << 4, Math.min(v[1], v[3]) << 4, (Math.max(v[0], v[2]) << 4) + 15, (Math.max(v[1], v[3]) << 4) + 15);
                } else if ((kind.equals("block") || kind.equals("blocks")) && v.length == 4) {
                    b = new Box(dim, Math.min(v[0], v[2]), Math.min(v[1], v[3]), Math.max(v[0], v[2]), Math.max(v[1], v[3]));
                } else if ((kind.equals("block") || kind.equals("blocks")) && v.length == 6) {
                    // x y z x y z: the height does not matter, regions are columns.
                    b = new Box(dim, Math.min(v[0], v[3]), Math.min(v[2], v[5]), Math.max(v[0], v[3]), Math.max(v[2], v[5]));
                } else {
                    LOG.warn("[pins] {} line {}: not understood: {}", FILE, n, raw);
                    continue;
                }
                long sections = (long) ((b.x2 >> 6) - (b.x1 >> 6) + 1) * ((b.z2 >> 6) - (b.z1 >> 6) + 1);
                if (sections > MAX_BOX_SECTIONS) {
                    LOG.warn("[pins] {} line {}: box of {} sections is too big (at most {}), left out", FILE, n, sections, MAX_BOX_SECTIONS);
                    continue;
                }
                boxes.add(b);
            } catch (RuntimeException e) {
                LOG.warn("[pins] {} line {}: not understood: {} ({})", FILE, n, raw, e.toString());
            }
        }
        return new Config(List.copyOf(boxes), cellsOff, tickets);
    }

    /** "off" gives true, "on" false, anything else (or null) null. */
    static Boolean onOff(String v) {
        if (v == null) return null;
        v = v.trim();
        if (v.equalsIgnoreCase("off")) return Boolean.TRUE;
        if (v.equalsIgnoreCase("on")) return Boolean.FALSE;
        return null;
    }

    /**
     * Whether the cells leave pinned areas alone: the property if given, else the "cells" line of the file, else the loader. On
     * Fabric the default is off: Fabric must keep vanilla order exactly, and machine areas (redstone, farms) depend on that order.
     * On Forge the bar is the same play as pure Forge, so the cells may run there.
     */
    public static boolean cellsOff() {
        if (OFF) return false;
        if (CELLS_OFF_PROPERTY != null) return CELLS_OFF_PROPERTY;
        Boolean file = config().cellsOff;
        if (file != null) return file;
        return loaderCellsOff();
    }

    private static boolean loaderCellsOff() {
        return "fabric".equals(Platform.get().name());
    }

    /**
     * The pinned boxes of this level in sections (Pins.box), from the file and from the chunks that tickets force. tickets is the
     * level's DistanceManager.tickets; null when not known.
     */
    public static List<int[]> sectionBoxes(ServerLevel level, Long2ObjectMap<SortedArraySet<Ticket<?>>> tickets) {
        if (OFF) return List.of();
        Config c = config();
        List<int[]> out = new ArrayList<>();
        String dim = level.dimension().location().toString();
        for (Box b : c.boxes) {
            if (b.dimension.equals("*") || b.dimension.equals(dim)) out.add(Pins.box(b.x1 >> 6, b.z1 >> 6, b.x2 >> 6, b.z2 >> 6));
        }
        if (tickets != null && c.tickets != Tickets.OFF) {
            LongOpenHashSet sections = new LongOpenHashSet();
            for (Long2ObjectMap.Entry<SortedArraySet<Ticket<?>>> e : tickets.long2ObjectEntrySet()) {
                if (e.getValue() == null) continue;
                for (Ticket<?> t : e.getValue()) {
                    if (forcing(t.getType(), c.tickets)) {
                        long chunk = e.getLongKey();
                        int cx = ChunkPos.getX(chunk), cz = ChunkPos.getZ(chunk);
                        if (sections.add(Land.key(cx >> 2, cz >> 2))) out.add(Pins.box(cx >> 2, cz >> 2, cx >> 2, cz >> 2));
                        break;
                    }
                }
            }
        }
        return out;
    }

    private static boolean forcing(TicketType<?> type, Tickets which) {
        if (Platform.get().forcingTicket(type)) return true;
        if (which != Tickets.ALL || type.timeout() != 0) return false;
        return type != TicketType.START && type != TicketType.DRAGON && type != TicketType.PLAYER; // 1.21: no LIGHT ticket any more
    }

    // For the cells: which sections of a level are pinned, made again once per second.

    private record Seen(long tick, LongOpenHashSet sections) {}

    private static final Map<ServerLevel, Seen> SEEN = new java.util.WeakHashMap<>();

    /** Sections of this level inside a pinned box; refreshed once per second (game time). */
    public static LongOpenHashSet sections(ServerLevel level, Long2ObjectMap<SortedArraySet<Ticket<?>>> tickets) {
        long now = level.getGameTime();
        Seen s = SEEN.get(level);
        if (s != null && now >= s.tick && now - s.tick < 20) return s.sections;
        LongOpenHashSet set = new LongOpenHashSet();
        for (int[] b : sectionBoxes(level, tickets)) {
            for (int x = b[0]; x <= b[2]; x++) for (int z = b[1]; z <= b[3]; z++) set.add(Land.key(x, z));
        }
        SEEN.put(level, new Seen(now, set));
        return set;
    }
}
