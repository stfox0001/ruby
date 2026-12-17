package rustcore.mods;

/** Whether a handler of a wire network ticks (Immersive Engineering's IWorldTickable). */
public final class WireTick {
    private static final ClassValue<Boolean> TICKS = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) if (has(c)) return true;
            return false;
        }
    };

    private static boolean has(Class<?> c) {
        for (Class<?> i : c.getInterfaces())
            if (i.getName().equals("blusunrize.immersiveengineering.api.wires.localhandlers.IWorldTickable") || has(i)) return true;
        return false;
    }

    public static boolean ticks(Object handler) {
        return handler != null && TICKS.get(handler.getClass());
    }

    private WireTick() {}
}
