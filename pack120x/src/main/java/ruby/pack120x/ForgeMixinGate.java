package ruby.pack120x;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.spongepowered.asm.mixin.transformer.Config;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

public final class ForgeMixinGate implements IMixinConfigPlugin {
    private IMixinConfigPlugin delegate;
    private static final Set<String> READY = ConcurrentHashMap.newKeySet();
    private String refmap;

    @Override
    public void onLoad(String mixinPackage) {
        String pkg = mixinPackage.endsWith(".") ? mixinPackage.substring(0, mixinPackage.length() - 1) : mixinPackage;
        String tag = ForgeVersion.tag();
        String base = "rustcore." + tag + ".mixin";
        if (!pkg.equals(base) && !pkg.startsWith(base + ".")) return;

        String resource = "META-INF/ruby/gates/" + pkg + ".mixins";
        try (var in = MixinService.getService().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Missing " + resource);
            var lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            refmap = lines.get(0);
            delegate = MixinService.getService().getClassProvider().findClass(lines.get(1), true)
                    .asSubclass(IMixinConfigPlugin.class).getConstructor().newInstance();
            delegate.onLoad(mixinPackage);
            enableDeclaredList(pkg, List.copyOf(lines.subList(2, lines.size())));
            READY.add(pkg);
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: could not prepare " + pkg, e);
        }
    }

    // Dynamic getMixins() bypasses shouldApplyMixin in Mixin 0.8.x.
    // Populate the selected config's ordinary list before Mixin prepares it.
    private void enableDeclaredList(String pkg, List<String> active) throws ReflectiveOperationException {
        var cache = Config.class.getDeclaredField("allConfigs");
        if (!cache.trySetAccessible()) throw new IllegalStateException("Ruby: Mixin config cache is not accessible");
        var configs = (java.util.Map<?, ?>) cache.get(null);
        var handle = (Config) configs.get(pkg + ".json");
        if (handle == null || handle.getConfig().getPlugin() != this)
            throw new IllegalStateException("Ruby: wrong Mixin config handle for " + pkg);
        var config = handle.getConfig();
        var declared = config.getClass().getDeclaredField("mixinClasses");
        if (!declared.trySetAccessible()) throw new IllegalStateException("Ruby: Mixin declaration list is not accessible");
        if (!(declared.get(config) instanceof List<?> old) || !old.isEmpty() || active.isEmpty())
            throw new IllegalStateException("Ruby: unexpected initial mixin list for " + pkg);
        declared.set(config, active);
    }

    static void requireReady(String tag) {
        String pkg = "rustcore." + tag + ".mixin";
        if (!READY.containsAll(List.of(pkg, pkg + ".cells", pkg + ".ordered")))
            throw new IllegalStateException("Ruby: one or more selected Forge mixin configs did not prepare: " + tag);
    }

    @Override public String getRefMapperConfig() { return refmap; }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return delegate != null && delegate.shouldApplyMixin(target, mixin);
    }

    @Override public void acceptTargets(Set<String> mine, Set<String> others) {
        if (delegate != null) delegate.acceptTargets(mine, others);
    }

    @Override public List<String> getMixins() {
        return delegate == null ? null : delegate.getMixins();
    }

    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        if (delegate != null) delegate.preApply(target, node, mixin, info);
    }

    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        if (delegate != null) delegate.postApply(target, node, mixin, info);
    }
}
