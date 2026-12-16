package rustcore;

import java.util.ArrayList;

/**
 * One upgrade from the 1db81bf combined jar. Outside rustcore.scan so these pins do not
 * participate in their own digests. Any subsequent scanner change disables the corresponding
 * exception automatically. Never use this comparison for the size/time stamp.
 */
public final class RubyCacheUpgrade {
    private RubyCacheUpgrade() {}

    private static final String PREVIOUS = "f5b3834caf3ca511e74e3308b64e84958d79614ced7015bbc509e8eab258ff99";
    private static final String CURRENT = "7713830c39e5e63625d7bc36bfefe68fda9470fcd541c942f5c601e9ff74e074";
    private static final String SELF = "file rustcore-0[.]1[.]0[.]jar\t[0-9]+\t[0-9a-f]{64}";

    /** No change to fact extraction or the record format. Keep old tables and per-jar records usable. */
    public static String factsVersion(String digest) {
        return digest.equals("ad5de63dc95a565178bc8ea833829d9a14056e0663d5adb91e3d5d2ccaf2857e")
                ? "d42f87312fcc5f3f90b96345b3dac311df052824dc146b9d5453498931b12a97" : digest;
    }

    public static boolean matches(String previous, String current) {
        if (!previous.contains("\nscanner " + PREVIOUS + "\n") || !current.contains("\nscanner " + CURRENT + "\n")) return false;
        var old = new ArrayList<>(previous.lines().toList());
        var now = new ArrayList<>(current.lines().toList());
        // The id's sort position can change. Compare every other mod and file in order.
        if (!old.remove("mod rustcore 0.1.0") || !now.remove("mod ruby 0.1.0")) return false;
        old.remove("scanner " + PREVIOUS);
        now.remove("scanner " + CURRENT);
        if (old.size() != now.size()) return false;
        boolean upgraded = false;
        for (int i = 0; i < old.size(); i++) {
            String before = old.get(i), after = now.get(i);
            if (before.equals(after)) continue;
            if (before.startsWith("config config/rustcore/known-mods.txt\t")
                    && before.replace("config/rustcore/", "config/ruby/").equals(after)) continue;
            // Only the combined jar excluded by Pool.own. Zip entry timestamps vary on every build.
            if (!upgraded && before.matches(SELF)
                    && after.matches(SELF)) {
                upgraded = true;
                continue;
            }
            return false;
        }
        return upgraded;
    }
}
