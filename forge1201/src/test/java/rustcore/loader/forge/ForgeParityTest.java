package rustcore.loader.forge;

import java.io.File;
import java.util.Map;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraftforge.common.util.DummySavedData;
import net.minecraftforge.common.world.ForgeChunkManager;

/** 在未套用 mixin 的 Forge 類別上核對平台判斷。 */
public final class ForgeParityTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        ForgePlatform platform = new ForgePlatform();
        check(platform.forcingTicket(TicketType.FORCED), "原版強制載入票");
        check(!platform.forcingTicket(TicketType.PLAYER), "玩家票");
        for (String name : new String[]{"BLOCK", "BLOCK_TICKING", "ENTITY", "ENTITY_TICKING"}) {
            var ticket = ForgeChunkManager.class.getDeclaredField(name);
            ticket.setAccessible(true);
            check(platform.forcingTicket((TicketType<?>) ticket.get(null)), name);
        }
        check(!platform.forcingTicket(TicketType.create("forge:other", Integer::compare)), "其他票");
        var join = PersistentEntitySectionManager.class.getDeclaredMethod("addEntityWithoutEvent", EntityAccess.class, boolean.class);
        check(join.getReturnType() == boolean.class, "實體加入方法簽章");

        DimensionDataStorage storage = new DimensionDataStorage(new File("parity-empty"), null);
        var field = DimensionDataStorage.class.getDeclaredField("cache");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, SavedData> cache = (Map<String, SavedData>) field.get(storage);
        String key = "missing";
        check(!platform.savedDataReadOnly(cache, key), "尚未載入");
        storage.get(tag -> null, key);
        check(cache.containsKey(key) && !platform.savedDataReadOnly(cache, key), "快取中的 null 仍會被改寫");
        storage.get(tag -> null, key);
        check(cache.get(key) == DummySavedData.DUMMY && platform.savedDataReadOnly(cache, key), "缺檔標記可重複讀取");
        check(storage.get(tag -> null, key) == null, "缺檔仍回傳 null");
        System.out.println("Forge 快取、實體加入方法與強制載入票檢查通過");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
