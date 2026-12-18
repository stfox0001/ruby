package rustcore.region;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.entity.vehicle.MinecartCommandBlock;
import rustcore.cells.CellMap;
import rustcore.mixin.region.AreaEffectCloudAccess;
import rustcore.mixin.region.EvokerFangsAccess;
import rustcore.mixin.region.ProjectileAccess;

/** Per-phase ownership map for a level, fixed while the phase runs.
 * Assigns chunks to the nearest player group (or CellMap cell) without mutable border state. */
final class Regions {
    private static final double JOIN = 192;
    private static final double STRIP = 76;

    enum Serial { STRIP, RIDDEN, LINKED, TOUCHED, SPECIAL, PINNED }

    final ServerLevel level;
    final int count;
    final CellMap cells;
    private final double[] x, z;
    private final int[] group, leader;
    private final double[][] half;
    Region[] regions;
    int number = Phase.number;
    rustcore.cells.Presence presence;
    final List<Entity> players = new ArrayList<>(), serial = new ArrayList<>();
    final LongArrayList borders = new LongArrayList();
    final int[] reasons = new int[Serial.values().length];
    private int near, other;

    private Regions(ServerLevel level, double[] x, double[] z, int[] group, int[] leader) {
        this.level = level;
        this.x = x;
        this.z = z;
        this.group = group;
        this.leader = leader;
        cells = null;
        count = leader.length;
        half = new double[x.length][x.length];
        for (int a = 0; a < x.length; a++) for (int b = 0; b < x.length; b++) half[a][b] = 0.5 / Math.hypot(x[a] - x[b], z[a] - z[b]);
    }

    private Regions(ServerLevel level, CellMap cells) {
        this.level = level;
        this.cells = cells;
        count = cells.count;
        x = z = new double[0];
        group = new int[0];
        leader = new int[count];
        for (int i = 0; i < count; i++) leader[i] = i;
        half = new double[0][0];
    }

    static Regions cells(ServerLevel level, CellMap map) {
        return new Regions(level, map);
    }

    /** Builds player-group regions for the level, or returns null if there is nothing to split. */
    static Regions of(ServerLevel level, History history) {
        List<ServerPlayer> players = level.players();
        int n = players.size();
        if (n < 2) return null;
        double[] x = new double[n], z = new double[n];
        int[] group = new int[n];
        for (int i = 0; i < n; i++) {
            x[i] = players.get(i).getX();
            z[i] = players.get(i).getZ();
            group[i] = i;
        }
        for (int a = 0; a < n; a++) {
            for (int b = a + 1; b < n; b++) {
                if (group[a] == group[b]) continue;
                if (Math.hypot(x[a] - x[b], z[a] - z[b]) >= JOIN && !history.joined(pair(players.get(a).getId(), players.get(b).getId()), level.getGameTime())) continue;
                int from = group[b], to = group[a];
                for (int i = 0; i < n; i++) if (group[i] == from) group[i] = to;
            }
        }
        int[] number = new int[n];
        java.util.Arrays.fill(number, -1);
        int count = 0;
        int[] leader = new int[n];
        for (int i = 0; i < n; i++) {
            if (number[group[i]] < 0) {
                number[group[i]] = count;
                leader[count++] = players.get(i).getId();
            }
            group[i] = number[group[i]];
        }
        return count < 2 ? null : new Regions(level, x, z, group, java.util.Arrays.copyOf(leader, count));
    }

    static Regions whole(ServerLevel level) {
        return new Regions(level, new double[1], new double[1], new int[1], new int[1]);
    }

    static long pair(int a, int b) {
        return (long) Math.min(a, b) << 32 | Math.max(a, b);
    }

    long pairOf(int a, int b) {
        return pair(leader[a], leader[b]);
    }

    int leader(int region) {
        return leader[region];
    }

    int owner(int chunkX, int chunkZ) {
        if (cells != null) return cells.owner(chunkX, chunkZ);
        return group[nearest((chunkX << 4) + 8, (chunkZ << 4) + 8)];
    }

    private int nearest(double px, double pz) {
        int best = 0;
        double least = Double.POSITIVE_INFINITY;
        for (int i = 0; i < x.length; i++) {
            double dx = x[i] - px, dz = z[i] - pz, d = dx * dx + dz * dz;
            if (d < least) {
                least = d;
                best = i;
            }
        }
        return best;
    }

    /** Distance to the nearest foreign group boundary; server thread only (updates near/other). */
    private double reach(double px, double pz) {
        near = nearest(px, pz);
        other = near;
        double dx = x[near] - px, dz = z[near] - pz, own = dx * dx + dz * dz, least = Double.POSITIVE_INFINITY;
        for (int i = 0; i < x.length; i++) {
            if (group[i] == group[near]) continue;
            double ex = x[i] - px, ez = z[i] - pz, d = (ex * ex + ez * ez - own) * half[near][i];
            if (d < least) {
                least = d;
                other = i;
            }
        }
        return least;
    }

    /** Partitions entities into players, per-region work lists, and the serial list, preserving order. */
    void divide(List<Entity> all, int phase) {
        List<ServerPlayer> everyone = level.players();
        for (int i = 0; i < everyone.size(); i++) ((Owned) everyone.get(i)).rustcore$own(phase, group[i], true, 0);
        long now = level.getGameTime();
        for (Entity entity : all) {
            if (entity instanceof ServerPlayer) {
                players.add(entity);
                continue;
            }
            double reach;
            int region;
            Serial why;
            try {
                // Vehicles tick their passengers, so the whole tree stays with its root.
                Entity root = entity.getRootVehicle();
                reach = reach(root.getX(), root.getZ());
                region = group[near];
                why = !(reach >= STRIP) ? Serial.STRIP : reason(root, region, now);
                if (why == null && root.isVehicle()) {
                    for (Entity passenger : root.getIndirectPassengers()) if ((why = reason(passenger, region, now)) != null) break;
                }
                if (root != entity) reach -= Math.hypot(root.getX() - entity.getX(), root.getZ() - entity.getZ());
            } catch (Throwable t) {
                // Mod overrides may throw; vanilla guards them in guardEntityTick, so run serially.
                reach = 0;
                region = group[nearest(entity.getX(), entity.getZ())];
                why = Serial.SPECIAL;
            }
            ((Owned) entity).rustcore$own(phase, region, why != null, reach);
            if (why == null) {
                regions[region].work.add(entity);
            } else {
                reasons[why.ordinal()]++;
                serial.add(entity);
                borders.add(why == Serial.STRIP ? pairOf(region, group[other]) : -1);
            }
        }
    }

    /** Partitions a cell wave into cells, next-wave band entities, and serial entities. */
    void divideCells(List<Entity> wave, int phase, double band, List<Entity> next, List<Entity> serialOut) {
        divideCells(wave, phase, band, next, serialOut, level.players());
    }

    /** Variant that marks only the given players (used by free regions to avoid touching other regions' players). */
    void divideCells(List<Entity> wave, int phase, double band, List<Entity> next, List<Entity> serialOut, List<? extends Entity> players) {
        for (Entity player : players) ((Owned) player).rustcore$own(phase, Gate.ANY, true, 0);
        long now = level.getGameTime();
        for (Entity entity : wave) {
            int region;
            double reach;
            Serial why;
            try {
                Entity root = entity.getRootVehicle();
                region = cells.ownerAt(root.getX(), root.getZ());
                reach = cells.reach(root.getX(), root.getZ());
                why = reason(root, region, now);
                if (why == null && root.isVehicle()) {
                    for (Entity passenger : root.getIndirectPassengers()) if ((why = reason(passenger, region, now)) != null) break;
                }
                if (root != entity) reach -= Math.hypot(root.getX() - entity.getX(), root.getZ() - entity.getZ());
            } catch (Throwable t) {
                region = cells.ownerAt(entity.getX(), entity.getZ());
                reach = 0;
                why = Serial.SPECIAL;
            }
            if (why != null) {
                ((Owned) entity).rustcore$own(phase, region, true, 0);
                reasons[why.ordinal()]++;
                serialOut.add(entity);
            } else if (!(reach >= band)) {
                ((Owned) entity).rustcore$own(phase, region, true, 0);
                next.add(entity);
            } else {
                ((Owned) entity).rustcore$own(phase, region, false, reach);
                regions[region].work.add(entity);
            }
        }
    }

    private Serial reason(Entity entity, int region, long now) {
        if (entity instanceof ServerPlayer) return Serial.RIDDEN;
        if (((Owned) entity).rustcore$serialUntil() > now) return Serial.TOUCHED;
        if (entity instanceof MinecartCommandBlock || rustcore.Platform.get().isMultipartEntity(entity) || entity instanceof Raider raider && raider.getCurrentRaid() != null) return Serial.SPECIAL;
        if (entity instanceof Mob mob && (elsewhere(mob.getTarget(), region) || elsewhere(mob.getLeashHolder(), region))) return Serial.LINKED;
        if (entity instanceof TraceableEntity made && elsewhere(madeBy(made), region)) return Serial.LINKED;
        if (entity instanceof OwnableEntity pet && elsewhere(petOwner(pet), region)) return Serial.LINKED;
        return null;
    }

    // Probing a pet must not resolve or invalidate its cached owner ahead of its own tick.
    private static Entity petOwner(OwnableEntity pet) {
        var ref = pet.getOwnerReference();
        if (ref == null) return null;
        var cache = (rustcore.mixin.region.EntityReferenceAccess) (Object) ref;
        var before = cache.rustcore$entity();
        try {
            return pet.getOwner();
        } finally {
            cache.rustcore$entity(before);
        }
    }

    /** getOwner of these fills a cache that vanilla fills only in their own tick, where the owner may have left or died meanwhile: put it back. */
    private static Entity madeBy(TraceableEntity made) {
        if (made instanceof Projectile projectile) {
            Entity was = ((ProjectileAccess) projectile).rustcore$cachedOwner();
            try {
                return made.getOwner();
            } finally {
                ((ProjectileAccess) projectile).rustcore$cachedOwner(was);
            }
        }
        if (made instanceof EvokerFangs fangs) {
            LivingEntity was = ((EvokerFangsAccess) fangs).rustcore$owner();
            try {
                return made.getOwner();
            } finally {
                ((EvokerFangsAccess) fangs).rustcore$owner(was);
            }
        }
        if (made instanceof AreaEffectCloud cloud) {
            LivingEntity was = ((AreaEffectCloudAccess) cloud).rustcore$owner();
            try {
                return made.getOwner();
            } finally {
                ((AreaEffectCloudAccess) cloud).rustcore$owner(was);
            }
        }
        return made.getOwner();
    }

    private boolean elsewhere(Entity other, int region) {
        // In cell waves players tick before the waves and hooked player edits stop other cells.
        if (cells != null && other instanceof ServerPlayer) return other.level() != level;
        return other != null && (other.level() != level || owner(other.getBlockX() >> 4, other.getBlockZ() >> 4) != region);
    }
}
