package rustcore;

import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

/** What a block state alone says about fluids. Same bits as settled.rs. Server thread only. */
final class StateFlags {
    static final int WATER = 1;
    static final int WATER_SOURCE = 2;
    static final int LAVA = 4;
    static final int LAVA_SOURCE = 8;
    static final int NO_HOLD = 16;
    static final int OPEN_WATER = 32;
    private static final byte MISSING = -1;

    // Filled on first use: asking every registered state would build all of ModernFix's lazy shape caches.
    private static final Reference2ByteOpenHashMap<BlockState> CACHE = new Reference2ByteOpenHashMap<>();

    static {
        CACHE.defaultReturnValue(MISSING);
    }

    private StateFlags() {}

    static void clear() {
        CACHE.clear();
    }

    static int of(BlockState state) {
        byte flags = CACHE.getByte(state);
        if (flags == MISSING) {
            flags = (byte) compute(state);
            CACHE.put(state, flags);
        }
        return flags;
    }

    private static int compute(BlockState state) {
        Block block = state.getBlock();
        FluidState fluidState = state.getFluidState();
        Fluid fluid = fluidState.getType();
        int flags = cannotHoldFluid(state, block) ? NO_HOLD : 0;
        if (fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER) {
            flags |= WATER;
            if (fluid == Fluids.WATER && fluidState.isSource()) flags |= WATER_SOURCE;
            if (block == Blocks.WATER || block == Blocks.KELP || block == Blocks.KELP_PLANT || block == Blocks.SEAGRASS
                || block == Blocks.TALL_SEAGRASS || block == Blocks.BUBBLE_COLUMN) flags |= OPEN_WATER;
        } else if (fluid == Fluids.LAVA || fluid == Fluids.FLOWING_LAVA) {
            flags |= LAVA;
            if (fluid == Fluids.LAVA && fluidState.isSource()) flags |= LAVA_SOURCE;
        }
        return flags;
    }

    /** FlowingFluid.canHoldFluid, limited to the answers that do not depend on the position. */
    private static boolean cannotHoldFluid(BlockState state, Block block) {
        if (block instanceof LiquidBlockContainer) return false;
        return block instanceof DoorBlock || state.is(BlockTags.SIGNS) || block == Blocks.LADDER || block == Blocks.SUGAR_CANE
            || block == Blocks.BUBBLE_COLUMN || block == Blocks.NETHER_PORTAL || block == Blocks.END_PORTAL
            || block == Blocks.END_GATEWAY || block == Blocks.STRUCTURE_VOID || state.blocksMotion();
    }
}
