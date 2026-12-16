package rustcore;

/**
 * How many chunks for players a dimension may work on at a time. Changes when chunks become ticking (and so mob, redstone
 * and farm timing near the view edge), so it applies only in the java and rust modes; off and shadow keep the original.
 */
public final class ChunkLimit {
    private ChunkLimit() {}

    /** -Druby.chunksAtOnce=N, used only in the java and rust modes; without it the original number stays. */
    public static int atOnce(int original) {
        if (Mode.CURRENT == Mode.OFF || Mode.CURRENT == Mode.SHADOW) return original;
        int wanted = Integer.getInteger(rustcore.RubyProperties.key("ruby.chunksAtOnce"), original);
        int used = Math.max(original, Math.min(wanted, 1024));
        RustCore.LOG.info("[ruby] chunks for players at once: {} (original {})", used, original);
        return used;
    }
}
