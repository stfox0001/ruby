package rustcore.free;

/**
 * switches for the window optimizations (ruby.free.prefilter, ruby.free.eligibleReuse, ruby.free.broadcastSet), read
 * once. Case is ignored; off/false/0/no mean the old path, on/true/1/yes (or no value) the new one, check (only where allowed) both with a
 * comparison. Any other value is reported and gives the old path, so a mistyped switch never leaves the new path on unnoticed.
 */
final class FreeSwitches {
    private FreeSwitches() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();

    static final String ON = "on", OFF = "off", CHECK = "check";

    /** The effective mode of -D{@code property}: ON, OFF, or CHECK when allowed. */
    static String mode(String property, boolean checkAllowed) {
        String raw = System.getProperty(rustcore.RubyProperties.key(property));
        if (raw == null) return ON;
        String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
        switch (v) {
            case "", "on", "true", "1", "yes":
                return ON;
            case "off", "false", "0", "no":
                return OFF;
            case "check":
                if (checkAllowed) return CHECK;
                break;
            default:
                break;
        }
        LOG.warn("[free] unknown value -D{}={}: the old path is used (accepted: on, off{})", property, raw, checkAllowed ? ", check" : "");
        return OFF;
    }

    private static volatile boolean logged;

    /** Logs the effective value of the window switches, once. */
    static void logOnce() {
        if (logged) return;
        synchronized (FreeSwitches.class) {
            if (logged) return;
            logged = true;
            LOG.info("[free] window switches: prefilter={}, eligibleReuse={}, broadcastSet={}, windowDelta={}", FreeLevel.PREFILTER,
                FreeLevel.ELIGIBLE_REUSE ? ON : OFF, SafeMaps.BROADCAST_SET ? ON : OFF, WindowDelta.ON ? ON : OFF);
        }
    }
}
