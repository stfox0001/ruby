package rustcore.free;

/** Added to FlowingFluid (rustcore.mixin.free.FluidShapeMixin): its shape cache becomes concurrent when free regions start. */
public interface SafeShapes {
    void rustcore$makeSafe();
}
