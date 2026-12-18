package rustcore.mixin;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import rustcore.Mode;
import rustcore.region.Hooks;

/** Mixin config plugin: gates shadow, region, and mod-compat mixins and applies post-mixin bytecode transforms. */
public final class Plugin implements IMixinConfigPlugin {
    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        // Hooks of the free regions exist in free mode (the default), and then the barrier hooks do not (Hooks.INSTALLED is false).
        // The adapters for optimisation mods (free.optimod, @Pseudo) target classes of other mods: they are expected like the other free
        // hooks, and an absent target is skipped only while the mod that owns it is not loaded (Hooks.PSEUDO_OWNERS).
        if (Hooks.INSTALLED && mixin.endsWith(".mixin.free.PathTypeCacheMixin")) {
            Hooks.expect(mixin, target);
            return true;
        }
        if (mixin.contains(".mixin.free.")) {
            if (!rustcore.free.Free.ON) return false;
            Hooks.expect(mixin, target);
            return true;
        }
        // Disabled so its getNearestEntity override never masks other mods' EntityGetter changes.
        if (mixin.endsWith(".mixin.ServerLevelMixin")) return false;
        // Skip when C2ME is present, since C2ME @Overwrites ChunkStatus.generate and Steps defers to it.
        if (mixin.endsWith(".mixin.ChunkStatusMixin") && hasResource("com/ishland/c2me/threading/worldgen/mixin/MixinChunkStatus.class")) return false;
        return Hooks.use(mixin, target) && (Mode.CURRENT == Mode.SHADOW || !mixin.contains(".Shadow"));
    }

    private static boolean hasResource(String resource) {
        ClassLoader[] loaders = {Plugin.class.getClassLoader(), Thread.currentThread().getContextClassLoader()};
        for (ClassLoader l : loaders) if (l != null && l.getResource(resource) != null) return true;
        try {
            org.spongepowered.asm.service.MixinService.getService().getBytecodeProvider()
                .getClassNode(resource.substring(0, resource.length() - 6).replace('/', '.'), false);
            return true;
        } catch (Throwable e) {
            return false;
        }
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
        // Apply post-mixin thread-safety transforms (Fabric API sync, ServerCore counter rewrite, Ingredient sync) and spawn audit.
        String module = rustcore.free.FabricApiSync.module(mixin);
        if (module != null) Hooks.synced(mixin, target, module, rustcore.free.FabricApiSync.apply(mixin, node));
        if (mixin.endsWith(".mixin.free.NavigationsMixin")) {
            int n = rustcore.free.IceAndSnowRewrite.rewrite(node);
            if (n > 0) org.slf4j.LoggerFactory.getLogger("ruby").info("[free] ServerCore's ice-and-snow counter made per region ({} accesses in {})", n, target);
        }
        if (mixin.endsWith(".mixin.free.IngredientMixin")) for (var m : node.methods)
            if (m.desc.equals("()Lit/unimi/dsi/fastutil/ints/IntList;")) m.access |= org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED;
        if (mixin.contains(".mixin.free.")) rustcore.free.SpawnAudit.applied(mixin, node);
    }
}
