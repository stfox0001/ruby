package rustcore.loader.forge;

import java.io.File;
import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.neoforge.common.world.chunk.ForcedChunkManager;

/** 在未套用 mixin 的 NeoForge 1.21.1 類別上核對平台判斷。 */
public final class ForgeParityTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        ForgePlatform platform = new ForgePlatform();
        check(platform.forcingTicket(TicketType.FORCED), "原版強制載入票");
        check(!platform.forcingTicket(TicketType.PLAYER), "玩家票");
        for (String name : new String[]{"BLOCK", "BLOCK_TICKING", "ENTITY", "ENTITY_TICKING"}) {
            var ticket = ForcedChunkManager.class.getDeclaredField(name);
            ticket.setAccessible(true);
            check(platform.forcingTicket((TicketType<?>) ticket.get(null)), name);
        }
        check(!platform.forcingTicket(TicketType.create("neoforge:other", Integer::compare)), "其他票");
        var join = PersistentEntitySectionManager.class.getDeclaredMethod("addEntityWithoutEvent", EntityAccess.class, boolean.class);
        check(join.getReturnType() == boolean.class, "實體加入方法簽章");

        // NeoForge 1.21.1 沒有 DummySavedData：缺檔在快取中保持 null，和原版相同，所以第一次讀取後就是唯讀。
        DimensionDataStorage storage = new DimensionDataStorage(new File("parity-empty"), null, (HolderLookup.Provider) null);
        var field = DimensionDataStorage.class.getDeclaredField("cache");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, SavedData> cache = (Map<String, SavedData>) field.get(storage);
        String key = "missing";
        SavedData.Factory<SavedData> factory = new SavedData.Factory<>(() -> null, (tag, registries) -> null);
        check(!platform.savedDataReadOnly(cache, key), "尚未載入");
        check(storage.get(factory, key) == null, "缺檔回傳 null");
        check(cache.containsKey(key) && cache.get(key) == null && platform.savedDataReadOnly(cache, key), "快取中的 null 不再改寫");
        check(storage.get(factory, key) == null && cache.get(key) == null, "缺檔仍回傳 null");
        System.out.println("NeoForge 快取、實體加入方法與強制載入票檢查通過");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
