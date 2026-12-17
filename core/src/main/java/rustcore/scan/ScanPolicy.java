package rustcore.scan;

import java.util.Set;

/** The scanner and the merged-field adapters must agree on which fields are scratch.
 * Never infer that from a field type alone (even a boolean may be persistent state). */
public final class ScanPolicy {
    private ScanPolicy() {}

    /** A route marker, outside the valid mod id alphabet. */
    public static final String SERVER = ":server";

    public enum Action {
        PASS("allow"), COPY("auto-fix (per-region scratch)"), LANE("auto-fix (shared Gate lane)"),
        WINDOW("partial fallback (server thread window)"), LOCAL("partial fallback (serialized per mod)");

        public final String label;
        Action(String label) { this.label = label; }
    }

    private static final Set<String> SCRATCH = Set.of(
            "ServerLevel.supplementaries$redirectLevelEvents", "ServerLevel.supplementaries$redirectedEntityPos",
            "ServerLevel.addingLate", "Level.magna_cachedEntity", "Level.puzzleslib$activeExplosion",
            "ServerLevel.leavesbegone$leavesWereNotRandomlyTicking");
    private static final Set<String> WINDOW = Set.of("Level.port_lib$freshBlockEntities",
            "Level.port_lib$pendingFreshBlockEntities", "ServerLevel.leavesbegone$randomBlockTicks");
    private static final Set<String> SAFE = Set.of("MinecraftServer.xaeroMinimapServerData",
            "MinecraftServer.xaeroWorldMapServerData", "ServerChunkCache.cachedChunkList",
            "ServerChunkCache.time", "RecipeManager.fabric$id", "ServerChunkCache.cacheKeys",
            "ServerChunkCache.cacheChunks", "ServerLevel.mfix$strongholdCache",
            "ServerLevel.randomPosInChunkCachedPos", "WorldBorder.worldBorderListenerOnceMulti");

    public static Action field(String key) {
        if (SCRATCH.contains(key)) return Action.COPY;
        if (WINDOW.contains(key)) return Action.WINDOW;
        if (SAFE.contains(key)) return Action.PASS;
        return Action.LANE;
    }

    public static Action entry(int check, String key) {
        if (check == 1) {
            if (key.startsWith("me/jellysquid/mods/lithium/") && (key.contains(".iterateEntitiesChunkAware(")
                    || key.contains(".shouldTickBlockPosFilterNull("))) return Action.PASS;
            if (key.contains(".port_lib$pendingBlockEntities(") || key.contains(".port_lib$onBlockEntitiesLoad(")
                    || key.contains(".leavesbegone$tick(") || key.startsWith("net/blay09/mods/balm/mixin/LevelMixin.tickBlockEntities("))
                return Action.WINDOW;
        }
        if (check == 3 && (key.startsWith("kotlinx/coroutines/") || key.startsWith("kotlin/reflect/")
                || key.startsWith("xaero/map/cache/BlockStateShortShapeCache.supplyForIOThread("))) return Action.PASS;
        return check == 5 ? Action.LANE : Action.LOCAL;
    }
}
