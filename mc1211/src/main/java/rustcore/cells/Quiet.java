package rustcore.cells;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.function.BiConsumer;
import net.minecraft.world.entity.Entity;

/** Which entity classes keep dynamic game event listeners (allay, warden and mod entities like them). Their section moves always stop. */
public final class Quiet {
    private static final ClassValue<Boolean> LISTENS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            // Entity's own method is empty. Names are obfuscated in production, so look for its shape: void (BiConsumer).
            for (Class<?> c = type; c != null && c != Entity.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class || m.getParameterCount() != 1) continue;
                    if (m.getParameterTypes()[0] == BiConsumer.class) return true;
                }
            }
            return false;
        }
    };

    private Quiet() {}

    public static boolean listens(Class<?> type) {
        return LISTENS.get(type);
    }
}
