package missingblocks;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The "look" of a copycat-style block: the block entity data that says which material it copies.
 * Works for any mod that stores a {@code Material}/{@code material} block state in its block entity
 * (Create copycats, Copycats+ single and multi-state copycats). Other block entities are never copied,
 * so chests and the like can't be duplicated through a schematic.
 */
public final class Looks {
    private static final String BLANK = "create:copycat_base";

    private Looks() {}

    public static boolean isLook(CompoundTag tag) {
        return tag != null && !materials(tag).isEmpty();
    }

    /** The look of the block at a position, or null if it has none. */
    public static CompoundTag read(ServerLevel level, BlockPos pos) {
        BlockEntity entity = level.getBlockEntity(pos);
        if (entity == null) return null;
        CompoundTag tag = entity.saveWithoutMetadata(level.registryAccess());
        return isLook(tag) && !isBlank(tag) ? tag : null;
    }

    /** True if no part of it copies a real material. */
    public static boolean isBlank(CompoundTag tag) {
        return materials(tag).stream().allMatch(name -> name.isEmpty() || name.equals(BLANK));
    }

    public static List<String> materials(CompoundTag tag) {
        List<String> found = new ArrayList<>();
        collect(tag, found, null);
        return found;
    }

    /** The items the copycat holds, which are what placing this look costs (and what breaking it gives back). */
    public static List<ItemStack> cost(CompoundTag tag) {
        List<ItemStack> found = new ArrayList<>();
        collect(tag, null, found);
        return found;
    }

    private static void collect(CompoundTag tag, List<String> materials, List<ItemStack> items) {
        for (String key : tag.getAllKeys()) {
            Tag value = tag.get(key);
            if (value instanceof CompoundTag compound) {
                if (materials != null && (key.equals("Material") || key.equals("material"))) {
                    materials.add(compound.getString("Name"));
                } else if (items != null && (key.equals("Item") || key.equals("consumedItem"))) {
                    ItemStack stack = stack(compound);
                    if (!stack.isEmpty()) items.add(stack);
                } else {
                    collect(compound, materials, items);
                }
            } else if (value instanceof ListTag list) {
                for (Tag element : list) {
                    if (element instanceof CompoundTag compound) collect(compound, materials, items);
                }
            }
        }
    }

    private static ItemStack stack(CompoundTag tag) {
        ResourceLocation id = ResourceLocation.tryParse(tag.getString("id"));
        if (id == null) return ItemStack.EMPTY;
        Item item = BuiltInRegistries.ITEM.get(id);
        int count = tag.contains("count") ? tag.getInt("count") : tag.getByte("Count");
        return item == Items.AIR || count <= 0 ? ItemStack.EMPTY : new ItemStack(item, count);
    }

    /** Gives the block at {@code pos} this look. The block must already be the right copycat. */
    public static boolean apply(ServerLevel level, BlockPos pos, CompoundTag look) {
        BlockEntity entity = level.getBlockEntity(pos);
        if (entity == null) return false;
        CompoundTag tag = look.copy();
        tag.putInt("x", pos.getX());
        tag.putInt("y", pos.getY());
        tag.putInt("z", pos.getZ());
        entity.loadWithComponents(tag, level.registryAccess());
        // Loading only stores a speed controller's new target; setting it again makes Create re-drive the line now.
        if (entity instanceof com.simibubi.create.content.kinetics.speedController.SpeedControllerBlockEntity controller) {
            int want = controller.targetSpeed.value;
            controller.targetSpeed.value = want + 1;
            controller.targetSpeed.setValue(want);
        }
        entity.setChanged();
        BlockState state = level.getBlockState(pos);
        level.sendBlockUpdated(pos, state, state, 3);
        return true;
    }
}
