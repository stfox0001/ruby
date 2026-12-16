package rustcore.region;

import java.util.Locale;

/** Sums since the last report. Times in nanoseconds. Server thread only. */
final class Stats {
    long ticks, divided, regions, entities, inRegions;
    /** phase is the whole entity loop of all levels, the others are its parts. idle is the part of regionPart after the first worker had no more work. */
    long phase, divide, players, regionPart, idle, merge, serial;
    /** stop is the time in which somebody wanted or had a stop, waited the sum over all workers. */
    long stop, waited, slept;
    /** Time in all regions together, and in the longest one. */
    long sum, longest;
    long nested, foreign, joined, tickets, stopped;
    final long[] stops = new long[Why.ALL.length];
    final long[] serialBy = new long[Regions.Serial.values().length];

    private StringBuilder out;

    private Stats add(String name, double value) {
        out.append(String.format(Locale.ROOT, " %s=%.2f", name, value));
        return this;
    }

    private Stats ms(String name, long nanos) {
        return add(name + "Ms", nanos / 1e6 / Math.max(1, ticks));
    }

    private Stats each(String name, long count) {
        return add(name, (double) count / Math.max(1, ticks));
    }

    /** Numbers are for one server tick, except those after "total". */
    String text(Phase.Mode mode) {
        out = new StringBuilder("[ruby] regions ").append(mode).append(" ticks=").append(ticks);
        ms("phase", phase).each("entities", entities).add("usPerEntity", phase / 1e3 / Math.max(1, entities));
        if (divided > 0) {
            each("divided", divided).add("regions", (double) regions / divided);
            ms("divide", divide).ms("players", players).ms("regions", regionPart).ms("idle", idle).ms("merge", merge).ms("serial", serial);
            ms("stop", stop).add("stopPercent", 100.0 * stop / Math.max(1, phase)).ms("waited", waited).ms("sum", sum).ms("longest", longest);
            each("inRegions", inRegions);
            out.append(" serial[");
            for (Regions.Serial s : Regions.Serial.values()) if (serialBy[s.ordinal()] > 0) each(s.name().toLowerCase(Locale.ROOT), serialBy[s.ordinal()]);
            out.append(" ]");
            each("stops", stopped);
            out.append('[');
            for (Why w : Why.ALL) if (stops[w.ordinal()] > 0) each(w.name().toLowerCase(Locale.ROOT), stops[w.ordinal()]);
            out.append(" ]");
            each("foreign", foreign).each("sleeps", slept).each("tickets", tickets);
            out.append(" total nested=").append(nested).append(" joined=").append(joined);
        }
        return out.toString();
    }
}
