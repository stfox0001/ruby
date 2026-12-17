package rustcore.free;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Offline tests of the optimisation-mod adapters, without a game (gradle :fabric1201:compatTest; exit code 0 only if all passed).
 *
 * <p>A7 / S1, ServerCore's {@code servercore$requiresBroadcast} (SafeMaps.broadcastSet, SyncRefSet): the field of the chunk cache is
 * replaced by a synchronized set with the same content in the same order, once; region threads add at once without losing or breaking
 * anything; the window's clear empties it; fields of another name, type or static ones are left alone.
 */
public final class CompatTest {
    private CompatTest() {}

    private static final List<String> FAILED = new ArrayList<>();

    private static void check(boolean ok, String what) {
        if (!ok) {
            FAILED.add(what);
            System.out.println("FAIL " + what);
        }
    }

    /** As ServerCore's ServerChunkCacheMixin: private final, made in the constructor with capacity 128. */
    static final class Cache {
        private final ReferenceLinkedOpenHashSet<Object> servercore$requiresBroadcast = new ReferenceLinkedOpenHashSet<>(128);

        Set<Object> set() {
            return servercore$requiresBroadcast;
        }
    }

    /** Subclass of a cache: the field is found on the superclass. */
    static final class SubCache extends Base {}

    static class Base {
        ReferenceLinkedOpenHashSet<Object> requiresBroadcast = new ReferenceLinkedOpenHashSet<>();
    }

    static final class NoField {
        final Set<Object> other = new ReferenceLinkedOpenHashSet<>();
    }

    static final class WrongType {
        final HashSet<Object> servercore$requiresBroadcast = new HashSet<>();
    }

    static final class StaticOnly {
        static ReferenceLinkedOpenHashSet<Object> servercore$requiresBroadcast = new ReferenceLinkedOpenHashSet<>();
    }

    public static void main(String[] args) throws Exception {
        blockEventHook();
        broadcastReplacement();
        broadcastConcurrent();
        broadcastLeftAlone();
        System.out.println(FAILED.isEmpty() ? "ALL PASSED" : "FAILED " + FAILED);
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }

    /** A conditional redirect in tick must be free to call or skip the vanilla drain. */
    private static void blockEventHook() throws ReflectiveOperationException {
        Class<?> mixin = Class.forName("rustcore.mixin.free.ServerLevelMixin", false, CompatTest.class.getClassLoader());
        Inject hook = mixin.getDeclaredMethod("rustcore$blockEvents", CallbackInfo.class).getAnnotation(Inject.class);
        check(hook != null && hook.cancellable() && List.of(hook.method()).equals(List.of("runBlockEvents"))
                && hook.at().length == 1 && hook.at()[0].value().equals("HEAD"),
                "block events must be cancellable at runBlockEvents entry");
        for (var method : mixin.getDeclaredMethods()) {
            Redirect redirect = method.getAnnotation(Redirect.class);
            if (redirect == null) continue;
            for (var at : redirect.at()) {
                check(!at.target().endsWith(";runBlockEvents()V"), "must not exclusively redirect runBlockEvents call site " + method.getName());
            }
        }
    }

    private static void broadcastReplacement() {
        Cache cache = new Cache();
        Object[] holders = new Object[50];
        for (int i = 0; i < holders.length; i++) {
            holders[i] = new Object();
            cache.set().add(holders[i]);
        }
        Set<?> was = cache.set();
        Set<?> got = SafeMaps.broadcastSet(cache, "test");
        check(got instanceof SafeMaps.SyncRefSet, "broadcast: replacement is a SyncRefSet, got " + (got == null ? null : got.getClass()));
        check(cache.set() == got && got != was, "broadcast: the field holds the replacement");
        check(got instanceof ReferenceLinkedOpenHashSet, "broadcast: replacement has ServerCore's field type");
        int i = 0;
        boolean order = got.size() == holders.length;
        for (Object o : got) order &= i < holders.length && o == holders[i++];
        check(order, "broadcast: same content in the same order");
        check(SafeMaps.broadcastSet(cache, "test") == got, "broadcast: a second call keeps the replacement");
        // Insertion order after the copy, a duplicate add, remove, contains, clear (the window), add after clear.
        Object late = new Object();
        check(cache.set().add(late) && !cache.set().add(late), "broadcast: add and duplicate add");
        Object last = null;
        for (Object o : cache.set()) last = o;
        check(last == late, "broadcast: a new holder goes last");
        check(cache.set().contains(holders[3]) && cache.set().remove(holders[3]) && !cache.set().contains(holders[3]), "broadcast: remove");
        got.clear();
        check(got.isEmpty() && got.size() == 0, "broadcast: clear empties it");
        check(cache.set().add(holders[0]) && got.size() == 1, "broadcast: add after clear");

        SubCache sub = new SubCache();
        Object h = new Object();
        sub.requiresBroadcast.add(h);
        Set<?> s = SafeMaps.broadcastSet(sub, "test");
        check(s instanceof SafeMaps.SyncRefSet && sub.requiresBroadcast == s && s.contains(h), "broadcast: field of a superclass replaced");
    }

    /** Region threads add at once (ChunkHolder.blockChanged / sectionLightChanged): nothing lost, no duplicates, set still sound. */
    private static void broadcastConcurrent() throws InterruptedException {
        Cache cache = new Cache();
        Set<?> set = SafeMaps.broadcastSet(cache, "test");
        int threads = 8, each = 20_000;
        Object[] shared = new Object[1000];
        for (int i = 0; i < shared.length; i++) shared[i] = new Object();
        Object[][] own = new Object[threads][each];
        for (Object[] row : own) for (int i = 0; i < each; i++) row[i] = new Object();
        for (int round = 0; round < 5; round++) {
            set.clear();
            Thread[] ts = new Thread[threads];
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            Throwable[] failed = new Throwable[1];
            for (int t = 0; t < threads; t++) {
                Object[] row = own[t];
                ts[t] = new Thread(() -> {
                    try {
                        go.await();
                        for (int i = 0; i < each; i++) {
                            cache.set().add(row[i]);
                            cache.set().add(shared[i % shared.length]);
                        }
                    } catch (Throwable e) {
                        synchronized (failed) {
                            failed[0] = e;
                        }
                    }
                });
                ts[t].start();
            }
            go.countDown();
            for (Thread t : ts) t.join();
            check(failed[0] == null, "broadcast concurrent: a thread failed: " + failed[0]);
            check(set.size() == threads * each + shared.length, "broadcast concurrent: size " + set.size() + ", expected " + (threads * each + shared.length));
            boolean all = true;
            for (Object[] row : own) for (Object o : row) all &= set.contains(o);
            for (Object o : shared) all &= set.contains(o);
            check(all, "broadcast concurrent: every added holder is in the set");
            int seen = 0;
            for (Object o : set) seen++;
            check(seen == set.size(), "broadcast concurrent: iteration sees " + seen + " of " + set.size());
        }
    }

    private static void broadcastLeftAlone() {
        NoField a = new NoField();
        check(SafeMaps.broadcastSet(a, "test") == null, "broadcast: no field, nothing replaced");
        WrongType b = new WrongType();
        HashSet<Object> before = b.servercore$requiresBroadcast;
        check(SafeMaps.broadcastSet(b, "test") == null && b.servercore$requiresBroadcast == before, "broadcast: field of another type left alone");
        ReferenceLinkedOpenHashSet<Object> st = StaticOnly.servercore$requiresBroadcast;
        check(SafeMaps.broadcastSet(new StaticOnly(), "test") == null && StaticOnly.servercore$requiresBroadcast == st, "broadcast: static field left alone");
    }
}
