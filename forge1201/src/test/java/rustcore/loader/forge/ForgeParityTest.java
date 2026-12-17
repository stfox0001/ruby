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

/** Verify platform checks against unmixed Forge classes. */
public final class ForgeParityTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        ForgePlatform platform = new ForgePlatform();
        check(platform.forcingTicket(TicketType.FORCED), "vanilla forced ticket");
        check(!platform.forcingTicket(TicketType.PLAYER), "player ticket");
        for (String name : new String[]{"BLOCK", "BLOCK_TICKING", "ENTITY", "ENTITY_TICKING"}) {
            var ticket = ForgeChunkManager.class.getDeclaredField(name);
            ticket.setAccessible(true);
            check(platform.forcingTicket((TicketType<?>) ticket.get(null)), name);
        }
        check(!platform.forcingTicket(TicketType.create("forge:other", Integer::compare)), "other ticket");
        var join = PersistentEntitySectionManager.class.getDeclaredMethod("addEntityWithoutEvent", EntityAccess.class, boolean.class);
        check(join.getReturnType() == boolean.class, "entity join method signature");

        DimensionDataStorage storage = new DimensionDataStorage(new File("parity-empty"), null, net.minecraft.core.RegistryAccess.EMPTY);
        var field = DimensionDataStorage.class.getDeclaredField("cache");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, SavedData> cache = (Map<String, SavedData>) field.get(storage);
        String key = "missing";
        var factory = new SavedData.Factory<SavedData>(() -> null, (tag, registries) -> null, null);
        check(!platform.savedDataReadOnly(cache, key), "not loaded yet");
        storage.get(factory, key);
        check(cache.containsKey(key) && !platform.savedDataReadOnly(cache, key), "cached null will still be overwritten");
        storage.get(factory, key);
        check(cache.get(key) == DummySavedData.DUMMY && platform.savedDataReadOnly(cache, key), "missing-file sentinel can be read repeatedly");
        check(storage.get(factory, key) == null, "missing file still returns null");
        System.out.println("Forge cache, entity join method, and forced ticket checks passed");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
