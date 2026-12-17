package missingblocks;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** {@code /mb export <name>}: saves the contraption the player is at as a schematic (schematics/<name>.nbt). */
public final class Export {
    private Export() {}

    public static LiteralArgumentBuilder<CommandSourceStack> command() {
        return Commands.literal("export").then(Commands.argument("name", StringArgumentType.word())
                .executes(c -> run(c.getSource(), StringArgumentType.getString(c, "name"))));
    }

    private static int run(CommandSourceStack source, String name) {
        boolean allowed = source.hasPermission(2) || source.getEntity() instanceof ServerPlayer p && p.getAbilities().instabuild;
        if (!allowed) {
            source.sendFailure(Component.literal("/mb export is for operators or players in creative mode."));
            return 0;
        }
        if (!name.matches("[A-Za-z0-9_.+-]+")) {
            source.sendFailure(Component.literal("Bad name: " + name));
            return 0;
        }
        ServerLevel level = source.getLevel();
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        if (contraption == null) {
            source.sendFailure(Component.literal("No assembled contraption here. Stand on the ship you want to save."));
            return 0;
        }
        BoundingBox3ic b = contraption.getPlot().getBoundingBox();
        int[] lo = {b.minX(), b.minY(), b.minZ()}, hi = {b.maxX(), b.maxY(), b.maxZ()};
        // Blocks out on a running bearing (propeller blades, open doors) may stick out past the ship's resting outline.
        if (net.neoforged.fml.ModList.get().isLoaded("create")) {
            net.minecraft.world.phys.AABB area = new net.minecraft.world.phys.AABB(lo[0], lo[1], lo[2], hi[0] + 1, hi[1] + 1, hi[2] + 1);
            for (BlockPos p : Carried.in(level, area).keySet()) {
                lo[0] = Math.min(lo[0], p.getX()); lo[1] = Math.min(lo[1], p.getY()); lo[2] = Math.min(lo[2], p.getZ());
                hi[0] = Math.max(hi[0], p.getX()); hi[1] = Math.max(hi[1], p.getY()); hi[2] = Math.max(hi[2], p.getZ());
            }
        }
        BlockPos origin = new BlockPos(lo[0], lo[1], lo[2]);
        Vec3i size = new Vec3i(hi[0] - lo[0] + 1, hi[1] - lo[1] + 1, hi[2] - lo[2] + 1);
        StructureTemplate template = new StructureTemplate();
        template.fillFromWorld(level, origin, size, false, Blocks.AIR);
        CompoundTag tag = template.save(new CompoundTag());
        int[] extra = net.neoforged.fml.ModList.get().isLoaded("create") ? CreateSide.addCarriedAndGlue(level, tag, origin, size) : new int[2];
        Path file = source.getServer().getServerDirectory().resolve("schematics").resolve(name + ".nbt");
        try {
            Files.createDirectories(file.getParent());
            NbtIo.writeCompressed(tag, file);
        } catch (Exception e) {
            source.sendFailure(Component.literal("Could not write " + file + ": " + e.getMessage()));
            return 0;
        }
        Restore.LOGGER.info("Exported contraption {} ({}x{}x{}) to {}; {} carried block(s) put back, {} glue", contraption.getUniqueId(),
                size.getX(), size.getY(), size.getZ(), file, extra[0], extra[1]);
        source.sendSuccess(() -> Component.literal("Saved this ship as schematic '" + name + "' (" + size.getX() + "x" + size.getY() + "x" + size.getZ()
                + "). Use it with /mb check " + name + " or a schematicannon.").withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    /**
     * Saves the ship as if every bearing, piston and door were stopped: blocks carried by a running Create
     * contraption go back to where they were assembled from, the parts that carried them are saved as stopped,
     * and glue is kept so they can be assembled again.
     */
    private static final class CreateSide {
        static int[] addCarriedAndGlue(ServerLevel level, CompoundTag tag, BlockPos origin, Vec3i size) {
            net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(origin.getX(), origin.getY(), origin.getZ(),
                    origin.getX() + size.getX(), origin.getY() + size.getY(), origin.getZ() + size.getZ());
            net.minecraft.nbt.ListTag palette = tag.getList("palette", net.minecraft.nbt.Tag.TAG_COMPOUND);
            net.minecraft.nbt.ListTag blocks = tag.getList("blocks", net.minecraft.nbt.Tag.TAG_COMPOUND);
            java.util.Map<BlockPos, CompoundTag> byPos = new java.util.HashMap<>();
            for (net.minecraft.nbt.Tag t : blocks) {
                CompoundTag b = (CompoundTag) t;
                int[] p = posOf(b.getList("pos", net.minecraft.nbt.Tag.TAG_INT));
                byPos.put(new BlockPos(p[0], p[1], p[2]), b);
            }
            int carried = 0;
            java.util.List<net.minecraft.world.entity.Entity> glues = new java.util.ArrayList<>();
            for (var entity : level.getEntitiesOfClass(com.simibubi.create.content.contraptions.AbstractContraptionEntity.class, box.inflate(8))) {
                var contraption = entity.getContraption();
                if (contraption == null || contraption.anchor == null) continue;
                // Glue that a running contraption took along is kept inside it, relative to its anchor.
                try {
                    java.lang.reflect.Field f = com.simibubi.create.content.contraptions.Contraption.class.getDeclaredField("superglue");
                    f.setAccessible(true);
                    for (Object o : (java.util.List<?>) f.get(contraption))
                        if (o instanceof net.minecraft.world.phys.AABB aabb)
                            glues.add(new com.simibubi.create.content.contraptions.glue.SuperGlueEntity(level, aabb.move(contraption.anchor)));
                } catch (ReflectiveOperationException ignored) {
                }
                for (var e : contraption.getBlocks().entrySet()) {
                    BlockPos rel = contraption.anchor.offset(e.getKey()).subtract(origin);
                    if (rel.getX() < 0 || rel.getY() < 0 || rel.getZ() < 0 || rel.getX() >= size.getX() || rel.getY() >= size.getY() || rel.getZ() >= size.getZ()) continue;
                    var info = e.getValue();
                    if (info.state().isAir()) continue;
                    CompoundTag b = new CompoundTag();
                    net.minecraft.nbt.ListTag pos = new net.minecraft.nbt.ListTag();
                    pos.add(net.minecraft.nbt.IntTag.valueOf(rel.getX()));
                    pos.add(net.minecraft.nbt.IntTag.valueOf(rel.getY()));
                    pos.add(net.minecraft.nbt.IntTag.valueOf(rel.getZ()));
                    b.put("pos", pos);
                    b.putInt("state", paletteIndex(palette, net.minecraft.nbt.NbtUtils.writeBlockState(info.state())));
                    if (info.nbt() != null) {
                        CompoundTag nbt = info.nbt().copy();
                        nbt.remove("x"); nbt.remove("y"); nbt.remove("z");
                        b.put("nbt", nbt);
                    }
                    if (byPos.containsKey(rel)) blocks.remove(byPos.get(rel));
                    blocks.add(b);
                    byPos.put(rel, b);
                    carried++;
                }
            }
            // The parts that carried them are saved as stopped, so they assemble again from the blocks.
            for (CompoundTag b : byPos.values()) {
                if (!b.contains("nbt")) continue;
                CompoundTag nbt = b.getCompound("nbt");
                if (nbt.getBoolean("Running")) {
                    nbt.putBoolean("Running", false);
                    nbt.putFloat("Angle", 0);
                }
                // A torsion spring remembers how far it has turned its bearing; the bearing is saved closed, so is the spring.
                if (nbt.contains("TorsionSpringOutput", net.minecraft.nbt.Tag.TAG_COMPOUND)) {
                    CompoundTag spring = nbt.getCompound("TorsionSpringOutput");
                    for (String k : new String[] {"Angle", "OldAngle", "TargetAngle"}) if (spring.contains(k)) spring.putFloat(k, 0);
                    spring.putInt("CurrentState", 0);
                }
            }
            net.minecraft.nbt.ListTag entities = new net.minecraft.nbt.ListTag();
            int glue = 0;
            glues.addAll(level.getEntities((net.minecraft.world.entity.Entity) null, box, en ->
                    net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(en.getType()).getPath().contains("glue")));
            for (var entity : glues) {
                CompoundTag nbt = new CompoundTag();
                if (!entity.save(nbt)) continue;
                CompoundTag e = new CompoundTag();
                net.minecraft.world.phys.Vec3 rel = entity.position().subtract(origin.getX(), origin.getY(), origin.getZ());
                net.minecraft.nbt.ListTag pos = new net.minecraft.nbt.ListTag();
                pos.add(net.minecraft.nbt.DoubleTag.valueOf(rel.x));
                pos.add(net.minecraft.nbt.DoubleTag.valueOf(rel.y));
                pos.add(net.minecraft.nbt.DoubleTag.valueOf(rel.z));
                BlockPos bp = entity.blockPosition().subtract(origin);
                net.minecraft.nbt.ListTag blockPos = new net.minecraft.nbt.ListTag();
                blockPos.add(net.minecraft.nbt.IntTag.valueOf(bp.getX()));
                blockPos.add(net.minecraft.nbt.IntTag.valueOf(bp.getY()));
                blockPos.add(net.minecraft.nbt.IntTag.valueOf(bp.getZ()));
                e.put("pos", pos);
                e.put("blockPos", blockPos);
                e.put("nbt", nbt);
                entities.add(e);
                glue++;
            }
            tag.put("entities", entities);
            return new int[] {carried, glue};
        }

        private static int[] posOf(net.minecraft.nbt.ListTag list) {
            return new int[] {list.getInt(0), list.getInt(1), list.getInt(2)};
        }

        private static int paletteIndex(net.minecraft.nbt.ListTag palette, CompoundTag state) {
            for (int i = 0; i < palette.size(); i++) if (palette.getCompound(i).equals(state)) return i;
            palette.add(state);
            return palette.size() - 1;
        }
    }
}
