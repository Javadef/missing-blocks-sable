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
public record Blueprint(UUID owner, String name, Map<BlockPos, BlockState> blocks, Map<BlockPos, CompoundTag> looks) {
    public static final String DEFAULT = "default";

    public Blueprint(UUID owner, Map<BlockPos, BlockState> blocks) {
        this(owner, DEFAULT, blocks, Map.of());
    }

    /** All saves of the contraption the player is at (or of a landed build around them). */
    public static List<Blueprint> around(MissingData data, ServerLevel level, Vec3 position) {
        SubLevel contraption = contraptionAt(level, position);
        List<Blueprint> owned = data.blueprints.stream()
                .filter(b -> contraption != null && contraption.getUniqueId().equals(b.owner())).toList();
        return owned.isEmpty() ? data.blueprints.stream().filter(b -> b.owner() == null && b.isAround(position)).toList() : owned;
    }

    public static Blueprint find(MissingData data, ServerLevel level, Vec3 position, String name) {
        return around(data, level, position).stream().filter(b -> b.name().equals(name)).findFirst().orElse(null);
    }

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

    public static Blueprint of(ServerLevel level, SubLevel subLevel, String name) {
        BoundingBox3ic bounds = subLevel.getPlot().getBoundingBox();
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        Map<BlockPos, CompoundTag> looks = new HashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(bounds.minX(), bounds.minY(), bounds.minZ(),
                bounds.maxX(), bounds.maxY(), bounds.maxZ())) {
            BlockState state = level.getBlockState(pos);
            if (!state.isAir() && !(state.getBlock() instanceof LiquidBlock)
                    && !(state.getBlock() instanceof PistonHeadBlock) && !(state.getBlock() instanceof MovingPistonBlock)) {
                blocks.put(pos.immutable(), state);
                CompoundTag look = Data.read(level, pos);
                if (look != null) looks.put(pos.immutable(), look);
            }
        }
        return new Blueprint(subLevel.getUniqueId(), name, blocks, looks);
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
        AABB area = null;
        for (BlockPos pos : blocks.keySet()) area = area == null ? new AABB(pos) : area.minmax(new AABB(pos));
        Set<BlockPos> carried = area == null ? Set.of() : Carried.in(level, area).keySet();
        blocks.forEach((pos, state) -> {
            if (MissingData.isReadable(level, pos) && !carried.contains(pos) && !MissingData.sameKind(level.getBlockState(pos), state)) {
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
            if (!MissingData.sameKind(level.getBlockState(entry.getKey()), entry.getValue())) continue;
            present++;
            if (sources.contains(entry.getKey())) moved++;
        }
        return moved > 0 && moved * 2 >= present;
    }

    public Blueprint moved(AssemblyTransform transform, UUID newOwner) {
        Map<BlockPos, BlockState> result = new HashMap<>();
        Map<BlockPos, CompoundTag> movedLooks = new HashMap<>();
        blocks.forEach((pos, state) -> result.put(transform.apply(pos), transform.apply(state)));
        looks.forEach((pos, look) -> movedLooks.put(transform.apply(pos), look));
        return new Blueprint(newOwner, name, result, movedLooks);
    }

    public boolean sameContraption(Blueprint other) {
        return name.equals(other.name) && Objects.equals(owner, other.owner)
                && (owner != null || blocks.keySet().stream().anyMatch(other.blocks::containsKey));
    }

    CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        if (owner != null) tag.putUUID("owner", owner);
        tag.putString("name", name);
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
        ListTag savedLooks = new ListTag();
        looks.forEach((pos, look) -> {
            CompoundTag element = new CompoundTag();
            element.putLong("pos", pos.asLong());
            element.put("look", look);
            savedLooks.add(element);
        });
        tag.put("looks", savedLooks);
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
        Map<BlockPos, CompoundTag> looks = new HashMap<>();
        for (Tag element : tag.getList("looks", Tag.TAG_COMPOUND)) {
            CompoundTag look = (CompoundTag) element;
            looks.put(BlockPos.of(look.getLong("pos")), look.getCompound("look"));
        }
        String name = tag.getString("name");
        return new Blueprint(tag.hasUUID("owner") ? tag.getUUID("owner") : null, name.isEmpty() ? DEFAULT : name, blocks, looks);
    }
}
