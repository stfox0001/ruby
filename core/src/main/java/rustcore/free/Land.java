package rustcore.free;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Plan section 5, for one level: which region owns each section (4x4 chunks). Only the Server thread changes land, and only while it
 * holds every region involved, parked at the end of its tick. Any thread may read the owner and send tasks.
 *
 * <ul>
 * <li>A new section joins a region within {@link #JOIN} sections (fewer than 2 empty sections between), merges all such regions, or
 * starts a new region.
 * <li>A region splits where 3 or more empty sections lie between its parts. The model splits at once; the game will do it at most
 * once per second.
 * <li>Positions without land belong to VOID, which never ticks and keeps their tasks; saved sections keep their scheduled ticks as
 * delays.
 * <li>Pinned areas ({@link Pins}): the land of one pin group always belongs to one region, however far apart its
 * loaded sections are; a new section of a group joins the regions of the group's other land, and no split cuts a group.
 * </ul>
 */
public final class Land {
    /** Sections at most this far apart (Chebyshev, in sections) join one region. */
    public static final int JOIN = 2;
    /** Parts further apart than this split. Between JOIN and KEEP nothing changes, so a region at the border does not flicker. */
    public static final int KEEP = 3;

    private final Gate gate;
    private final Clock clocks;
    private final ConcurrentHashMap<Long, Region> map = new ConcurrentHashMap<>();
    public final Region VOID;
    private final Set<Region> live = new LinkedHashSet<>();
    private final Map<Long, Part.Saved> saved = new HashMap<>();
    private int nextId = 1;
    /** Server work while it waits for regions to park (chunk steps). */
    private final Runnable serve;
    private boolean folded;
    private Region foldRegion;
    private Pins pins = Pins.NONE;
    public long merges, splits, folds, unfolds, created, ended;
    /**
     * Lockstep (vanilla order): all land of the level belongs to one region, however far apart. The original level tick is one walk over
     * one entity list, one block event queue and one ticker list, drawing one level random and one sub-tick counter in that order; two
     * regions of one level running at the same time interleave those draws differently (a far machine changes the TNT kick of a duper
     * near spawn). One region walks its lists in the original order. Set before the level has land; then a new section joins the
     * level's region (if any) and no region splits. Frozen regions (ISOLATE) are left out as elsewhere.
     */
    public volatile boolean single;

    /** Told when the Server thread starts and stops holding regions for a land change; for audits and tests. */
    public interface Watch {
        void held(Collection<Region> regions, boolean start);
    }

    public volatile Watch watch = (rs, start) -> {};

    /**
     * Told about every move of land, while the Server thread holds all regions involved, so that the game's data can follow: all of it
     * at a merge, by section at a split, from VOID when a section gets land and back to VOID when it loses it. Clocks: the data moves
     * from the first region's clock to the second's, as the parts do.
     */
    public interface Moves {
        default void created(Region r) {}

        /** All sections of the victim belong to the survivor now. */
        default void merged(Region survivor, Region victim) {}

        /** These sections went from one region to a new one with a copy of its clock. */
        default void split(Region from, Region to, Set<Long> sections) {}

        /** The section has land in this region now; what VOID kept for it moves there. */
        default void added(long section, Region to) {}

        /** The section has no land any more; what its region kept for it moves to VOID. */
        default void removed(long section, Region from) {}

        /** The region has no land any more and is gone. */
        default void ended(Region r) {}
    }

    public Moves moves = new Moves() {};
    private final List<Region> watched = new ArrayList<>();

    public Land(Gate gate, Clock clocks, Runnable serve) {
        this.gate = gate;
        this.clocks = clocks;
        this.serve = serve;
        VOID = new Region(0, true, clocks.fresh());
        gate.register(VOID);
    }

    /**
     * A section key. The upper half is mixed with the lower one, because Long.hashCode folds the halves together: plain (x, z) keys
     * of nearby sections fall into a few buckets of a HashMap. Still one key per section, and sx and sz come back exactly.
     */
    public static long key(int sx, int sz) {
        return ((long) (sx ^ (sz * 0x9E3779B9)) << 32) | (sz & 0xffffffffL);
    }

    public static int sx(long key) {
        return (int) (key >> 32) ^ (sz(key) * 0x9E3779B9);
    }

    public static int sz(long key) {
        return (int) key;
    }

    public static int distance(long a, long b) {
        return Math.max(Math.abs(sx(a) - sx(b)), Math.abs(sz(a) - sz(b)));
    }

    /** Any thread. */
    public Region owner(long section) {
        Region r = map.get(section);
        return r == null ? VOID : r;
    }

    /** Any thread: the task reaches whoever owns the section when it arrives, never a region that was merged away. */
    public void send(Region.Task t) {
        while (!owner(t.section()).offer(t, this)) Thread.onSpinWait();
    }

    /** Server thread. A copy. */
    public List<Region> regions() {
        return new ArrayList<>(live);
    }

    public boolean folded() {
        return folded;
    }

    /** The sections of the folded world, empty when not folded. */
    public java.util.Set<Long> foldedSections() {
        return foldRegion == null ? java.util.Set.of() : new HashSet<>(foldRegion.parts.keySet());
    }

    public boolean hasLand(long section) {
        return map.containsKey(section);
    }

    public Pins pins() {
        return pins;
    }

    /**
     * The regions a new section would join (and merge): those within JOIN, and those holding land of the section's pin group; the
     * folded world when folded. Any thread may ask, but only the Server thread's answer is stable.
     */
    public Set<Region> joining(long s) {
        Set<Region> near = new LinkedHashSet<>();
        if (folded) {
            near.add(foldRegion);
            return near;
        }
        if (single) {
            for (Region r : live) if (!r.frozen()) near.add(r);
            return near;
        }
        for (int dx = -JOIN; dx <= JOIN; dx++) {
            for (int dz = -JOIN; dz <= JOIN; dz++) {
                Region r = map.get(key(sx(s) + dx, sz(s) + dz));
                // ISOLATE: a frozen region keeps its land as it is; new land near it joins the others or starts a region.
                if (r != null && !r.frozen()) near.add(r);
            }
        }
        int g = pins.group(s);
        if (g >= 0) {
            for (long k : pins.sections(g)) {
                Region r = map.get(k);
                if (r != null && !r.frozen()) near.add(r);
            }
        }
        return near;
    }

    // Holding regions.

    /** What the Server thread held before this land change (a step it runs, the window); given back only what the change took. */
    private Set<Gate.Res> heldBefore;

    private void snap() {
        if (heldBefore == null) heldBefore = gate.serverHeld();
    }

    private void takeNew(Region r) {
        snap();
        gate.registerTaken(r);
    }

    private void hold(Collection<Region> rs) {
        snap();
        gate.wantPark(rs);
        while (!gate.tryTake(rs)) serve.run();
        watched.addAll(rs);
        watch.held(rs, true);
    }

    private void letGo(Collection<Region> rs) {
        if (!watched.isEmpty()) {
            watch.held(new ArrayList<>(watched), false);
            watched.clear();
        }
        gate.releaseServerExcept(heldBefore);
        heldBefore = null;
        List<Region> back = new ArrayList<>();
        for (Region r : rs) if (!r.retired) back.add(r);
        gate.unpark(back);
    }

    private Region newRegion(Clock.Own clock) {
        Region r = new Region(nextId++, false, clock);
        live.add(r);
        created++;
        moves.created(r);
        return r;
    }

    // Land changes.

    /** A section gets land (before its FULL step in the game). */
    public void add(long s) {
        if (map.containsKey(s)) throw new IllegalStateException("section has land already");
        Set<Region> near = joining(s);
        List<Region> held = new ArrayList<>(near);
        held.add(VOID);
        Region target;
        if (near.isEmpty()) {
            target = newRegion(clocks.fresh());
            takeNew(target);
            hold(List.of(VOID));
        } else {
            hold(held);
            target = null;
            for (Region r : near) if (target == null || r.parts.size() > target.parts.size()) target = r;
            for (Region r : near) if (r != target) mergeInto(target, r);
        }
        Part.Saved old = saved.remove(s);
        target.parts.put(s, old == null ? new Part() : Part.unpack(old, target.clock));
        map.put(s, target);
        VOID.moveTasks(target, Set.of(s));
        moves.added(s, target);
        List<Region> all = new ArrayList<>(held);
        all.add(target);
        letGo(all);
    }

    /** A section loses its land: its scheduled ticks are saved, its tasks wait in VOID. The rest of the region may split. */
    public void remove(long s) {
        Region r = map.get(s);
        if (r == null) throw new IllegalStateException("section has no land");
        List<Region> held = List.of(r, VOID);
        hold(held);
        Part p = r.parts.remove(s);
        saved.put(s, p.save(r.clock));
        map.remove(s);
        r.moveTasks(VOID, Set.of(s));
        moves.removed(s, r);
        List<Region> all = new ArrayList<>(held);
        if (r.parts.isEmpty()) {
            if (r == foldRegion) {
                // The folded world keeps its object even without land.
            } else {
                live.remove(r);
                r.retireInto(VOID);
                gate.unregister(r);
                ended++;
                moves.ended(r);
            }
        } else if (!folded && !single) {
            all.addAll(split(r));
        }
        letGo(all);
    }

    /** Parts of a region joined by links of at most KEEP sections; the biggest first. */
    static List<Set<Long>> parts(Set<Long> sections) {
        return parts(sections, Pins.NONE);
    }

    /** The same with these pins: all sections of one pin group are linked. */
    public List<Set<Long>> partsOf(Set<Long> sections) {
        return parts(sections, pins);
    }

    /** Parts joined by links of at most KEEP sections or by a pin group; the biggest first. */
    static List<Set<Long>> parts(Set<Long> sections, Pins pins) {
        Set<Integer> groupsSeen = pins.isEmpty() ? null : new HashSet<>();
        List<Set<Long>> out = new ArrayList<>();
        Set<Long> left = new HashSet<>(sections);
        while (!left.isEmpty()) {
            Set<Long> part = new HashSet<>();
            ArrayDeque<Long> queue = new ArrayDeque<>();
            Long first = left.iterator().next();
            left.remove(first);
            queue.add(first);
            while (!queue.isEmpty()) {
                long at = queue.poll();
                part.add(at);
                for (int dx = -KEEP; dx <= KEEP; dx++) {
                    for (int dz = -KEEP; dz <= KEEP; dz++) {
                        long k = key(sx(at) + dx, sz(at) + dz);
                        if (left.remove(k)) queue.add(k);
                    }
                }
                int g = groupsSeen == null ? -1 : pins.group(at);
                if (g >= 0 && groupsSeen.add(g)) {
                    long[] group = pins.sections(g);
                    if (group.length <= left.size()) {
                        for (long k : group) if (left.remove(k)) queue.add(k);
                    } else {
                        for (java.util.Iterator<Long> it = left.iterator(); it.hasNext();) {
                            long k = it.next();
                            if (pins.group(k) == g) {
                                it.remove();
                                queue.add(k);
                            }
                        }
                    }
                }
            }
            out.add(part);
        }
        out.sort((a, b) -> b.size() - a.size());
        return out;
    }

    /** The region must be held. Returns the new regions, held too. */
    private List<Region> split(Region r) {
        List<Set<Long>> parts = parts(r.parts.keySet(), pins);
        List<Region> made = new ArrayList<>();
        for (int i = 1; i < parts.size(); i++) {
            Region n = newRegion(r.clock.copy());
            if (r.frozen()) n.freeze();
            takeNew(n);
            for (long s : parts.get(i)) {
                n.parts.put(s, r.parts.remove(s));
                map.put(s, n);
            }
            r.moveTasks(n, parts.get(i));
            moves.split(r, n, parts.get(i));
            made.add(n);
            splits++;
        }
        return made;
    }

    /** Checks a region for parts that drifted apart without a removal (not needed by the land rules, but cheap to offer). */
    public void splitCheck(Region r) {
        if (folded || single || r.retired || parts(r.parts.keySet(), pins).size() < 2) return;
        List<Region> held = new ArrayList<>(List.of(r));
        hold(held);
        held.addAll(split(r));
        letGo(held);
    }

    /**
     * New pinned areas. Regions holding land of one group are merged; regions that were held together only by an old pin are split. With
     * the same pins as before nothing changes; with no pins the land rules are those without pinning. Server thread, as every land change.
     */
    public void setPins(Pins p) {
        Pins old = pins;
        pins = p == null ? Pins.NONE : p;
        if (folded) return;
        for (int g = 0; g < pins.groups(); g++) {
            Set<Region> owners = new LinkedHashSet<>();
            for (long k : pins.sections(g)) {
                Region r = map.get(k);
                // ISOLATE: a frozen region is never merged; its pinned land stays apart until it unloads.
                if (r != null && !r.frozen()) owners.add(r);
            }
            if (owners.size() < 2) continue;
            List<Region> held = new ArrayList<>(owners);
            hold(held);
            Region target = null;
            for (Region r : owners) if (target == null || r.parts.size() > target.parts.size()) target = r;
            for (Region r : owners) if (r != target) mergeInto(target, r);
            letGo(held);
        }
        if (!old.isEmpty()) for (Region r : regions()) splitCheck(r);
    }

    /** Both held. The victim's triggers are shifted to the survivor's clock. */
    private void mergeInto(Region survivor, Region victim) {
        for (Map.Entry<Long, Part> e : victim.parts.entrySet()) {
            e.getValue().shift(victim.clock, survivor.clock);
            survivor.parts.put(e.getKey(), e.getValue());
            map.put(e.getKey(), survivor);
        }
        victim.parts.clear();
        live.remove(victim);
        victim.retireInto(survivor);
        gate.unregister(victim);
        merges++;
        moves.merged(survivor, victim);
    }

    // FOLD (plan section 9).

    /** All parts go back into one object on the shared clock, as without regions. */
    public void fold() {
        if (folded) return;
        List<Region> all = regions();
        hold(all);
        // fresh(): the shared clock, with the game time jumps it already holds counted as followed (Clock.jump).
        Clock.Own shared = clocks.fresh();
        Region f = newRegion(shared);
        takeNew(f);
        for (Region r : all) mergeInto(f, r);
        merges -= all.size();
        folded = true;
        foldRegion = f;
        folds++;
        List<Region> back = new ArrayList<>(all);
        back.add(f);
        letGo(back);
    }

    /** Back to regions by the land rules; every new region starts with the folded clock. */
    public void unfold() {
        if (!folded) return;
        Region f = foldRegion;
        List<Region> held = new ArrayList<>(List.of(f));
        hold(held);
        folded = false;
        foldRegion = null;
        if (f.parts.isEmpty()) {
            live.remove(f);
            f.retireInto(VOID);
            gate.unregister(f);
            moves.ended(f);
        } else {
            held.addAll(split(f));
            splits -= held.size() - 1;
        }
        unfolds++;
        letGo(held);
    }

    // Checks.

    /** Every rule of the land, or a description of the first broken one. */
    public String audit() {
        Map<Long, Region> seen = new HashMap<>();
        for (Region r : live) {
            if (r.retired) return r + " is live but retired";
            for (long s : r.parts.keySet()) {
                if (map.get(s) != r) return "section " + sx(s) + "," + sz(s) + " is in " + r + " but the map says " + map.get(s);
                if (seen.put(s, r) != null) return "section in two regions";
            }
            if (!folded && !single && parts(r.parts.keySet(), pins).size() > 1) return r + " has parts more than " + KEEP + " apart";
        }
        if (seen.size() != map.size()) return "map has " + map.size() + " sections, regions have " + seen.size();
        for (int g = 0; g < pins.groups(); g++) {
            Region one = null;
            for (long k : pins.sections(g)) {
                Region r = map.get(k);
                // ISOLATE: a frozen region keeps its pinned land apart from the rest of the group.
                if (r == null || r.frozen()) continue;
                if (one == null) one = r;
                else if (r != one) return "pin group " + g + " has land in " + one + " and " + r;
            }
        }
        if (!folded) {
            for (Map.Entry<Long, Region> a : seen.entrySet()) {
                long s = a.getKey();
                for (int dx = -JOIN; dx <= JOIN; dx++) {
                    for (int dz = -JOIN; dz <= JOIN; dz++) {
                        Region b = map.get(key(sx(s) + dx, sz(s) + dz));
                        if (b != null && b != a.getValue() && !b.frozen() && !a.getValue().frozen()) return a.getValue() + " and " + b + " are closer than " + (JOIN + 1) + " sections";
                    }
                }
            }
        }
        return null;
    }

    /** Saved sections and their scheduled ticks, for counting. */
    public int savedTicks() {
        int n = 0;
        for (Part.Saved s : saved.values()) n += s.ticks.size();
        return n;
    }

    public int savedSections() {
        return saved.size();
    }
}
