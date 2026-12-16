package rustcore.cells;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * Counts entities and items, to show that cells neither lose nor double them. Adds and removals are counted as they happen; a census
 * counts what the levels hold now and checks that held = added - removed. With a name it writes the UUIDs, so that the same census after
 * a restart can show what was lost or doubled by saving. Server thread only, outside the entity phase, except the counters.
 */
public final class Census {
    private static final LongAdder ADDED = new LongAdder();
    private static final LongAdder[] REMOVED = new LongAdder[Entity.RemovalReason.values().length];

    static {
        for (int i = 0; i < REMOVED.length; i++) REMOVED[i] = new LongAdder();
    }

    private Census() {}

    public static void added() {
        ADDED.increment();
    }

    public static void removed(Entity.RemovalReason reason) {
        REMOVED[reason.ordinal()].increment();
    }

    private static Path file(String name) {
        return Path.of("cells-census-" + name.replaceAll("[^A-Za-z0-9_-]", "_") + ".txt");
    }

    /** One line per entity that is not a player: UUID, dimension, chunk, type. */
    public static List<String> take(MinecraftServer server, String name, boolean compare) {
        List<String> out = new ArrayList<>();
        long all = 0, players = 0, others = 0, duplicates = 0, itemEntities = 0, groundItems = 0, heldItems = 0;
        Set<java.util.UUID> uuids = new HashSet<>();
        Map<String, Integer> types = new TreeMap<>();
        Map<String, Long> ground = new TreeMap<>(), held = new TreeMap<>(), inventories = new TreeMap<>();
        List<String> lines = new ArrayList<>();
        Map<String, String> now = new HashMap<>();
        Set<String> doubled = new HashSet<>();
        for (ServerLevel level : server.getAllLevels()) {
            String dim = level.dimension().location().toString();
            for (Entity e : loaded(level)) {
                all++;
                if (!uuids.add(e.getUUID())) {
                    duplicates++;
                    doubled.add(e.getUUID().toString());
                }
                if (e instanceof Player player) {
                    players++;
                    for (ItemStack stack : player.getInventory().items) if (!stack.isEmpty()) inventories.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
                    for (ItemStack stack : player.getInventory().armor) if (!stack.isEmpty()) inventories.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
                    for (ItemStack stack : player.getInventory().offhand) if (!stack.isEmpty()) inventories.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
                    continue;
                }
                others++;
                String type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
                types.merge(type, 1, Integer::sum);
                String line = e.getUUID() + " " + dim + " " + (e.getBlockX() >> 4) + " " + (e.getBlockZ() >> 4) + " " + type;
                lines.add(line);
                now.put(e.getUUID().toString(), line);
                if (e instanceof ItemEntity item) {
                    itemEntities++;
                    groundItems += item.getItem().getCount();
                    ground.merge(BuiltInRegistries.ITEM.getKey(item.getItem().getItem()).toString(), (long) item.getItem().getCount(), Long::sum);
                } else if (e instanceof LivingEntity living) {
                    for (ItemStack stack : living.getAllSlots()) {
                        if (stack.isEmpty()) continue;
                        heldItems += stack.getCount();
                        held.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
                    }
                }
            }
        }
        long removed = 0;
        StringBuilder reasons = new StringBuilder();
        for (Entity.RemovalReason r : Entity.RemovalReason.values()) {
            long n = REMOVED[r.ordinal()].sum();
            removed += n;
            if (n > 0) reasons.append(' ').append(r.name().toLowerCase(java.util.Locale.ROOT)).append('=').append(n);
        }
        long added = ADDED.sum();
        out.add("[ruby] census " + name + " loadedEntities=" + all + " players=" + players + " others=" + others + " uniqueUuids=" + uuids.size() + " duplicateUuids=" + duplicates
            + " added=" + added + " removed=" + removed + " addedMinusRemoved=" + (added - removed) + " ledger=" + (added - removed == all ? "ok" : "MISMATCH by " + (all - (added - removed)))
            + " removedBy[" + reasons + " ]");
        out.add("[ruby] census " + name + " itemEntities=" + itemEntities + " groundItems=" + groundItems + " heldItems=" + heldItems + " ground=" + ground + " held=" + held + " playerInventories=" + inventories);
        out.add("[ruby] census " + name + " types=" + types);
        if (!doubled.isEmpty()) out.add("[ruby] census " + name + " doubled UUIDs: " + doubled.stream().limit(20).toList());
        Path file = file(name);
        if (compare) {
            try {
                Map<String, String> before = new HashMap<>();
                for (String line : Files.readAllLines(file)) before.put(line.substring(0, line.indexOf(' ')), line);
                int missing = 0, extra = 0, checked = 0;
                List<String> examples = new ArrayList<>();
                for (Map.Entry<String, String> e : before.entrySet()) {
                    String[] p = e.getValue().split(" ");
                    if (!forced(server, p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3]))) continue;
                    checked++;
                    if (!now.containsKey(e.getKey())) {
                        missing++;
                        if (examples.size() < 10) examples.add("missing " + e.getValue());
                    }
                }
                for (Map.Entry<String, String> e : now.entrySet()) {
                    String[] p = e.getValue().split(" ");
                    if (!forced(server, p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3])) || before.containsKey(e.getKey())) continue;
                    extra++;
                    if (examples.size() < 20) examples.add("extra " + e.getValue());
                }
                out.add("[ruby] census compare " + name + ": in forced chunks before=" + checked + " missing=" + missing + " extra=" + extra + " doubledNow=" + duplicates + " " + examples);
            } catch (IOException | RuntimeException e) {
                out.add("[ruby] census compare " + name + " failed: " + e);
            }
        } else {
            try {
                Files.write(file, lines);
                out.add("[ruby] census " + name + " wrote " + lines.size() + " UUIDs to " + file.toAbsolutePath());
            } catch (IOException e) {
                out.add("[ruby] census " + name + " cannot write " + file + ": " + e);
            }
        }
        return out;
    }

    /** All loaded entities, also those in sections that are not visible now; they were added and not removed. */
    private static List<Entity> loaded(ServerLevel level) {
        List<Entity> found = new ArrayList<>();
        if (!rustcore.region.Hooks.INSTALLED) {
            level.getAllEntities().forEach(found::add);
            return found;
        }
        var sections = ((rustcore.mixin.region.SectionMapAccess) ((rustcore.mixin.region.EntityManagerAccess) ((rustcore.mixin.region.ServerLevelAccess) level).rustcore$manager()).rustcore$sections()).rustcore$map();
        for (var section : sections.values()) section.getEntities().forEach(e -> found.add((Entity) e));
        return found;
    }

    private static boolean forced(MinecraftServer server, String dim, int chunkX, int chunkZ) {
        for (ServerLevel level : server.getAllLevels()) {
            if (!level.dimension().location().toString().equals(dim)) continue;
            LongSet forced = level.getForcedChunks();
            return forced.contains(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ));
        }
        return false;
    }
}
