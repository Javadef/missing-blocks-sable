package missingblocks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

/** What each fix changed, so {@code /mb undo} can put it back exactly (blocks and their data). */
public final class Undo {
    private static final int KEEP = 10;
    /** A one-off list of blocks to put back, in "x y z block[state]{data}" lines, applied by the next /mb undo. */
    private static final String IMPORT = "missingblocks-undo.txt";

    private Undo() {}

    private record Change(BlockState state, CompoundTag tag) {}

    public static final class Batch {
        private final Map<BlockPos, Change> changes = new LinkedHashMap<>();

        /** Call before changing a spot; only its first state in this batch is kept. */
        public void remember(ServerLevel level, BlockPos pos) {
            if (changes.containsKey(pos)) return;
            BlockEntity entity = level.getBlockEntity(pos);
            changes.put(pos.immutable(), new Change(level.getBlockState(pos),
                    entity == null ? null : entity.saveWithoutMetadata(level.registryAccess())));
        }

        public int size() {
            return changes.size();
        }

        CompoundTag save() {
            ListTag list = new ListTag();
            changes.forEach((pos, change) -> {
                CompoundTag element = new CompoundTag();
                element.putLong("pos", pos.asLong());
                element.put("state", NbtUtils.writeBlockState(change.state()));
                if (change.tag() != null) element.put("tag", change.tag());
                list.add(element);
            });
            CompoundTag tag = new CompoundTag();
            tag.put("changes", list);
            return tag;
        }

        static Batch load(CompoundTag tag, HolderLookup.Provider registries) {
            Batch batch = new Batch();
            for (Tag element : tag.getList("changes", Tag.TAG_COMPOUND)) {
                CompoundTag change = (CompoundTag) element;
                batch.changes.put(BlockPos.of(change.getLong("pos")), new Change(
                        NbtUtils.readBlockState(registries.lookupOrThrow(Registries.BLOCK), change.getCompound("state")),
                        change.contains("tag", Tag.TAG_COMPOUND) ? change.getCompound("tag") : null));
            }
            return batch;
        }

        void apply(ServerLevel level) {
            changes.forEach((pos, change) -> {
                level.setBlock(pos, change.state(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                if (change.tag() != null) {
                    BlockEntity entity = level.getBlockEntity(pos);
                    if (entity != null) {
                        CompoundTag tag = change.tag().copy();
                        tag.putInt("x", pos.getX());
                        tag.putInt("y", pos.getY());
                        tag.putInt("z", pos.getZ());
                        entity.loadWithComponents(tag, level.registryAccess());
                        entity.setChanged();
                        level.sendBlockUpdated(pos, change.state(), change.state(), 3);
                    }
                }
            });
            changes.keySet().forEach(pos -> level.updateNeighborsAt(pos, level.getBlockState(pos).getBlock()));
        }
    }

    public static void push(MissingData data, Batch batch) {
        if (batch.size() == 0) return;
        data.undo.add(batch);
        while (data.undo.size() > KEEP) data.undo.remove(0);
        data.setDirty();
    }

    public static int run(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        MissingData data = MissingData.get(level);
        Path file = source.getServer().getWorldPath(LevelResource.ROOT).resolve(IMPORT);
        Batch batch;
        String what;
        if (Files.isRegularFile(file)) {
            try {
                batch = read(level, Files.readAllLines(file));
                Files.move(file, file.resolveSibling(IMPORT + ".done"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException e) {
                source.sendFailure(Component.literal("Could not read " + IMPORT + ": " + e.getMessage()));
                return 0;
            }
            what = "the prepared undo list";
        } else if (!data.undo.isEmpty()) {
            batch = data.undo.remove(data.undo.size() - 1);
            data.setDirty();
            what = "the last fix";
        } else {
            source.sendFailure(Component.literal("Nothing to undo"));
            return 0;
        }
        batch.apply(level);
        data.verify(level);
        int count = batch.size();
        Restore.LOGGER.info("{} undid {}: {} block(s)", source.getTextName(), what, count);
        source.sendSuccess(() -> Component.literal("Undid " + what + ": " + count + " block(s) put back as they were"
                + (data.undo.isEmpty() ? "" : " (" + data.undo.size() + " more fix(es) can be undone)")).withStyle(ChatFormatting.GREEN), false);
        return count;
    }

    private static Batch read(ServerLevel level, List<String> lines) {
        Batch batch = new Batch();
        HolderLookup<Block> blocks = level.holderLookup(Registries.BLOCK);
        for (String line : lines) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] parts = line.split(" ", 4);
            BlockPos pos = new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            try {
                BlockStateParser.BlockResult result = BlockStateParser.parseForBlock(blocks, parts[3], true);
                batch.changes.put(pos, new Change(result.blockState(), result.nbt()));
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                throw new IllegalArgumentException(line + ": " + e.getMessage());
            }
        }
        return batch;
    }
}
