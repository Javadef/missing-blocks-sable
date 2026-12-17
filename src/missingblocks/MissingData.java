package missingblocks;

import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;

public class MissingData extends SavedData {
    /** {@code owner} is the contraption the spot belongs to, or null for a spot in the normal world. */
    public record Entry(BlockState state, UUID owner) {}

    public final Map<BlockPos, Entry> entries = new LinkedHashMap<>();
    public final List<Blueprint> blueprints = new ArrayList<>();
    public final List<Undo.Batch> undo = new ArrayList<>();

    public static MissingData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(new Factory<>(MissingData::new, MissingData::load), MissingBlocks.ID);
    }

    public static UUID ownerAt(ServerLevel level, BlockPos pos) {
        SubLevel subLevel = Sable.HELPER.getContaining(level, pos);
        return subLevel == null ? null : subLevel.getUniqueId();
    }

    /** The same block, or a variant made from the same item (an empty and a lava cauldron, say). */
    public static boolean sameKind(BlockState now, BlockState wanted) {
        if (now.is(wanted.getBlock())) return true;
        var item = wanted.getBlock().asItem();
        return item != net.minecraft.world.item.Items.AIR && now.getBlock().asItem() == item;
    }

    /** Contraption blocks live in Sable's own plot chunks, which {@code isLoaded} does not report. */
    public static boolean isReadable(ServerLevel level, BlockPos pos) {
        return Sable.HELPER.getContaining(level, pos) != null || level.isLoaded(pos);
    }

    public void changed(ServerLevel level) {
        setDirty();
        MissingPayload payload = payload(level);
        level.players().forEach(player -> send(player, payload));
    }

    public void sendTo(ServerPlayer player) {
        send(player, payload(player.serverLevel()));
    }

    private static void send(ServerPlayer player, MissingPayload payload) {
        if (player.connection.hasChannel(MissingPayload.TYPE)) {
            player.connection.send(payload);
        }
    }

    private MissingPayload payload(ServerLevel level) {
        return new MissingPayload(level.dimension(), entries.entrySet().stream().limit(MissingPayload.MAX_SPOTS)
                .map(e -> new MissingPayload.Spot(e.getKey(), e.getValue().state())).toList());
    }

    /** Drops spots whose block is back, and spots of a contraption whose storage now belongs to another one. */
    public void verify(ServerLevel level) {
        boolean removed = entries.entrySet().removeIf(e -> {
            BlockPos pos = e.getKey();
            Entry entry = e.getValue();
            UUID owner = ownerAt(level, pos);
            if (entry.owner() != null && owner == null || !isReadable(level, pos)) {
                return false;
            }
            return !java.util.Objects.equals(owner, entry.owner())
                    || sameKind(level.getBlockState(pos), entry.state());
        });
        if (removed) {
            changed(level);
        }
    }

    private static MissingData load(CompoundTag tag, HolderLookup.Provider registries) {
        MissingData data = new MissingData();
        for (Tag element : tag.getList("entries", Tag.TAG_COMPOUND)) {
            CompoundTag entry = (CompoundTag) element;
            BlockState state = NbtUtils.readBlockState(registries.lookupOrThrow(Registries.BLOCK), entry.getCompound("state"));
            if (!state.isAir()) {
                data.entries.put(BlockPos.of(entry.getLong("pos")),
                        new Entry(state, entry.hasUUID("owner") ? entry.getUUID("owner") : null));
            }
        }
        for (Tag element : tag.getList("undo", Tag.TAG_COMPOUND)) {
            data.undo.add(Undo.Batch.load((CompoundTag) element, registries));
        }
        for (Tag element : tag.getList("blueprints", Tag.TAG_COMPOUND)) {
            data.blueprints.add(Blueprint.load((CompoundTag) element, registries));
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        entries.forEach((pos, entry) -> {
            CompoundTag element = new CompoundTag();
            element.putLong("pos", pos.asLong());
            element.put("state", NbtUtils.writeBlockState(entry.state()));
            if (entry.owner() != null) {
                element.putUUID("owner", entry.owner());
            }
            list.add(element);
        });
        tag.put("entries", list);
        ListTag saved = new ListTag();
        blueprints.forEach(blueprint -> saved.add(blueprint.save()));
        tag.put("blueprints", saved);
        ListTag undoList = new ListTag();
        undo.forEach(batch -> undoList.add(batch.save()));
        tag.put("undo", undoList);
        return tag;
    }
}
