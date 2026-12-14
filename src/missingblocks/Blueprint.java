package missingblocks;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper.AssemblyTransform;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** The saved layout of one contraption. {@code owner} is null while the contraption is landed in the normal world. */
public record Blueprint(UUID owner, Map<BlockPos, BlockState> blocks) {
    private static final double REACH = 8;

    /** The largest contraption around a position, so small attached ones (doors, bearings) do not win. */
    public static SubLevel contraptionAt(ServerLevel level, Vec3 position) {
        SubLevel best = null;
        for (SubLevel subLevel : SubLevelContainer.getContainer(level).getAllSubLevels()) {
            BoundingBox3dc bounds = subLevel.boundingBox();
            if (!subLevel.isRemoved() && bounds.toMojang().inflate(REACH).contains(position)
                    && (best == null || bounds.volume() > best.boundingBox().volume())) {
                best = subLevel;
            }
        }
        return best;
    }

    public static Blueprint of(ServerLevel level, SubLevel subLevel) {
        BoundingBox3ic bounds = subLevel.getPlot().getBoundingBox();
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(bounds.minX(), bounds.minY(), bounds.minZ(),
                bounds.maxX(), bounds.maxY(), bounds.maxZ())) {
            BlockState state = level.getBlockState(pos);
            if (!state.isAir() && !(state.getBlock() instanceof LiquidBlock)
                    && !(state.getBlock() instanceof PistonHeadBlock) && !(state.getBlock() instanceof MovingPistonBlock)) {
                blocks.put(pos.immutable(), state);
            }
        }
        return new Blueprint(subLevel.getUniqueId(), blocks);
    }

    public boolean isAround(Vec3 position) {
        AABB box = null;
        for (BlockPos pos : blocks.keySet()) {
            box = box == null ? new AABB(pos) : box.minmax(new AABB(pos));
        }
        return box != null && box.inflate(REACH).contains(position);
    }

    public Map<BlockPos, BlockState> findMissing(ServerLevel level) {
        Map<BlockPos, BlockState> missing = new HashMap<>();
        blocks.forEach((pos, state) -> {
            if (MissingData.isReadable(level, pos) && !level.getBlockState(pos).is(state.getBlock())) {
                missing.put(pos, state);
            }
        });
        return missing;
    }

    /** Whether this move takes the contraption itself along, rather than a piece that broke off. */
    public boolean movesWith(ServerLevel level, Set<BlockPos> sources) {
        int present = 0;
        int moved = 0;
        for (Map.Entry<BlockPos, BlockState> entry : blocks.entrySet()) {
            if (!level.getBlockState(entry.getKey()).is(entry.getValue().getBlock())) continue;
            present++;
            if (sources.contains(entry.getKey())) moved++;
        }
        return moved > 0 && moved * 2 >= present;
    }

    public Blueprint moved(AssemblyTransform transform, UUID newOwner) {
        Map<BlockPos, BlockState> result = new HashMap<>();
        blocks.forEach((pos, state) -> result.put(transform.apply(pos), transform.apply(state)));
        return new Blueprint(newOwner, result);
    }

    public boolean sameContraption(Blueprint other) {
        return Objects.equals(owner, other.owner)
                && (owner != null || blocks.keySet().stream().anyMatch(other.blocks::containsKey));
    }

    CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        if (owner != null) tag.putUUID("owner", owner);
        Map<BlockState, Integer> palette = new HashMap<>();
        ListTag states = new ListTag();
        long[] positions = new long[blocks.size()];
        int[] indices = new int[blocks.size()];
        int i = 0;
        for (Map.Entry<BlockPos, BlockState> entry : blocks.entrySet()) {
            positions[i] = entry.getKey().asLong();
            Integer index = palette.get(entry.getValue());
            if (index == null) {
                index = palette.size();
                palette.put(entry.getValue(), index);
                states.add(NbtUtils.writeBlockState(entry.getValue()));
            }
            indices[i++] = index;
        }
        tag.put("palette", states);
        tag.putLongArray("positions", positions);
        tag.putIntArray("states", indices);
        return tag;
    }

    static Blueprint load(CompoundTag tag, HolderLookup.Provider registries) {
        List<BlockState> palette = new ArrayList<>();
        for (Tag state : tag.getList("palette", Tag.TAG_COMPOUND)) {
            palette.add(NbtUtils.readBlockState(registries.lookupOrThrow(Registries.BLOCK), (CompoundTag) state));
        }
        long[] positions = tag.getLongArray("positions");
        int[] indices = tag.getIntArray("states");
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        for (int i = 0; i < positions.length; i++) {
            // A block whose mod was removed loads as air and can no longer be missing.
            if (!palette.get(indices[i]).isAir()) blocks.put(BlockPos.of(positions[i]), palette.get(indices[i]));
        }
        return new Blueprint(tag.hasUUID("owner") ? tag.getUUID("owner") : null, blocks);
    }
}
