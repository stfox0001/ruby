package rustcore.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;

/** Only the countdown save in a fully parked window can leave work for later ticks. */
public final class AutosaveSpread {
    private static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.autosaveSpread")));
    private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static Thread saving;

    public interface Data {
        void rustcore$queueFiles();
        void rustcore$saveOne();
    }

    public static boolean timed(MinecraftServer server, boolean quiet, boolean flush, boolean force) {
        Global g = Global.current();
        if (!ON || flush || force || g == null || g.server != server || g.thread != Thread.currentThread()
                || !g.windowOpen || !g.gate.holdsAll() || Lockstep.on() || saving != null)
            return server.saveEverything(quiet, flush, force);
        saving = Thread.currentThread();
        try {
            return server.saveEverything(quiet, flush, force);
        } finally {
            saving = null;
        }
    }

    /** A save started by a mod inside a save event must stay whole. Check the direct callers without mapped method names. */
    public static boolean direct(boolean chunks) {
        if (saving != Thread.currentThread()) return false;
        return STACK.walk(frames -> {
            var callers = frames.skip(1).map(StackWalker.StackFrame::getDeclaringClass).iterator();
            // Merged handler, its target, then the calls back to timed.
            Class<?> owner = chunks ? ChunkMap.class : ServerLevel.class;
            for (Class<?> expected : new Class<?>[]{owner, owner, chunks ? ServerChunkCache.class : ServerLevel.class,
                    MinecraftServer.class, MinecraftServer.class, AutosaveSpread.class}) {
                if (!callers.hasNext() || callers.next() != expected) return false;
                if (chunks && expected == ServerChunkCache.class && (!callers.hasNext() || callers.next() != ServerLevel.class)) return false;
            }
            return true;
        });
    }

    static void data(MinecraftServer server) {
        if (net.minecraft.SharedConstants.DEBUG_DONT_SAVE_WORLD) return;
        for (ServerLevel level : server.getAllLevels()) if (!level.noSave) ((Data) level.getDataStorage()).rustcore$saveOne();
    }

    private AutosaveSpread() {}
}
