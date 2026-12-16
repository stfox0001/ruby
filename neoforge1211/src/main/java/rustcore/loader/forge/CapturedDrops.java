package rustcore.loader.forge;

import java.util.List;
import net.minecraft.world.entity.item.ItemEntity;

/**
 * NeoForge 1.21.1 holds the drops of Block.dropResources in one static field, Block.capturedDrops ("must only be called on the server
 * thread"). Regions break blocks on several threads at once, so each thread keeps its own list here (rustcore.mixin.forge.CapturedDropsMixin).
 * On one thread this is exactly the field: begin sets it, popResource adds to it, stop reads and clears it.
 */
public final class CapturedDrops {
    private static final ThreadLocal<List<ItemEntity>> DROPS = new ThreadLocal<>();

    private CapturedDrops() {}

    public static List<ItemEntity> get() {
        return DROPS.get();
    }

    public static void set(List<ItemEntity> drops) {
        if (drops == null) DROPS.remove();
        else DROPS.set(drops);
    }
}
