package missingblocks;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;

/** Lays a Create belt between two spots the way the Mechanical Belt item does. */
final class Belts {
    private Belts() {}

    /** {@code wanted} is the belt block meant to be at {@code start}; it says which way the end shafts turn. */
    static void create(ServerLevel level, BlockPos start, BlockPos end, BlockState wanted) {
        if (ModList.get().isLoaded("create")) CreateSide.create(level, start, end, wanted);
    }

    private static final class CreateSide {
        static void create(ServerLevel level, BlockPos start, BlockPos end, BlockState wanted) {
            // A belt is laid between two shafts; when the whole build is new, put them there first.
            if (wanted != null && wanted.getBlock() instanceof com.simibubi.create.content.kinetics.base.IRotate rotate) {
                net.minecraft.core.Direction.Axis axis = rotate.getRotationAxis(wanted);
                BlockState shaft = net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse("create:shaft")).defaultBlockState()
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS, axis);
                for (BlockPos p : new BlockPos[] {start, end}) {
                    if (!level.getBlockState(p).hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)) {
                        level.setBlock(p, shaft, net.minecraft.world.level.block.Block.UPDATE_ALL);
                    }
                }
            }
            if (!level.getBlockState(start).hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)) return;
            com.simibubi.create.content.kinetics.belt.item.BeltConnectorItem.createBelts(level, start, end);
        }
    }
}
