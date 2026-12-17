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

/**
 * Who owns what in one level, made anew for each phase and fixed while it runs. A chunk belongs to the player group nearest to
 * its middle, loaded or not. That is calculated and not stored: it is cheap, needs no border and cannot change under a reader.
 */
final class Regions {
    /** Players closer than this are one group. */
    private static final double JOIN = 192;
    /** Entities this close to another region are ticked by the server thread: 64 blocks, and half a chunk across. */
    private static final double STRIP = 76;

    /** Why an entity stays with the server thread. */
    enum Serial { STRIP, RIDDEN, LINKED, TOUCHED, SPECIAL, PINNED }

    final ServerLevel level;
    final int count;
    /** Not null when the regions are cells: rectangles of chunks inside one region, see rustcore.cells. */
    final CellMap cells;
    private final double[] x, z;
    private final int[] group, leader;
    /** 1 / (2 * distance) between two players of different groups. */
    private final double[][] half;
    Region[] regions;
    /** The phase number the entities of these regions are marked with; FreeCells gives each wave a number of its own. */
    int number = Phase.number;
    /** Free regions: the presence of this wave (rustcore.cells.Presence); null in the barrier prototype, which uses one for the level. */
    rustcore.cells.Presence presence;
    final List<Entity> players = new ArrayList<>(), serial = new ArrayList<>();
    /** For each serial entity the two groups whose border it is at, or -1. */
    final LongArrayList borders = new LongArrayList();
    final int[] reasons = new int[Serial.values().length];
    // Of the last position that was looked up.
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

    /** The cells of one wave. */
    static Regions cells(ServerLevel level, CellMap map) {
        return new Regions(level, map);
    }

    /** Null when there is nothing to divide. */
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
                // Also one group when a distance is not a number.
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

    /** One region which owns everything, for the test before the first start. */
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

    /** How far it is to the land of another group, or less. Server thread only: also remembers both players. */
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

    /** Gives every entity to the players, a region or the serial list, and keeps the order inside each. */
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
                // The vehicle ticks its passengers, so a whole tree is one unit and stands where its root stands.
                Entity root = entity.getRootVehicle();
                reach = reach(root.getX(), root.getZ());
                region = group[near];
                why = !(reach >= STRIP) ? Serial.STRIP : reason(root, region, now);
                if (why == null && root.isVehicle()) {
                    for (Entity passenger : root.getIndirectPassengers()) if ((why = reason(passenger, region, now)) != null) break;
                }
                // A passenger may sit a little away from its root.
                if (root != entity) reach -= Math.hypot(root.getX() - entity.getX(), root.getZ() - entity.getZ());
            } catch (Throwable t) {
                // A mod may override these, and vanilla calls them only inside guardEntityTick: the original consumer ticks this one, with its guard.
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

    /**
     * Cells: gives the entities of one wave to the cells, in their order. An entity closer than band to a cut goes to next, one with another
     * reason to stay on the region's own thread goes to serial. Players belong to no cell: whoever changes one stops the others.
     */
    void divideCells(List<Entity> wave, int phase, double band, List<Entity> next, List<Entity> serialOut) {
        divideCells(wave, phase, band, next, serialOut, level.players());
    }

    /** The same, marking only the given players (free regions: those of the own region; the others belong to other threads). */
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
                // As in divide: ticked in order by the original consumer and its guard.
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
        // A command may do anything, also run the tasks of the server.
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
        // Cells: players are ticked before the waves, so they do not move while cells run, and every hooked change of one stops the other cells.
        if (cells != null && other instanceof ServerPlayer) return other.level() != level;
        return other != null && (other.level() != level || owner(other.getBlockX() >> 4, other.getBlockZ() >> 4) != region);
    }
}
