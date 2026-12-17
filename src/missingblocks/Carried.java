package missingblocks;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;

/**
 * Spots whose block is currently being carried by a Create contraption (an open door on a bearing, a piston
 * that is out, ...). Those blocks aren't missing: they come back when the contraption stops, so nothing may
 * be put in their place.
 */
public final class Carried {
    private Carried() {}

    public static Map<BlockPos, net.minecraft.world.level.block.state.BlockState> in(ServerLevel level, AABB area) {
        if (!ModList.get().isLoaded("create")) return Map.of();
        return CreateSide.in(level, area.inflate(64));
    }

    /** Separate class so Create's classes only load when Create is installed. */
    private static final class CreateSide {
        static Map<BlockPos, net.minecraft.world.level.block.state.BlockState> in(ServerLevel level, AABB area) {
            Map<BlockPos, net.minecraft.world.level.block.state.BlockState> spots = new HashMap<>();
            for (var entity : level.getEntitiesOfClass(com.simibubi.create.content.contraptions.AbstractContraptionEntity.class, area)) {
                var contraption = entity.getContraption();
                if (contraption == null || contraption.anchor == null) continue;
                contraption.getBlocks().forEach((local, info) -> spots.put(contraption.anchor.offset(local), info.state()));
            }
            return spots;
        }
    }
}
