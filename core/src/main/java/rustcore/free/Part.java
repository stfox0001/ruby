package rustcore.free;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * What one section (4x4 chunks) carries when it changes region: its scheduled ticks, its things (entities in the game) and a count of
 * the ticks its owners ran. Moves as a whole on merge, split and FOLD.
 */
public final class Part {
    public static final class Tick {
        public final long id;
        public final Object payload;
        long trigger;
        long sub;

        Tick(long id, long trigger, long sub, Object payload) {
            this.id = id;
            this.trigger = trigger;
            this.sub = sub;
            this.payload = payload;
        }

        public long trigger() {
            return trigger;
        }
    }

    /** A section without land: delays instead of triggers, as LevelChunkTicks saves them. */
    public static final class Saved {
        final List<long[]> ticks = new ArrayList<>();
        final List<Object> payloads = new ArrayList<>();
        final List<Object> things;
        final long ownTicks;

        Saved(List<Object> things, long ownTicks) {
            this.things = things;
            this.ownTicks = ownTicks;
        }
    }

    private static final Comparator<Tick> ORDER = Comparator.<Tick>comparingLong(t -> t.trigger).thenComparingLong(t -> t.sub);

    final List<Tick> ticks = new ArrayList<>();
    public final List<Object> things = new ArrayList<>();
    /** Ticks run by the owners of this section; a check that delays are kept. */
    public long ownTicks;

    /** Schedules with a trigger already on the owner's clock. */
    public Tick schedule(long id, long trigger, Clock.Own owner, Object payload) {
        Tick t = new Tick(id, trigger, Clock.nextSub(owner), payload);
        ticks.add(t);
        return t;
    }

    /** Removes and returns the ticks due at the owner's time, in trigger order. */
    public List<Tick> due(Clock.Own owner) {
        List<Tick> out = new ArrayList<>();
        for (int i = ticks.size() - 1; i >= 0; i--) {
            if (ticks.get(i).trigger <= owner.tickTime) out.add(ticks.remove(i));
        }
        out.sort(ORDER);
        return out;
    }

    public int scheduled() {
        return ticks.size();
    }

    Saved save(Clock.Own owner) {
        Saved s = new Saved(new ArrayList<>(things), ownTicks);
        for (Tick t : ticks) {
            s.ticks.add(new long[] {t.id, Clock.save(t.trigger, owner)});
            s.payloads.add(t.payload);
        }
        return s;
    }

    static Part unpack(Saved s, Clock.Own owner) {
        Part p = new Part();
        p.things.addAll(s.things);
        p.ownTicks = s.ownTicks;
        for (int i = 0; i < s.ticks.size(); i++) p.schedule(s.ticks.get(i)[0], Clock.unpack(s.ticks.get(i)[1], owner), owner, s.payloads.get(i));
        return p;
    }

    /** Moves the triggers to another region's clock, in order, with new sub-tick numbers from the new owner. */
    void shift(Clock.Own from, Clock.Own to) {
        ticks.sort(ORDER);
        for (Tick t : ticks) {
            t.trigger = Clock.shift(t.trigger, from, to);
            t.sub = Clock.nextSub(to);
        }
    }
}
