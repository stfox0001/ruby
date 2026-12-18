package rustcore.mixin.free;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Free;
import rustcore.free.FreeHolder;
import rustcore.free.FreeLevel;
import rustcore.free.Global;
import rustcore.free.Threads;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

/** Installs forwarding region hooks into ServerLevel: keeps global tick stages on the Server
 * thread and delegates entity, block, chunk, and block-event ticks to regions. */
@Mixin(ServerLevel.class)
abstract class ServerLevelMixin extends Level implements FreeHolder {

    /** Upgrades a STOP window to a full park before saving so no region is saved mid-tick. */
    @Inject(method = "save", at = @At("HEAD"))
    private void rustcore$fullParkForLevelSave(net.minecraft.util.ProgressListener progress, boolean flush, boolean skip, CallbackInfo ci) {
        Global.fullParkNow("save");
    }

    @Inject(method = "saveLevelData", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/DimensionDataStorage;save()V"))
    private void rustcore$levelData(CallbackInfo ci) {
        rustcore.free.AutosaveSpread.levelData(true);
    }

    @Inject(method = "saveLevelData", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/DimensionDataStorage;save()V", shift = At.Shift.AFTER))
    private void rustcore$levelDataDone(CallbackInfo ci) {
        rustcore.free.AutosaveSpread.levelData(false);
    }

    @Unique
    private FreeLevel rustcore$free;

    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, Supplier<ProfilerFiller> profiler, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, profiler, client, debug, seed, updates);
    }

    @Shadow
    private boolean isPositionTickingWithEntitiesLoaded(long pos) {
        throw new AssertionError();
    }

    @Inject(method = "onBlockStateChange", at = @At("HEAD"))
    private void rustcore$poiBegin(BlockPos pos, net.minecraft.world.level.block.state.BlockState before, net.minecraft.world.level.block.state.BlockState after, CallbackInfo ci) {
        if (rustcore$free != null && Global.THREADS) Threads.poiBegin(rustcore$free, pos.getX(), pos.getZ());
    }

    @Inject(method = "onBlockStateChange", at = @At("RETURN"))
    private void rustcore$poiEnd(BlockPos pos, net.minecraft.world.level.block.state.BlockState before, net.minecraft.world.level.block.state.BlockState after, CallbackInfo ci) {
        if (rustcore$free != null && Global.THREADS) Threads.poiEnd();
    }

    @Override
    public FreeLevel rustcore$free() {
        return rustcore$free;
    }

    /** Installs regions immediately if approved, or passthrough wrappers while verdict is pending/LAN. */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void rustcore$makeRegions(CallbackInfo ci) {
        if (isDebug() || !("turn".equals(Free.MODE) || Global.WINDOW)) return;
        ServerLevel self = (ServerLevel) (Object) this;
        // Avoid enum switch to prevent a synthetic class next to the mixin.
        Global.Verdict v = Global.atLevelMade(self);
        if (v == Global.Verdict.YES) {
            FreeLevel fl = rustcore$newFree();
            rustcore$install(fl);
            if (Global.THREADS) fl.installSafeMaps();
            Global.installedAtMade(self);
        } else if (v == Global.Verdict.PENDING || v == Global.Verdict.LAN) {
            FreeLevel.passthrough(self);
        }
    }

    @Override
    public FreeLevel rustcore$newFree() {
        return new FreeLevel((ServerLevel) (Object) this, p -> isPositionTickingWithEntitiesLoaded(p), ((FreeLevelAccess) this).rustcore$neighbors());
    }

    @Override
    public void rustcore$install(FreeLevel fl) {
        FreeLevelAccess level = (FreeLevelAccess) this;
        FreeServerLevelAccess access = (FreeServerLevelAccess) this;
        access.rustcore$setBlockTicks(fl.blockTicks);
        access.rustcore$setFluidTicks(fl.fluidTicks);
        access.rustcore$setTickList(fl.tickList);
        level.rustcore$setRandom(fl.random);
        level.rustcore$setNeighbors(fl.neighbors);
        rustcore$free = fl;
    }

    /** On a region thread, recompute paths only for own mobs to avoid shared navigation flags. */
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockUpdated(BlockPos pos, net.minecraft.world.level.block.state.BlockState before, net.minecraft.world.level.block.state.BlockState after, int flags, CallbackInfo ci) {
        if (rustcore$free == null || !rustcore.free.Navigating.onlyOwn()) return;
        if (Threads.onRegionThread()) Threads.cellHold(rustcore.region.Why.BLOCK);
        ServerLevel self = (ServerLevel) (Object) this;
        self.getChunkSource().blockChanged(pos);
        self.getPathTypeCache().invalidate(pos);
        net.minecraft.world.phys.shapes.VoxelShape a = before.getCollisionShape(self, pos), b = after.getCollisionShape(self, pos);
        if (net.minecraft.world.phys.shapes.Shapes.joinIsNotEmpty(a, b, net.minecraft.world.phys.shapes.BooleanOp.NOT_SAME)) {
            java.util.List<net.minecraft.world.entity.ai.navigation.PathNavigation> list = rustcore.free.Navigating.affected(((FreeServerLevelAccess) this).rustcore$navigatingMobs(), pos, rustcore.free.Navigating.zone(rustcore$free, pos));
            for (net.minecraft.world.entity.ai.navigation.PathNavigation nav : list) nav.recomputePath();
        }
        ci.cancel();
    }

    /** Enters the destination region before adding an entity from a region thread. */
    @Inject(method = "addEntity", at = @At("HEAD"), cancellable = true)
    private void rustcore$addEntity(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (rustcore.free.Contain.handOff((ServerLevel) (Object) this, entity)) {
            cir.setReturnValue(true);
            return;
        }
        if (rustcore$free != null) Threads.touch(this, entity.getBlockX(), entity.getBlockZ());
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void rustcore$tickStart(BooleanSupplier haveTime, CallbackInfo ci) {
        if (rustcore.free.Global.reportOn()) rustcore.free.Global.windowMark(rustcore.free.Global.MARK_LEVEL_EVENTS);
        if (rustcore$free == null) return;
        rustcore$free.phaseRan = false;
        if (Global.WINDOW) {
            if (rustcore$free.synchronizedTicks()) rustcore$free.beginLevel();
            rustcore$free.windowEntities = false;
            rustcore$free.windowStamp = getServer().getTickCount();
        }
    }

    @Inject(method = "tick", at = @At("RETURN"), require = 0)
    private void rustcore$tickDone(BooleanSupplier haveTime, CallbackInfo ci) {
        if (rustcore.free.Global.reportOn()) rustcore.free.Global.windowMark(rustcore.free.Global.MARK_LEVEL_TICK);
    }

    /** Wraps the tick profiler so region threads no-op while Server thread delegates to vanilla. */
    @org.spongepowered.asm.mixin.injection.ModifyVariable(method = "tick", at = @At("STORE"), ordinal = 0)
    private ProfilerFiller rustcore$tickProfiler(ProfilerFiller p) {
        return rustcore$free != null && Global.THREADS ? rustcore.free.RegionProfiler.of(p) : p;
    }

    /** Lockstep runs the full chunk cache tick inside the parked window; free mode runs custom spawners. */
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;tick(Ljava/util/function/BooleanSupplier;Z)V"))
    private void rustcore$chunkSource(ServerChunkCache cache, BooleanSupplier haveTime, boolean tickChunks) {
        if (rustcore$free != null && Global.WINDOW) {
            if (rustcore$free.synchronizedTicks()) {
                cache.tick(haveTime, tickChunks);
                return;
            }
            if (getGameRules().getBoolean(GameRules.RULE_DOMOBSPAWNING) && rustcore$free.runsNormally()) {
                ChunkCacheAccess ca = (ChunkCacheAccess) cache;
                ((ServerLevel) (Object) this).tickCustomSpawners(ca.rustcore$spawnEnemies(), ca.rustcore$spawnFriendlies());
            }
            return;
        }
        if (rustcore$free != null && tickChunks) rustcore$free.deferredCacheTick(haveTime);
        else cache.tick(haveTime, tickChunks);
    }

    // Keep tick()'s call site for mods; RegionTick drains block events after activation.
    @Inject(method = "runBlockEvents", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockEvents(CallbackInfo ci) {
        if (rustcore$free != null) ci.cancel();
    }

    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"))
    private void rustcore$entities(EntityTickList list, Consumer<Entity> tick) {
        if (rustcore$free == null) list.forEach(tick);
        else if (Global.WINDOW) rustcore$free.windowEntities(tick);
        else rustcore$free.phase(tick, true);
    }

    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;tickBlockEntities()V"))
    private void rustcore$blockEntities(ServerLevel self) {
        // Vanilla ticker lists are emptied at activation; run only level-level mod callbacks here.
        if (rustcore$free == null || rustcore.free.ModLanes.levelCallbacks()) tickBlockEntities();
    }

    /** Ensures regions still tick when vanilla skips the entity walk on empty levels. */
    @Inject(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;tick()V"))
    private void rustcore$withoutEntities(BooleanSupplier haveTime, CallbackInfo ci) {
        if (rustcore$free != null && !Global.WINDOW && !rustcore$free.phaseRan) rustcore$free.phase(null, false);
    }

    /** Defers entity management to the chunk phase in free/window mode. */
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;tick()V"))
    private void rustcore$entityManagement(PersistentEntitySectionManager<Entity> manager) {
        if (rustcore$free == null || !Global.WINDOW) manager.tick();
        else if (rustcore$free.synchronizedTicks()) {
            rustcore$free.tickLevel();
            manager.tick();
        }
    }

    @Inject(method = "blockEvent", at = @At("HEAD"), cancellable = true)
    private void rustcore$blockEvent(BlockPos pos, Block block, int a, int b, CallbackInfo ci) {
        if (rustcore$free == null) return;
        rustcore$free.blockEvent(new BlockEventData(pos, block, a, b));
        ci.cancel();
    }

    @Inject(method = "isHandlingTick", at = @At("HEAD"), cancellable = true)
    private void rustcore$handlingTick(CallbackInfoReturnable<Boolean> cir) {
        if (rustcore$free == null) return;
        Boolean own = rustcore$free.handlingTick();
        if (own != null) cir.setReturnValue(own);
    }

    /** Marks vanilla's +1 game-time tick so region clocks do not treat it as a time jump. */
    @Inject(method = "tickTime", at = @At("HEAD"))
    private void rustcore$ownStepBegin(CallbackInfo ci) {
        rustcore.free.GameJump.ownStep(true);
    }

    @Inject(method = "tickTime", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/ServerLevelData;setGameTime(J)V", shift = At.Shift.AFTER), require = 0)
    private void rustcore$ownStepDone(CallbackInfo ci) {
        rustcore.free.GameJump.ownStep(false);
    }

    @Inject(method = "tickTime", at = @At("RETURN"))
    private void rustcore$ownStepEnd(CallbackInfo ci) {
        rustcore.free.GameJump.ownStep(false);
    }

    @Inject(method = "unload", at = @At("TAIL"))
    private void rustcore$unloaded(LevelChunk chunk, CallbackInfo ci) {
        if (rustcore$free != null) rustcore$free.chunkUnloaded(chunk);
    }
}
