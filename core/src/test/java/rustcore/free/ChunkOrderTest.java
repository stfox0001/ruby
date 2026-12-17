package rustcore.free;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import static rustcore.free.ModelTest.check;

/** Compare the live collection and shuffle with a single walk using the same bounded draws. */
final class ChunkOrderTest {
    private record Holder(int x, Region owner, boolean ticking, boolean eligible) {}
    private record Position(int x, int y, int z) {}

    static void run() {
        Steps steps = new Steps();
        steps.serverIs(Thread.currentThread());
        Gate gate = new Gate(steps);
        Land land = new Land(gate, new Clock(0, 0), () -> {});
        long west = Land.key(-100, 0), east = Land.key(100, 0);
        land.add(west);
        land.add(east);
        check(land.regions().size() == 2 && land.owner(west) != land.owner(east), "test should have two separate regions");
        List<Holder> holders = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            long section = i % 2 == 0 ? west : east;
            holders.add(new Holder((section == west ? -400 : 400) + i / 2, land.owner(section), i != 3, i != 4));
        }
        Random reference = new Random(29), level = new Random(29);
        int expected = 0x71234567, actual = expected;
        TickRound round = new TickRound();
        for (int tick = 0; tick < 128; tick++) {
            round.awaitLevel(gate, () -> true, () -> { throw new AssertionError(); });
            check(gate.holdsAll(), "should hold all regions during shuffle");
            Collections.rotate(holders, 1);
            List<Holder> visible = holders.subList(0, Math.min(tick, holders.size()));
            List<Holder> vanilla = new ArrayList<>();
            for (Holder h : visible) if (h.ticking) vanilla.add(h);
            // Inject the same stream into the JDK algorithm; 1.20.1's no-arg shuffle uses a separate RNG.
            Collections.shuffle(vanilla, reference);
            var shared = ChunkOrder.collect(visible, 0, h -> h.ticking ? h : null);
            ChunkOrder.shuffle(shared, level::nextInt);
            check(vanilla.equals(shared), "level-wide shuffle order differs at tick " + tick);
            List<Position> positions = new ArrayList<>();
            for (Holder h : vanilla) {
                if (!h.eligible) continue;
                reference.nextInt(100000); // Thunder check.
                if (reference.nextInt(16) == 0) expected = expected * 3 + 1013904223;
                for (int j = 0; j < 3; j++) {
                    expected = expected * 3 + 1013904223;
                    int bits = expected >> 2;
                    positions.add(new Position(h.x * 16 + (bits & 15), 64 + (bits >> 16 & 15), bits >> 8 & 15));
                    if (reference.nextInt(7) == 0) reference.nextDouble();
                }
            }
            List<Position> visited = new ArrayList<>();
            for (Holder h : shared) {
                if (!h.eligible) continue;
                level.nextInt(100000);
                if (level.nextInt(16) == 0) actual = 3 * actual + 0x3c6ef35f;
                for (int j = 0; j < 3; j++) {
                    actual = 3 * actual + 0x3c6ef35f;
                    visited.add(new Position((h.x << 4) + ((actual >>> 2) & 15),
                        64 + ((actual >>> 18) & 15), (actual >>> 10) & 15));
                    if (level.nextInt(7) == 0) level.nextDouble();
                }
            }
            check(positions.equals(visited) && expected == actual, "random tick positions or LCG state differ at tick " + tick);
            check(reference.nextLong() == level.nextLong(), "RNG state differs at end of chunk phase at tick " + tick);
            gate.releaseWindow();
        }
        System.out.println("Verified two-region chunk shuffle, random tick positions, and RNG state");
    }
}
