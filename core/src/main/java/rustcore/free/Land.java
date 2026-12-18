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

/** Maps sections to regions. Only the Server thread moves land while holding all affected regions at tick end.
 * Unowned sections keep tasks and delays in non-ticking VOID; pinned groups are never split. */
public final class Land {
    /** Maximum Chebyshev distance (in sections) to join one region. */
    public static final int JOIN = 2;
    /** Distance above which disconnected parts split (hysteresis gap avoids border flicker). */
    public static final int KEEP = 3;

    private final Gate gate;
    private final Clock clocks;
    private final ConcurrentHashMap<Long, Region> map = new ConcurrentHashMap<>();
    public final Region VOID;
    private final Set<Region> live = new LinkedHashSet<>();
    private final Map<Long, Part.Saved> saved = new HashMap<>();
    private int nextId = 1;
    private final Runnable serve;
    private boolean folded;
    private Region foldRegion;
    private Pins pins = Pins.NONE;
    public long merges, splits, folds, unfolds, created, ended;
    /** Lockstep mode: keeps all non-frozen land in one region so vanilla entity, block event, and
     * ticker order and random draws match single-threaded Minecraft. Set before adding land. */
    public volatile boolean single;

    public interface Watch {
        void held(Collection<Region> regions, boolean start);
    }

    public volatile Watch watch = (rs, start) -> {};

    /** Callbacks invoked on land moves while the Server thread holds all involved regions. */
    public interface Moves {
        default void created(Region r) {}

        default void merged(Region survivor, Region victim) {}

        default void split(Region from, Region to, Set<Long> sections) {}

        default void added(long section, Region to) {}

        default void removed(long section, Region from) {}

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

    /** Packs (sx, sz) with upper bits mixed to avoid HashMap collisions for nearby sections. */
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

    public Region owner(long section) {
        Region r = map.get(section);
        return r == null ? VOID : r;
    }

    /** Thread-safe: routes task to the section's current owner, retrying across merges. */
    public void send(Region.Task t) {
        while (!owner(t.section()).offer(t, this)) Thread.onSpinWait();
    }

    public List<Region> regions() {
        return new ArrayList<>(live);
    }

    public boolean folded() {
        return folded;
    }

    public java.util.Set<Long> foldedSections() {
        return foldRegion == null ? java.util.Set.of() : new HashSet<>(foldRegion.parts.keySet());
    }

    public boolean hasLand(long section) {
        return map.containsKey(section);
    }

    public Pins pins() {
        return pins;
    }

    /** Regions a new section would join (within JOIN or same pin group); stable only on Server thread. */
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
                // Frozen regions keep their land separate.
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


    /** Adds a loaded section to a matching region (merging if needed) or creates a new one. */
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

    /** Unloads a section, moving its tasks to VOID and splitting the remaining region if needed. */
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
                // Folded world retains its region object even when empty.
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

    static List<Set<Long>> parts(Set<Long> sections) {
        return parts(sections, Pins.NONE);
    }

    public List<Set<Long>> partsOf(Set<Long> sections) {
        return parts(sections, pins);
    }

    /** Connected components linked within KEEP sections or by a pin group, largest first. */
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

    /** Splits a held region into disconnected parts; returns newly created held regions. */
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

    public void splitCheck(Region r) {
        if (folded || single || r.retired || parts(r.parts.keySet(), pins).size() < 2) return;
        List<Region> held = new ArrayList<>(List.of(r));
        hold(held);
        held.addAll(split(r));
        letGo(held);
    }

    /** Updates pin groups on the Server thread, merging newly linked regions and splitting unpinned ones. */
    public void setPins(Pins p) {
        Pins old = pins;
        pins = p == null ? Pins.NONE : p;
        if (folded) return;
        for (int g = 0; g < pins.groups(); g++) {
            Set<Region> owners = new LinkedHashSet<>();
            for (long k : pins.sections(g)) {
                Region r = map.get(k);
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

    /** Merges victim into survivor (both held), shifting triggers to survivor's clock. */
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

    /** Merges all live regions into one folded region on the shared clock. */
    public void fold() {
        if (folded) return;
        List<Region> all = regions();
        hold(all);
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

    /** Restores normal regions from the folded region by the land rules. */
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

    public int savedTicks() {
        int n = 0;
        for (Part.Saved s : saved.values()) n += s.ticks.size();
        return n;
    }

    public int savedSections() {
        return saved.size();
    }
}
