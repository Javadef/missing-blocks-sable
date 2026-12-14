package missingblocks.mixin;

import missingblocks.MoveGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = BlockBehaviour.BlockStateBase.class, remap = false)
public class BlockStateBaseMixin {
    @Inject(method = "handleNeighborChanged", at = @At("HEAD"), cancellable = true)
    private void missingblocks$holdUpdate(Level level, BlockPos pos, Block block, BlockPos from, boolean moving, CallbackInfo ci) {
        if (MoveGuard.inTransit(pos)) ci.cancel();
    }

    @Inject(method = "updateShape", at = @At("HEAD"), cancellable = true)
    private void missingblocks$holdShape(Direction direction, BlockState neighbor, LevelAccessor level, BlockPos pos,
                                         BlockPos neighborPos, CallbackInfoReturnable<BlockState> cir) {
        if (MoveGuard.inTransit(pos)) cir.setReturnValue((BlockState) (Object) this);
    }
}
