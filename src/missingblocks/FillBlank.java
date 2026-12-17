package missingblocks;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * {@code /missingblocks fillblank [preview]}: gives blank copycats the material most of their neighbouring
 * copycats use, for copycats that have no saved look to restore. Works on the contraption the player is at,
 * or within {@value #RADIUS} blocks of them. Costs one material item each (free in creative).
 */
public final class FillBlank {
    private static final int RADIUS = 32;
    private static final int PASSES = 4;
    private static final String BLANK = "create:copycat_base";

    private FillBlank() {}

    public static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("fillblank")
                .executes(c -> run(c.getSource(), false))
                .then(Commands.literal("preview").executes(c -> run(c.getSource(), true)));
    }

    static int run(CommandSourceStack source, boolean preview) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("Run this as a player standing at the build."));
            return 0;
        }
        ServerLevel level = source.getLevel();
        List<BlockPos> area = new ArrayList<>();
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        BlockPos at = BlockPos.containing(source.getPosition());
        Iterable<BlockPos> box;
        if (contraption != null) {
            BoundingBox3ic b = contraption.getPlot().getBoundingBox();
            box = BlockPos.betweenClosed(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
        } else {
            box = BlockPos.betweenClosed(at.offset(-RADIUS, -RADIUS, -RADIUS), at.offset(RADIUS, RADIUS, RADIUS));
        }
        // Blank single-material copycats (the kind with one top-level Material).
        Map<BlockPos, CompoundTag> blanks = new LinkedHashMap<>();
        // Multi-part copycats whose material sits in a hidden part (a turned sideways slab, say).
        Map<BlockPos, CompoundTag> misplaced = new LinkedHashMap<>();
        for (BlockPos pos : box) {
            if (!MissingData.isReadable(level, pos)) continue;
            CompoundTag tag = tagAt(level, pos);
            if (tag != null && tag.contains("material_data", Tag.TAG_COMPOUND)) {
                CompoundTag fixed = fixHalves(level.getBlockState(pos), tag);
                if (fixed != null) misplaced.put(pos.immutable(), fixed);
            }
            if (tag != null && Looks.isLook(tag) && Looks.isBlank(tag) && tag.contains("Material", Tag.TAG_COMPOUND)) {
                blanks.put(pos.immutable(), tag);
            }
        }

        if (!misplaced.isEmpty()) {
            if (!preview) {
                Undo.Batch moved = new Undo.Batch();
                misplaced.keySet().forEach(pos -> moved.remember(level, pos));
                Undo.push(MissingData.get(level), moved);
                misplaced.forEach((pos, tag) -> Looks.apply(level, pos, tag));
            }
            player.sendSystemMessage(Component.literal((preview ? "Can move " : "Moved ") + "the material into the visible part of "
                    + misplaced.size() + " copycat(s) that looked empty (free)").withStyle(ChatFormatting.GREEN));
            Restore.LOGGER.info("{} {} the material of {} copycat(s) into the visible part", player.getGameProfile().getName(),
                    preview ? "can move" : "moved", misplaced.size());
        }

        boolean free = player.getAbilities().instabuild;
        Map<Item, Integer> have = new HashMap<>();
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty()) have.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        Map<BlockPos, CompoundTag> chosen = new HashMap<>();
        Map<Item, Integer> used = new LinkedHashMap<>();
        Map<Item, Integer> lacking = new LinkedHashMap<>();

        // Several passes, so a row of blank copycats fills in from its ends.
        for (int pass = 0; pass < PASSES; pass++) {
            boolean changed = false;
            for (Map.Entry<BlockPos, CompoundTag> entry : blanks.entrySet()) {
                BlockPos pos = entry.getKey();
                if (chosen.containsKey(pos)) continue;
                CompoundTag material = commonNeighbour(level, pos, chosen);
                if (material == null) continue;
                Item item = itemOf(material);
                if (item == Items.AIR) continue;
                if (!free && have.getOrDefault(item, 0) < 1) {
                    if (pass == PASSES - 1 || !changed) lacking.merge(item, 1, Integer::sum);
                    continue;
                }
                if (!free) {
                    have.merge(item, -1, Integer::sum);
                    used.merge(item, 1, Integer::sum);
                }
                chosen.put(pos, material);
                changed = true;
            }
            if (!changed) break;
            lacking.clear();
        }
        // Count what's still short after the last pass.
        lacking.clear();
        for (BlockPos pos : blanks.keySet()) {
            if (chosen.containsKey(pos)) continue;
            CompoundTag material = commonNeighbour(level, pos, chosen);
            if (material != null && itemOf(material) != Items.AIR) lacking.merge(itemOf(material), 1, Integer::sum);
        }

        if (!preview) {
            Undo.Batch undo = new Undo.Batch();
            chosen.keySet().forEach(pos -> undo.remember(level, pos));
            Undo.push(MissingData.get(level), undo);
            chosen.forEach((pos, material) -> {
                CompoundTag look = blanks.get(pos).copy();
                look.put("Material", material.copy());
                CompoundTag stack = new CompoundTag();
                stack.putString("id", BuiltInRegistries.ITEM.getKey(itemOf(material)).toString());
                stack.putInt("count", 1);
                look.put("Item", stack);
                Looks.apply(level, pos, look);
            });
            used.forEach((item, count) -> Restore.take(inventory, item, count));
        }

        int unknown = blanks.size() - chosen.size() - lacking.values().stream().mapToInt(Integer::intValue).sum();
        StringBuilder text = new StringBuilder((preview ? "Can fill " : "Filled ") + chosen.size() + " of " + blanks.size()
                + " blank copycat(s) with their neighbours' material");
        if (!free && !used.isEmpty()) text.append(preview ? ", using " : ", used ").append(Restore.list(used));
        player.sendSystemMessage(Component.literal(text.toString()).withStyle(chosen.isEmpty() ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        if (!lacking.isEmpty()) {
            player.sendSystemMessage(Component.literal("Need more items for the rest: " + Restore.list(lacking)).withStyle(ChatFormatting.RED));
        }
        if (unknown > 0) {
            player.sendSystemMessage(Component.literal(unknown + " have no copycat neighbours with a material to copy").withStyle(ChatFormatting.GRAY));
        }
        Restore.LOGGER.info("{} ran fillblank{}: {}; lacking {}; unknown {}", player.getGameProfile().getName(), preview ? " preview" : "",
                text, Restore.list(lacking), unknown);
        return chosen.size() + misplaced.size();
    }

    private static final Map<String, String> OPPOSITE = Map.of("top", "bottom", "bottom", "top", "positive", "negative",
            "negative", "positive", "north", "south", "south", "north", "east", "west", "west", "east");

    private static String opposite(String key) {
        StringBuilder out = new StringBuilder();
        for (String part : key.split("_")) {
            if (out.length() > 0) out.append('_');
            out.append(OPPOSITE.getOrDefault(part, part));
        }
        return out.toString();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String value(net.minecraft.world.level.block.state.BlockState state, String name) {
        for (net.minecraft.world.level.block.state.properties.Property property : state.getProperties()) {
            if (property.getName().equals(name)) return property.getName(state.getValue(property));
        }
        return null;
    }

    /** Is this part of a multi-part copycat actually there, by its block state? Null if unknown. */
    private static Boolean visible(net.minecraft.world.level.block.state.BlockState state, String key) {
        String own = value(state, key);
        if ("true".equals(own) || "false".equals(own)) return own.equals("true");
        if (own != null && (key.equals("positive_layers") || key.equals("negative_layers"))) return !own.equals("0");
        if (key.equals("top") || key.equals("bottom")) {
            String type = value(state, "type");
            if (type != null) return type.equals(key) || type.equals("double");
        }
        return null;
    }

    private static boolean blank(CompoundTag part) {
        String name = part.getCompound("material").getString("Name");
        return name.isEmpty() || name.equals(BLANK);
    }

    /**
     * If a part that is shown has no material while a hidden part has one, swap them, so the copycat shows its
     * material again. Returns the fixed data, or null if nothing needs moving.
     */
    static CompoundTag fixHalves(net.minecraft.world.level.block.state.BlockState state, CompoundTag tag) {
        CompoundTag data = tag.getCompound("material_data");
        List<String> emptyShown = new ArrayList<>(), hiddenFilled = new ArrayList<>();
        for (String key : data.getAllKeys()) {
            Boolean shown = visible(state, key);
            if (shown == null) return null;
            boolean isBlank = blank(data.getCompound(key));
            if (shown && isBlank) emptyShown.add(key);
            if (!shown && !isBlank) hiddenFilled.add(key);
        }
        if (emptyShown.isEmpty() || hiddenFilled.isEmpty()) return null;
        CompoundTag fixed = tag.copy();
        CompoundTag fixedData = fixed.getCompound("material_data");
        for (String target : emptyShown) {
            if (hiddenFilled.isEmpty()) break;
            String from = hiddenFilled.contains(opposite(target)) ? opposite(target) : hiddenFilled.get(0);
            hiddenFilled.remove(from);
            CompoundTag a = fixedData.getCompound(target).copy(), b = fixedData.getCompound(from).copy();
            fixedData.put(target, b);
            fixedData.put(from, a);
        }
        return fixed;
    }

    private static CompoundTag tagAt(ServerLevel level, BlockPos pos) {
        BlockEntity entity = level.getBlockEntity(pos);
        return entity == null ? null : entity.saveWithoutMetadata(level.registryAccess());
    }

    /** The material most neighbouring copycats use (faces first, then edges). */
    private static CompoundTag commonNeighbour(ServerLevel level, BlockPos pos, Map<BlockPos, CompoundTag> chosen) {
        for (int ring = 1; ring <= 2; ring++) {
            Map<String, Integer> counts = new HashMap<>();
            Map<String, CompoundTag> samples = new HashMap<>();
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                int d = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                if (d != ring) continue;
                BlockPos next = pos.offset(dx, dy, dz);
                List<CompoundTag> materials = new ArrayList<>();
                if (chosen.containsKey(next)) {
                    materials.add(chosen.get(next));
                } else {
                    CompoundTag tag = tagAt(level, next);
                    if (tag != null && Looks.isLook(tag)) collect(tag, materials);
                }
                for (CompoundTag material : materials) {
                    String name = material.getString("Name");
                    if (name.isEmpty() || name.equals(BLANK)) continue;
                    counts.merge(name, 1, Integer::sum);
                    samples.putIfAbsent(name, material);
                }
            }
            String best = counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
            if (best != null) return samples.get(best);
        }
        return null;
    }

    private static void collect(CompoundTag tag, List<CompoundTag> out) {
        for (String key : tag.getAllKeys()) {
            if (tag.get(key) instanceof CompoundTag compound) {
                if (key.equals("Material") || key.equals("material")) out.add(compound);
                else collect(compound, out);
            }
        }
    }

    private static Item itemOf(CompoundTag material) {
        ResourceLocation id = ResourceLocation.tryParse(material.getString("Name"));
        return id == null ? Items.AIR : BuiltInRegistries.BLOCK.get(id).asItem();
    }
}
