package rustcore.free;

import rustcore.scan.ScanPolicy;
import static rustcore.scan.ScanPolicy.Action.*;
import static rustcore.free.ModelTest.check;

final class ScanPolicyTest {
    static void run() {
        for (String key : new String[] {"ServerLevel.supplementaries$redirectLevelEvents",
                "ServerLevel.supplementaries$redirectedEntityPos", "ServerLevel.addingLate",
                "Level.magna_cachedEntity", "Level.puzzleslib$activeExplosion",
                "ServerLevel.leavesbegone$leavesWereNotRandomlyTicking"})
            check(ScanPolicy.field(key) == COPY, key);
        for (String key : new String[] {"ServerLevel.scheduledTasks", "ServerLevel.warned", "ServerLevel.cachedChunkLoaderState",
                "Level.port_lib$modifiedStates", "ServerLevel.cynosure$updateListeners", "ServerLevel.xaero_OPAC_forceloadTickets",
                "ServerLevel.aquamirae$subPartEntities", "Other.addingLate"})
            check(ScanPolicy.field(key) == LANE, key);
        for (String key : new String[] {"Level.port_lib$freshBlockEntities", "Level.port_lib$pendingFreshBlockEntities",
                "ServerLevel.leavesbegone$randomBlockTicks"})
            check(ScanPolicy.field(key) == WINDOW, key);
        check(ScanPolicy.field("RecipeManager.fabric$id") == PASS, "fabric id");
        check(ScanPolicy.entry(1, "example.Mixin.tick()V") == LOCAL, "unknown loop");
        check(ScanPolicy.entry(1, "fuzs/leavesbegone/mixin/ServerLevelMixin.leavesbegone$tick()V") == WINDOW, "leaves");
        check(ScanPolicy.entry(3, "kotlinx/coroutines/DispatchedTaskKt.dispatch()V") == PASS, "dispatch");
        check(ScanPolicy.entry(3, "appeng/util/Platform.assertServerThread()V") == LOCAL, "thread assertion");
        check(ScanPolicy.entry(5, "example.Cache.write()V") == LANE, "shared state");
        System.out.println("Scan policy test complete");
    }
}
