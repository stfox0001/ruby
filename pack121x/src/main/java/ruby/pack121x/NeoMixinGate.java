package ruby.pack121x;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

public final class NeoMixinGate implements IMixinConfigPlugin {
    private static final Set<String> READY = ConcurrentHashMap.newKeySet();
    private IMixinConfigPlugin delegate;
    private String pkg;

    @Override
    public void onLoad(String mixinPackage) {
        pkg = mixinPackage.endsWith(".") ? mixinPackage.substring(0, mixinPackage.length() - 1) : mixinPackage;
        String root = "rustcore." + NeoVersion.TAG + ".mixin";
        if (!pkg.equals(root) && !pkg.startsWith(root + ".")) return;

        String resource = "META-INF/ruby/gates/" + pkg + ".plugin";
        try (var in = MixinService.getService().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Ruby: missing " + resource);
            String name = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!name.startsWith(pkg + ".")) throw new IllegalStateException("Ruby: wrong plugin for " + pkg);
            var plugin = MixinService.getService().getClassProvider().findClass(name, true)
                    .asSubclass(IMixinConfigPlugin.class).getConstructor().newInstance();
            plugin.onLoad(mixinPackage);
            delegate = plugin;
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("Ruby: cannot initialize " + pkg, e);
        }
    }

    static void requireReady(String tag) {
        String base = "rustcore." + tag + ".mixin";
        if (!READY.containsAll(List.of(base, base + ".cells", base + ".ordered")))
            throw new IllegalStateException("Ruby: selected mixin gates did not filter targets for " + tag);
    }

    @Override public String getRefMapperConfig() {
        return delegate == null ? null : delegate.getRefMapperConfig();
    }

    // Inactive configs can be scanned but never resolve targets or initialize their delegates.
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        if (delegate == null) return false;
        boolean enabled = delegate.shouldApplyMixin(target, mixin);
        READY.add(pkg);
        return enabled;
    }

    @Override public void acceptTargets(Set<String> mine, Set<String> others) {
        if (delegate != null) delegate.acceptTargets(mine, others);
    }

    // Do not supply declared mixins here: Mixin skips per-target plugin checks for this list.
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
