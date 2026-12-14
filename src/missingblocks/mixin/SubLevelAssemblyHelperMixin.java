package missingblocks.mixin;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import missingblocks.AssemblyWatcher;
import missingblocks.MoveGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SubLevelAssemblyHelper.class, remap = false)
public class SubLevelAssemblyHelperMixin {
    @Inject(method = "moveBlocks", at = @At("HEAD"))
    private static void missingblocks$capture(ServerLevel level, SubLevelAssemblyHelper.AssemblyTransform transform,
                                              Iterable<BlockPos> blocks, CallbackInfo ci) {
        AssemblyWatcher.capture(level, transform, blocks);
    }

    @Inject(method = "moveBlocks", at = @At(value = "INVOKE", ordinal = 1,
            target = "Ldev/ryanhcode/sable/platform/SableAssemblyPlatform;setIgnoreOnPlace(Lnet/minecraft/world/level/Level;Z)V"))
    private static void missingblocks$allPlaced(ServerLevel level, SubLevelAssemblyHelper.AssemblyTransform transform,
                                                Iterable<BlockPos> blocks, CallbackInfo ci) {
        MoveGuard.allPlaced();
    }

    @Inject(method = "moveBlocks", at = @At("RETURN"))
    private static void missingblocks$finished(ServerLevel level, SubLevelAssemblyHelper.AssemblyTransform transform,
                                               Iterable<BlockPos> blocks, CallbackInfo ci) {
        MoveGuard.end();
    }
}
