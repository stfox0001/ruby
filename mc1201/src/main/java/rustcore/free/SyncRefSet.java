package rustcore.free;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Collection;
import java.util.function.Consumer;

/**
 * Optimisation plan item 5: the type of the field Canary / Radium / Lithium add to ServerLevel for their inactive navigations
 * (activeNavigations), made safe for region threads. Mobs register and unregister their navigation on their own region thread, so
 * several threads change it at once; the walk (sendBlockUpdated on the Server thread, in the window) gets a copy taken under the lock.
 * Same content and order as the plain set.
 */
public final class SyncRefSet<K> extends ReferenceOpenHashSet<K> {
    SyncRefSet(Collection<? extends K> from) {
        super();
        synchronized (this) {
            for (K k : from) super.add(k);
        }
    }

    @Override
    public synchronized boolean add(K k) {
        return super.add(k);
    }

    @Override
    public synchronized boolean remove(Object k) {
        return super.remove(k);
    }

    @Override
    public synchronized boolean contains(Object k) {
        return super.contains(k);
    }

    @Override
    public synchronized int size() {
        return super.size();
    }

    @Override
    public synchronized boolean isEmpty() {
        return super.isEmpty();
    }

    @Override
    public synchronized void clear() {
        super.clear();
    }

    @Override
    public synchronized ObjectIterator<K> iterator() {
        ObjectArrayList<K> copy = new ObjectArrayList<>(super.size());
        for (ObjectIterator<K> it = super.iterator(); it.hasNext(); ) copy.add(it.next());
        return copy.iterator();
    }

    @Override
    public void forEach(Consumer<? super K> action) {
        iterator().forEachRemaining(action);
    }
}
