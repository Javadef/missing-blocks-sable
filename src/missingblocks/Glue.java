package missingblocks;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;

/**
 * Create super glue from the schematic: it ties door panels and other moving parts to their bearing.
 * Glue that was scraped off comes back, turned and placed like the blocks.
 */
public final class Glue {
    private Glue() {}

    /** The schematic's super glue boxes, moved and turned the way its blocks were lined up. */
    public static List<AABB> boxes(CompoundTag schematic, Rotation rotation, BlockPos offset) {
        List<AABB> out = new ArrayList<>();
        for (Tag t : schematic.getList("entities", Tag.TAG_COMPOUND)) {
            CompoundTag e = (CompoundTag) t;
            CompoundTag nbt = e.getCompound("nbt");
            if (!"create:super_glue".equals(nbt.getString("id"))) continue;
            ListTag pos = e.getList("pos", Tag.TAG_DOUBLE), from = nbt.getList("From", Tag.TAG_DOUBLE), to = nbt.getList("To", Tag.TAG_DOUBLE);
            if (pos.size() != 3 || from.size() != 3 || to.size() != 3) continue;
            double[] a = new double[3], b = new double[3];
            for (int i = 0; i < 3; i++) {
                a[i] = pos.getDouble(i) + from.getDouble(i);
                b[i] = pos.getDouble(i) + to.getDouble(i);
            }
            double[] ra = turn(a, rotation, offset), rb = turn(b, rotation, offset);
            out.add(new AABB(ra[0], ra[1], ra[2], rb[0], rb[1], rb[2]));
        }
        return out;
    }

    /** A point turned like blocks are: a block's centre goes where the turned block's centre goes. */
    private static double[] turn(double[] p, Rotation rotation, BlockPos offset) {
        double x = p[0] - 0.5, z = p[2] - 0.5, rx, rz;
        switch (rotation) {
            case CLOCKWISE_90 -> { rx = -z; rz = x; }
            case CLOCKWISE_180 -> { rx = -x; rz = -z; }
            case COUNTERCLOCKWISE_90 -> { rx = z; rz = -x; }
            default -> { rx = x; rz = z; }
        }
        return new double[] {rx + 0.5 + offset.getX(), p[1] + offset.getY(), rz + 0.5 + offset.getZ()};
    }

    /** Puts back glue boxes that are gone. Returns how many were (or could be) put back. */
    public static int restore(ServerPlayer player, ServerLevel level, List<AABB> wanted, Collection<BlockPos> shipBlocks, boolean preview) {
        if (!ModList.get().isLoaded("create")) return 0;
        return CreateSide.restore(player, level, wanted, shipBlocks, preview);
    }

    /** Separate class so Create's classes only load when Create is installed. */
    private static final class CreateSide {
        static int restore(ServerPlayer player, ServerLevel level, List<AABB> wanted, Collection<BlockPos> shipBlocks, boolean preview) {
            AABB area = null;
            for (BlockPos p : shipBlocks) area = area == null ? new AABB(p) : area.minmax(new AABB(p));
            Map<BlockPos, net.minecraft.world.level.block.state.BlockState> carried = area == null ? Map.of() : Carried.in(level, area);
            int missing = 0, moving = 0;
            for (AABB box : wanted) {
                if (!MissingData.isReadable(level, BlockPos.containing(box.getCenter()))) continue;
                boolean there = false;
                for (var glue : level.getEntitiesOfClass(com.simibubi.create.content.contraptions.glue.SuperGlueEntity.class, box.inflate(0.5))) {
                    AABB have = glue.getBoundingBox();
                    if (have.inflate(0.05).contains(box.getCenter()) && have.getXsize() + 0.1 >= box.getXsize()
                            && have.getYsize() + 0.1 >= box.getYsize() && have.getZsize() + 0.1 >= box.getZsize()) {
                        there = true;
                        break;
                    }
                }
                if (there) continue;
                // While the part it glues is moving, its glue travels inside it and comes back when it stops.
                boolean inMotion = false;
                for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
                        BlockPos.containing(box.maxX - 0.01, box.maxY - 0.01, box.maxZ - 0.01))) {
                    if (carried.containsKey(p)) { inMotion = true; break; }
                }
                if (inMotion) { moving++; continue; }
                missing++;
                if (!preview) level.addFreshEntity(new com.simibubi.create.content.contraptions.glue.SuperGlueEntity(level, box));
            }
            if (missing > 0) {
                String text = (preview ? "Can put back " : "Put back ") + missing + " super glue area(s) that hold doors and other moving parts together";
                player.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GREEN));
                Restore.LOGGER.info("{} glue: {}", player.getGameProfile().getName(), text);
            }
            if (moving > 0) {
                player.sendSystemMessage(Component.literal(moving + " glue area(s) belong to a door or part that's moving right now; stop it and run this again.")
                        .withStyle(ChatFormatting.GRAY));
            }
            return missing;
        }
    }
}
