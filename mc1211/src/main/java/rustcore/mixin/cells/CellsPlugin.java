package rustcore.mixin.cells;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import rustcore.cells.Switch;
import rustcore.region.Hooks;

/** The hooks of the cells exist only with -Druby.cells=on and the barrier hooks (or free regions in mode free, see Hooks.CELLS_IN_FREE); the census also with -Druby.census=on. */
public final class CellsPlugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.contains(".Census")) return Switch.CENSUS;
        return Switch.ON && (Hooks.INSTALLED || Hooks.CELLS_IN_FREE) && Hooks.watch(mixin, target);
    }

    @Override
    public void acceptTargets(Set<String> mine, Set<String> others) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}

    @Override
    public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        Hooks.applied(mixin, target, node, info);
    }
}
