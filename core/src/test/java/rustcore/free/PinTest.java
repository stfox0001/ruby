package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Pinned areas: random land changes (add, remove, split checks, FOLD and unfold) and random changes of the pinned
 * boxes. After every step: the land rules hold (Land.audit, which also checks that every pin group's land is in one region), each
 * region is one part under the pinned links, no region pair is closer than JOIN + 1, scheduled ticks are neither lost nor doubled, and
 * empty pins change nothing: a twin land that is given only empty pins splits exactly as one that never had any. Single thread, as the Server thread changes land.
 */
final class PinTest {
    private static final int GRID = 40;

    private PinTest() {}

    static void run(long seed, int steps) {
        Steps st = new Steps();
        st.serverIs(Thread.currentThread());
        Gate gate = new Gate(st);
        Clock clock = new Clock(1000, 0);
        Land land = new Land(gate, clock, () -> st.poll(gate));
        Random random = new Random(seed);
        Set<Long> loaded = new HashSet<>();
        long ticks = 0, nextId = 1;
        int merges0 = 0, pinChanges = 0, failures = 0, withPins = 0;
        for (int step = 0; step < steps; step++) {
            int what = random.nextInt(100);
            String op;
            if (what < 45) {
                long s = Land.key(random.nextInt(GRID), random.nextInt(GRID));
                if (loaded.add(s)) {
                    land.add(s);
                    // Some land carries a scheduled tick, which must survive every move.
                    if (random.nextInt(3) == 0) {
                        Region r = land.owner(s);
                        r.part(s).schedule(nextId++, r.clock().tickTime() + 1 + random.nextInt(50), r.clock(), null);
                        ticks++;
                    }
                    op = "add";
                } else {
                    land.remove(s);
                    loaded.remove(s);
                    op = "remove";
                }
            } else if (what < 85) {
                long s = loaded.isEmpty() ? Land.key(0, 0) : pick(loaded, random);
                if (loaded.remove(s)) {
                    land.remove(s);
                    op = "remove";
                } else {
                    op = "none";
                }
            } else if (what < 95) {
                land.setPins(randomPins(random));
                pinChanges++;
                op = "pins";
            } else if (what < 97) {
                for (Region r : land.regions()) land.splitCheck(r);
                op = "splitCheck";
            } else if (what < 99) {
                if (land.folded()) land.unfold();
                else land.fold();
                op = land.folded() ? "fold" : "unfold";
            } else {
                land.setPins(Pins.NONE);
                pinChanges++;
                op = "unpin";
            }
            if (!land.pins().isEmpty()) withPins++;
            String broken = land.audit();
            if (broken == null) broken = pinsHeld(land);
            if (broken == null) {
                long have = land.savedTicks();
                for (Region r : land.regions()) for (long s : r.sections()) have += r.part(s).scheduled();
                if (have != ticks) broken = "scheduled ticks: " + have + " instead of " + ticks;
            }
            if (broken != null) {
                failures++;
                if (failures <= 3) check(false, "pin seed " + seed + " step " + step + " after " + op + ": " + broken);
            }
        }
        check(failures == 0, "pin seed " + seed + ": " + failures + " broken steps");
        check(pinChanges > 0 && withPins > 0, "pin seed " + seed + ": pins were tried");
        System.out.printf("pin seed %d: %d steps, %d pin changes, %d steps with pins, merges=%d splits=%d folds=%d, %d regions at the end%n", seed,
            steps, pinChanges, withPins, land.merges - merges0, land.splits, land.folds, land.regions().size());
        groupKeptApart();
        unpinnedSame(seed, steps);
    }

    /** The same random adds and removes on two lands; one also gets empty pins now and then. Their regions must be the same. */
    private static void unpinnedSame(long seed, int steps) {
        Land[] lands = new Land[2];
        for (int i = 0; i < 2; i++) {
            Steps st = new Steps();
            st.serverIs(Thread.currentThread());
            Gate gate = new Gate(st);
            lands[i] = new Land(gate, new Clock(1000, 0), () -> st.poll(gate));
        }
        Random random = new Random(seed * 7 + 3);
        Set<Long> loaded = new HashSet<>();
        int differ = 0;
        for (int step = 0; step < steps; step++) {
            long s = Land.key(random.nextInt(GRID), random.nextInt(GRID));
            boolean add = loaded.add(s);
            if (!add) loaded.remove(s);
            for (Land l : lands) {
                if (add) l.add(s);
                else l.remove(s);
            }
            if (random.nextInt(10) == 0) lands[1].setPins(random.nextBoolean() ? Pins.NONE : Pins.of(new ArrayList<>()));
            // Same partition: every region of one land has its twin in the other, with the same sections.
            boolean same = lands[0].regions().size() == lands[1].regions().size();
            for (Region r : lands[0].regions()) {
                if (!same) break;
                long k = r.sections().iterator().next();
                same = r.sections().equals(lands[1].owner(k).sections());
            }
            if (!same) differ++;
        }
        check(differ == 0, "pin seed " + seed + ": empty pins changed the regions in " + differ + " steps");
        check(lands[0].regions().size() == lands[1].regions().size(), "pin seed " + seed + ": empty pins changed the region count");
    }

    /** Every pin group's land in one region; and every region one part under the pinned links (also when folded, at most one region). */
    private static String pinsHeld(Land land) {
        Pins p = land.pins();
        for (int g = 0; g < p.groups(); g++) {
            Region one = null;
            for (long s : p.sections(g)) {
                if (!land.hasLand(s)) continue;
                Region r = land.owner(s);
                if (one == null) one = r;
                else if (one != r) return "group " + g + " split over " + one + " and " + r;
            }
        }
        if (land.folded() && land.regions().size() > 1) return "folded with " + land.regions().size() + " regions";
        return null;
    }

    private static long pick(Set<Long> set, Random random) {
        int i = random.nextInt(set.size());
        for (long s : set) if (i-- == 0) return s;
        throw new IllegalStateException();
    }

    /** 0 to 5 boxes, long thin ones too, so that groups reach across gaps wider than KEEP. */
    private static Pins randomPins(Random random) {
        int n = random.nextInt(6);
        List<int[]> boxes = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int x = random.nextInt(GRID), z = random.nextInt(GRID);
            int w = random.nextInt(4) == 0 ? random.nextInt(GRID / 2) : random.nextInt(4), h = random.nextInt(4) == 0 ? random.nextInt(GRID / 2) : random.nextInt(4);
            boxes.add(Pins.box(x, z, x + w, z + h));
        }
        return Pins.of(boxes);
    }

    /** A fixed case: two loaded ends of one long pinned box, 20 sections apart, stay one region; unpinned they split. */
    private static void groupKeptApart() {
        Steps st = new Steps();
        st.serverIs(Thread.currentThread());
        Gate gate = new Gate(st);
        Land land = new Land(gate, new Clock(1000, 0), () -> st.poll(gate));
        long a = Land.key(0, 0), b = Land.key(20, 0), c = Land.key(10, 0);
        land.setPins(Pins.of(List.of(Pins.box(0, 0, 20, 0))));
        land.add(a);
        land.add(b);
        check(land.owner(a) == land.owner(b) && land.regions().size() == 1, "pin: both ends of a pinned box join one region");
        land.add(c);
        land.remove(c);
        check(land.owner(a) == land.owner(b), "pin: a removal inside the box does not split it");
        // Two boxes that touch are one group.
        land.setPins(Pins.of(List.of(Pins.box(0, 0, 9, 0), Pins.box(10, 0, 20, 0))));
        check(land.owner(a) == land.owner(b) && land.pins().groups() == 1, "pin: touching boxes are one group");
        // Boxes with a gap of a section are two groups, and the land splits.
        land.setPins(Pins.of(List.of(Pins.box(0, 0, 8, 0), Pins.box(10, 0, 20, 0))));
        check(land.pins().groups() == 2 && land.owner(a) != land.owner(b), "pin: boxes apart are two groups, their land splits");
        land.setPins(Pins.NONE);
        check(land.owner(a) != land.owner(b) && land.regions().size() == 2, "pin: without pins the ends are two regions");
        land.setPins(Pins.of(List.of(Pins.box(0, 0, 20, 0))));
        check(land.owner(a) == land.owner(b) && land.regions().size() == 1, "pin: pinning again merges the two regions");
        check(land.audit() == null, "pin: land rules hold: " + land.audit());
        System.out.println("pin fixed case done");
    }
}
