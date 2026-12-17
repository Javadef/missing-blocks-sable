package missingblocks;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.Vec3;

/**
 * {@code /missingblocks restore [schematic]} puts back missing blocks and blank copycat looks from the
 * player's inventory (free in creative). Without a schematic it uses the layout saved with
 * {@code /missingblocks save}; with one it lines the schematic up with the contraption or build the
 * player is at. {@code /missingblocks needs [schematic]} only reports.
 */
public final class Restore {
    private record Target(BlockPos pos, BlockState state, CompoundTag look) {}

    static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();
    private static final double MIN_MATCH = 0.9;
    private static final int PAIR_BUDGET = 40000;
    private static final int SAMPLE = 3000;

    private Restore() {}

    /** Fixes from the save with this name if there is one here, otherwise from the schematic file with this name. */
    public static int byName(CommandSourceStack source, String name, boolean preview) {
        return byName(source, name, preview, false);
    }

    /** Set while /mb reset runs: nothing is kept, nothing costs or gives back items. */
    static boolean RESET = false;

    public static int reset(CommandSourceStack source, String name) {
        if (!(source.getEntity() instanceof ServerPlayer player) || !(player.getAbilities().instabuild || source.hasPermission(2))) {
            source.sendFailure(Component.literal("/mb reset is for operators or players in creative mode."));
            return 0;
        }
        RESET = true;
        try {
            return byName(source, name, false, true);
        } finally {
            RESET = false;
        }
    }

    public static int byName(CommandSourceStack source, String name, boolean preview, boolean exact) {
        boolean isSave = Blueprint.find(MissingData.get(source.getLevel()), source.getLevel(), source.getPosition(), name) != null;
        if (!isSave && Blueprint.DEFAULT.equals(name)) {
            source.sendFailure(Component.literal("No 'default' save here. Give a name: /mb fix <save or schematic>. /mb list shows them."));
            return 0;
        }
        return isSave ? run(source, null, name, preview, true, exact) : run(source, name, null, preview, true, exact);
    }

    public static List<String> schematicNames(CommandSourceStack source) {
        TreeSet<String> names = new TreeSet<>();
        for (Path dir : schematicDirs(source)) {
            try (Stream<Path> files = Files.list(dir)) {
                files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".nbt"))
                        .forEach(n -> names.add(n.substring(0, n.length() - 4)));
            } catch (IOException ignored) {
            }
        }
        return new ArrayList<>(names);
    }

    static final SuggestionProvider<CommandSourceStack> NAMES = (context, builder) -> {
        CommandSourceStack source = context.getSource();
        List<String> names = new ArrayList<>(Blueprint.around(MissingData.get(source.getLevel()), source.getLevel(), source.getPosition())
                .stream().map(Blueprint::name).toList());
        names.addAll(schematicNames(source));
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> SCHEMATICS = (context, builder) -> {
        TreeSet<String> names = new TreeSet<>();
        for (Path dir : schematicDirs(context.getSource())) {
            try (Stream<Path> files = Files.list(dir)) {
                files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".nbt"))
                        .forEach(n -> names.add(n.substring(0, n.length() - 4)));
            } catch (IOException ignored) {
            }
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static List<Path> schematicDirs(CommandSourceStack source) {
        Path root = source.getServer().getServerDirectory().resolve("schematics");
        List<Path> dirs = new ArrayList<>();
        if (source.getEntity() instanceof ServerPlayer player) {
            dirs.add(root.resolve("uploaded").resolve(player.getGameProfile().getName()));
        }
        dirs.add(root);
        return dirs.stream().filter(Files::isDirectory).toList();
    }

    private static int run(CommandSourceStack source, String schematic, String save, boolean preview, boolean all) {
        return run(source, schematic, save, preview, all, false);
    }

    private static int run(CommandSourceStack source, String schematic, String save, boolean preview, boolean all, boolean exact) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("Run this as a player standing at the build."));
            return 0;
        }
        ServerLevel level = source.getLevel();
        PENDING_GLUE.remove();
        List<Target> targets = schematic == null ? fromBlueprint(source, level, save) : fromSchematic(source, level, schematic);
        if (targets == null) return 0;
        targets.sort(Comparator.comparingInt((Target t) -> t.pos().getY()));
        int done = apply(source, player, level, targets, preview, all || exact, exact);
        List<net.minecraft.world.phys.AABB> glue = PENDING_GLUE.get();
        PENDING_GLUE.remove();
        if (glue != null && !glue.isEmpty()) done += Glue.restore(player, level, glue, targets.stream().map(Target::pos).toList(), preview);
        return done;
    }

    /** Super glue boxes of the schematic being applied, lined up with the build (set while lining up). */
    private static final ThreadLocal<List<net.minecraft.world.phys.AABB>> PENDING_GLUE = new ThreadLocal<>();

    private static final ThreadLocal<Boolean> QUIET = new ThreadLocal<>();

    /** Which schematic each ship was last matched with, so it's only searched for once. */
    private static final Map<Object, String> REMEMBERED = new java.util.concurrent.ConcurrentHashMap<>();

    private static Object shipKey(CommandSourceStack source) {
        var ship = Blueprint.contraptionAt(source.getLevel(), source.getPosition());
        return ship == null ? null : ship.getUniqueId();
    }

    static void remember(CommandSourceStack source, String name) {
        Object key = shipKey(source);
        if (key != null && name != null) REMEMBERED.put(key, name);
    }

    /**
     * The schematic that matches the ship the player is on: the one used last time, or the best match among the
     * player's and the server's schematics. Falls back to the default save. Null if nothing fits.
     */
    static String autoName(CommandSourceStack source) {
        Object key = shipKey(source);
        if (key != null && REMEMBERED.containsKey(key)) return REMEMBERED.get(key);
        ServerLevel level = source.getLevel();
        String best = null;
        double bestScore = 0;
        QUIET.set(true);
        try {
            // The player's own uploads first: exports and copies of the ship sit in the shared folder and would
            // match it as it is now, not as it was meant to be.
            for (Path dir : schematicDirs(source)) {
                List<String> names;
                try (Stream<Path> files = Files.list(dir)) {
                    names = files.map(p -> p.getFileName().toString()).filter(f -> f.endsWith(".nbt"))
                            .map(f -> f.substring(0, f.length() - 4)).sorted().toList();
                } catch (IOException e) {
                    continue;
                }
                for (String n : names) {
                    LAST_LINEUP.remove();
                    PENDING_GLUE.remove();
                    List<Target> t = fromSchematic(source.withSuppressedOutput(), level, n);
                    Lineup l = LAST_LINEUP.get();
                    if (t != null && l != null && l.alignment().score() > bestScore) {
                        bestScore = l.alignment().score();
                        best = n;
                    }
                }
                if (best != null) break;
            }
        } finally {
            QUIET.remove();
            LAST_LINEUP.remove();
            PENDING_GLUE.remove();
        }
        if (best == null && Blueprint.find(MissingData.get(level), level, source.getPosition(), Blueprint.DEFAULT) != null) best = Blueprint.DEFAULT;
        if (best != null) {
            if (key != null) REMEMBERED.put(key, best);
            LOGGER.info("Picked {} for the build at {} ({}% match)", best, BlockPos.containing(source.getPosition()).toShortString(), Math.round(bestScore * 100));
        }
        return best;
    }

    private record Lineup(Alignment alignment, List<SchematicBlock> schematic, CompoundTag tag) {}

    /** How the last schematic was lined up (set while lining up). */
    private static final ThreadLocal<Lineup> LAST_LINEUP = new ThreadLocal<>();

    private static Rotation inverse(Rotation r) {
        return switch (r) {
            case CLOCKWISE_90 -> Rotation.COUNTERCLOCKWISE_90;
            case COUNTERCLOCKWISE_90 -> Rotation.CLOCKWISE_90;
            default -> r;
        };
    }

    /**
     * {@code /mb rebuild <schematic> [confirm]}: a build placed turned (say 180 degrees) can't behave like the
     * schematic, because some Create parts keep compass directions (speed controllers, chain drive bends). This
     * rebuilds it in place facing the schematic's own way, keeping what its containers hold and blocks the
     * player added. Without "confirm" it only says what it would do.
     */
    public static int rebuild(CommandSourceStack source, String name, boolean confirm) {
        boolean allowed = source.hasPermission(2) || source.getEntity() instanceof ServerPlayer p && p.getAbilities().instabuild;
        if (!allowed) {
            source.sendFailure(Component.literal("/mb rebuild is for operators or players in creative mode."));
            return 0;
        }
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(Component.literal("Run this as a player standing at the build."));
            return 0;
        }
        ServerLevel level = source.getLevel();
        LAST_LINEUP.remove();
        List<Target> old = fromSchematic(source, level, name);
        Lineup lineup = LAST_LINEUP.get();
        LAST_LINEUP.remove();
        PENDING_GLUE.remove();
        if (old == null || lineup == null) return 0;
        Alignment a = lineup.alignment();
        if (a.rotation == Rotation.NONE) {
            player.sendSystemMessage(Component.literal("This build already faces the way " + name + " was saved; nothing to rebuild.")
                    .withStyle(ChatFormatting.GREEN));
            return 0;
        }
        Rotation back = inverse(a.rotation);
        ListTag sizeTag = lineup.tag().getList("size", Tag.TAG_INT);
        int sx = sizeTag.getInt(0), sy = sizeTag.getInt(1), sz = sizeTag.getInt(2);
        // Where the turned build sits now, and where the unturned one goes: centred on the same spot.
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (int cx : new int[] {0, sx - 1}) for (int cz : new int[] {0, sz - 1}) {
            BlockPos c = new BlockPos(cx, 0, cz).rotate(a.rotation).offset(a.offset);
            minX = Math.min(minX, c.getX()); maxX = Math.max(maxX, c.getX());
            minZ = Math.min(minZ, c.getZ()); maxZ = Math.max(maxZ, c.getZ());
        }
        BlockPos newOffset = new BlockPos(minX + ((maxX - minX) - (sx - 1)) / 2, a.offset.getY(), minZ + ((maxZ - minZ) - (sz - 1)) / 2);
        java.util.function.UnaryOperator<BlockPos> move = p -> p.subtract(a.offset).rotate(back).offset(newOffset);

        Map<BlockPos, Target> oldByPos = new HashMap<>();
        for (Target t : old) oldByPos.put(t.pos(), t);
        int margin = 2;
        BlockPos lo = new BlockPos(minX - margin, a.offset.getY() - margin, minZ - margin);
        BlockPos hi = new BlockPos(maxX + margin, a.offset.getY() + sy - 1 + margin, maxZ + margin);
        net.minecraft.world.phys.AABB area = new net.minecraft.world.phys.AABB(lo.getX(), lo.getY(), lo.getZ(), hi.getX() + 1, hi.getY() + 1, hi.getZ() + 1);

        // What's there now: blocks of the schematic, variants the player chose (a lava cauldron), and added blocks.
        List<BlockPos> occupied = new ArrayList<>();
        List<BlockPos> schematicSpots = new ArrayList<>();
        Map<BlockPos, BlockState> variants = new HashMap<>();
        record Extra(BlockPos to, BlockState state, CompoundTag nbt) {}
        List<Extra> extras = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(lo, hi)) {
            if (!MissingData.isReadable(level, pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (state.isAir()) continue;
            BlockPos p = pos.immutable();
            occupied.add(p);
            Target t = oldByPos.get(p);
            if (t != null) {
                schematicSpots.add(p);
                if (!state.is(t.state().getBlock()) && MissingData.sameKind(state, t.state())) variants.put(move.apply(p), state.rotate(back));
            } else {
                BlockEntity be = level.getBlockEntity(p);
                extras.add(new Extra(move.apply(p), state.rotate(back), be == null ? null : be.saveWithFullMetadata(level.registryAccess())));
            }
        }
        List<Rebuild.Contents> contents = Rebuild.capture(level, schematicSpots, move);

        if (!confirm) {
            player.sendSystemMessage(Component.literal("Rebuild " + name + ": this build is turned " + describe(a.rotation)
                    + " from the way the schematic was saved. Rebuilding puts all " + lineup.schematic().size()
                    + " schematic blocks back facing the schematic's own way, in the same spot (the front ends up where the back is now).")
                    .withStyle(ChatFormatting.YELLOW));
            player.sendSystemMessage(Component.literal("Carried over: " + contents.size() + " container(s) with " + Rebuild.itemCount(contents)
                    + " item(s), " + variants.size() + " block variant(s) you chose (like lava cauldrons), " + extras.size()
                    + " block(s) you added. Doors, propellers and legs are reset to how the schematic has them; settings and levers too.")
                    .withStyle(ChatFormatting.GRAY));
            player.sendSystemMessage(Component.literal("There is no undo for this: back up the world first. Then run /mb rebuild " + name + " confirm")
                    .withStyle(ChatFormatting.RED));
            LOGGER.info("{} rebuild preview {}: rotation {}, {} containers ({} items), {} variants, {} added blocks",
                    player.getGameProfile().getName(), name, a.rotation, contents.size(), Rebuild.itemCount(contents), variants.size(), extras.size());
            return 1;
        }

        List<Target> fresh = new ArrayList<>();
        for (SchematicBlock b : lineup.schematic()) {
            BlockPos p = b.pos().offset(newOffset);
            fresh.add(new Target(p, variants.getOrDefault(p, b.state()), b.look()));
        }
        fresh.sort(Comparator.comparingInt((Target t) -> t.pos().getY()));
        java.util.Set<BlockPos> freshSpots = new java.util.HashSet<>();
        for (Target t : fresh) freshSpots.add(t.pos());
        // A placeholder keeps the ship from counting as empty while it is taken down and put back up.
        BlockPos keeper = null;
        for (BlockPos pos : BlockPos.betweenClosed(lo, hi)) {
            if (!freshSpots.contains(pos) && level.getBlockState(pos).isAir() && MissingData.isReadable(level, pos)) {
                keeper = pos.immutable();
                break;
            }
        }
        if (keeper != null) level.setBlock(keeper, net.minecraft.world.level.block.Blocks.BARRIER.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);

        try {
            return rebuildNow(source, player, level, name, lineup, a, newOffset, area, occupied, fresh, variants.size(), extras.stream()
                    .map(e -> new Object[] {e.to(), e.state(), e.nbt()}).toList(), contents, keeper);
        } catch (RuntimeException e) {
            LOGGER.error("Rebuild of {} failed", name, e);
            player.sendSystemMessage(Component.literal("Rebuild failed partway: " + e + ". Restore your backup.").withStyle(ChatFormatting.RED));
            return 0;
        }
    }

    private static int rebuildNow(CommandSourceStack source, ServerPlayer player, ServerLevel level, String name, Lineup lineup, Alignment a,
            BlockPos newOffset, net.minecraft.world.phys.AABB area, List<BlockPos> occupied, List<Target> fresh, int variantCount,
            List<Object[]> extras, List<Rebuild.Contents> contents, BlockPos keeper) {
        // Take the old build down without dropping anything: small attached parts first, then what they hang on.
        java.util.Set<java.util.UUID> itemsBefore = new java.util.HashSet<>();
        for (var e : level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, area.inflate(4))) itemsBefore.add(e.getUUID());
        int moving = Rebuild.clearMovingParts(level, area);
        for (int pass = 0; pass < 2; pass++) {
            for (BlockPos p : occupied) {
                BlockState st = level.getBlockState(p);
                if (st.isAir()) continue;
                boolean small = !st.isCollisionShapeFullBlock(level, p);
                if (pass == 0 && !small) continue;
                level.removeBlockEntity(p);
                level.setBlock(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                        Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
            }
        }
        int dropped = 0;
        for (var e : level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, area.inflate(4))) {
            if (!itemsBefore.contains(e.getUUID())) { e.discard(); dropped++; }
        }
        if (dropped > 0) LOGGER.info("rebuild: cleared {} item(s) that popped off while taking the old build down", dropped);

        // Put the schematic up, unturned, with its settings, belts and glue.
        int done;
        RESET = true;
        try {
            done = apply(source, player, level, fresh, false, true, true);
            // Some parts (belts that share a shaft, programmed gearshifts) only take once their neighbours exist.
            done += apply(source, player, level, fresh, false, true, true);
        } finally {
            RESET = false;
        }
        // Blocks that have no item (water, piston heads) aren't placed by the fix; put them straight in.
        for (Target t : fresh) {
            if (level.getBlockState(t.pos()).isAir() && !t.state().isAir() && !t.state().is(net.minecraft.world.level.block.Blocks.MOVING_PISTON)) {
                level.setBlock(t.pos(), t.state(), Block.UPDATE_ALL);
                if (t.look() != null && !t.look().contains(Data.BELT)) Looks.apply(level, t.pos(), t.look());
            }
        }
        int extrasPlaced = 0, extrasBlocked = 0;
        for (Object[] e : extras) {
            BlockPos to = (BlockPos) e[0];
            if (!level.getBlockState(to).isAir()) { extrasBlocked++; continue; }
            level.setBlock(to, (BlockState) e[1], Block.UPDATE_ALL);
            if (e[2] != null) {
                CompoundTag tag = ((CompoundTag) e[2]).copy();
                tag.putInt("x", to.getX()); tag.putInt("y", to.getY()); tag.putInt("z", to.getZ());
                BlockEntity be = level.getBlockEntity(to);
                if (be != null) be.loadWithComponents(tag, level.registryAccess());
            }
            extrasPlaced++;
        }
        Glue.restore(player, level, Glue.boxes(lineup.tag(), Rotation.NONE, newOffset), fresh.stream().map(Target::pos).toList(), false);
        if (keeper != null && level.getBlockState(keeper).is(net.minecraft.world.level.block.Blocks.BARRIER)) {
            level.setBlock(keeper, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        Rebuild.putBackLater(level, player, contents);

        // On a ship, turn the ship itself so it sits in the world exactly as before.
        BlockPos o = a.offset;
        Rotation back = inverse(a.rotation);
        String turn = Ships.turnBack(level, fresh.get(0).pos(), a.rotation, v -> {
            double dx = v.x - 0.5 - o.getX(), dz = v.z - 0.5 - o.getZ(), rx, rz;
            switch (back) {
                case CLOCKWISE_90 -> { rx = -dz; rz = dx; }
                case CLOCKWISE_180 -> { rx = -dx; rz = -dz; }
                case COUNTERCLOCKWISE_90 -> { rx = dz; rz = -dx; }
                default -> { rx = dx; rz = dz; }
            }
            return new org.joml.Vector3d(rx + 0.5 + newOffset.getX(), v.y - o.getY() + newOffset.getY(), rz + 0.5 + newOffset.getZ());
        });
        if (turn != null) LOGGER.info("rebuild: {}", turn);

        String text = "Rebuilt " + name + " facing the schematic's own way: reset " + moving + " moving part(s), moved " + extrasPlaced
                + " block(s) you added" + (extrasBlocked > 0 ? " (" + extrasBlocked + " had no free spot and were left out)" : "")
                + ". Contents go back into " + contents.size() + " container(s) in a second."
                + (turn != null ? " The ship was turned so it still sits and points the same way." : " The front is now where the back was.");
        player.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GREEN));
        LOGGER.info("{} rebuild {}: {} (from rotation {})", player.getGameProfile().getName(), name, text, a.rotation);
        return Math.max(done, 1);
    }

    private static String describe(Rotation r) {
        return switch (r) {
            case CLOCKWISE_90 -> "a quarter turn clockwise";
            case CLOCKWISE_180 -> "all the way around (180 degrees)";
            case COUNTERCLOCKWISE_90 -> "a quarter turn anticlockwise";
            default -> "not at all";
        };
    }

    private static List<Target> fromBlueprint(CommandSourceStack source, ServerLevel level, String save) {
        Blueprint blueprint = Blueprint.find(MissingData.get(level), level, source.getPosition(), save);
        if (blueprint == null) {
            source.sendFailure(Component.literal("No save called '" + save + "' for a build here. Use /missingblocks saves to list them, /missingblocks save <name> to make one, or name a schematic: /missingblocks restore <schematic>"));
            return null;
        }
        List<Target> targets = new ArrayList<>();
        blueprint.blocks().forEach((pos, state) -> targets.add(new Target(pos, state, blueprint.looks().get(pos))));
        if (blueprint.looks().isEmpty()) {
            source.sendSystemMessage(Component.literal("This save has no copycat looks (made before v1.3.0), so only whole blocks can be put back. Name a schematic to restore looks too.")
                    .withStyle(ChatFormatting.YELLOW));
        }
        return targets;
    }

    // ---- schematic loading and lining up ----

    private record SchematicBlock(BlockPos pos, BlockState state, CompoundTag look) {}

    private static List<Target> fromSchematic(CommandSourceStack source, ServerLevel level, String name) {
        if (!name.matches("[A-Za-z0-9_.+-]+")) {
            source.sendFailure(Component.literal("Bad schematic name: " + name));
            return null;
        }
        List<Path> searched = new ArrayList<>(schematicDirs(source));
        try (Stream<Path> players = Files.list(source.getServer().getServerDirectory().resolve("schematics").resolve("uploaded"))) {
            players.filter(Files::isDirectory).filter(d -> !searched.contains(d)).forEach(searched::add);
        } catch (IOException ignored) {
        }
        Path file = searched.stream().map(d -> d.resolve(name + ".nbt")).filter(Files::isRegularFile).findFirst().orElse(null);
        if (file == null) {
            source.sendFailure(Component.literal("No schematic called " + name + " (looked in schematics/ and schematics/uploaded/)"));
            return null;
        }
        List<SchematicBlock> schematic;
        CompoundTag schematicTag;
        try {
            schematicTag = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
            schematic = readSchematic(level, schematicTag);
        } catch (IOException | RuntimeException e) {
            source.sendFailure(Component.literal("Could not read " + file.getFileName() + ": " + e.getMessage()));
            return null;
        }
        if (schematic.isEmpty()) {
            source.sendFailure(Component.literal(name + " has no blocks"));
            return null;
        }

        // Where to look: the contraption the player is at, then the normal world around them
        // (a landed build, or a contraption that doesn't match).
        Alignment best = null;
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        if (contraption != null) {
            BoundingBox3ic b = contraption.getPlot().getBoundingBox();
            best = align(schematic, scan(level, b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()));
        }
        if (best == null || best.score < MIN_MATCH) {
            int horizontal = 0, vertical = 0;
            for (SchematicBlock block : schematic) {
                horizontal = Math.max(horizontal, Math.max(Math.abs(block.pos().getX()), Math.abs(block.pos().getZ())));
                vertical = Math.max(vertical, Math.abs(block.pos().getY()));
            }
            BlockPos at = BlockPos.containing(source.getPosition());
            int r = horizontal + 4, v = vertical + 4;
            Alignment around = align(schematic, scan(level, at.getX() - r, Math.max(level.getMinBuildHeight(), at.getY() - v), at.getZ() - r,
                    at.getX() + r, Math.min(level.getMaxBuildHeight() - 1, at.getY() + v), at.getZ() + r));
            if (best == null || around != null && around.score > best.score) best = around;
        }
        if (best == null || best.score < MIN_MATCH) {
            source.sendFailure(Component.literal(name + " doesn't match the build here"
                    + (best == null ? "" : " (only " + Math.round(best.score * 100) + "% of its blocks line up; needs 90%)")
                    + ", so nothing was changed. Use the schematic of this build, and stand on or next to it."));
            return null;
        }
        Alignment a = best;
        LOGGER.info("Lined up {} at rotation {} offset {} ({}% match)", name, a.rotation, a.offset.toShortString(), Math.round(a.score * 100));
        if (!Boolean.TRUE.equals(QUIET.get())) source.sendSystemMessage(Component.literal("Lined up " + name + " with the build here (" + Math.round(a.score * 100) + "% of its blocks match)")
                .withStyle(ChatFormatting.GRAY));
        List<Target> targets = new ArrayList<>();
        for (SchematicBlock block : schematic) {
            targets.add(new Target(block.pos().rotate(a.rotation).offset(a.offset), block.state().rotate(a.rotation),
                    rotateLinks(block.state(), block.look(), a.rotation)));
        }
        PENDING_GLUE.set(Glue.boxes(schematicTag, a.rotation, a.offset));
        LAST_LINEUP.set(new Lineup(a, schematic, schematicTag));
        return targets;
    }

    private static Map<BlockPos, Block> scan(ServerLevel level, int x0, int y0, int z0, int x1, int y1, int z1) {
        Map<BlockPos, Block> world = new HashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(x0, y0, z0, x1, y1, z1)) {
            if (!MissingData.isReadable(level, pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (!state.isAir()) world.put(pos.immutable(), state.getBlock());
        }
        return world;
    }

    /** Chain conveyor links point to the other end by offset, which turns with the build. */
    private static CompoundTag rotateLinks(BlockState state, CompoundTag look, Rotation rotation) {
        if (look == null || rotation == Rotation.NONE) return look;
        CompoundTag copy = look.copy();
        // A rotation speed controller's target speed is signed along the world axis, and Create doesn't
        // flip it when a build is turned; without this the whole line it drives runs backwards.
        if (look.contains("ScrollValue", Tag.TAG_INT) && state.hasProperty(BlockStateProperties.HORIZONTAL_AXIS)
                && "create:rotation_speed_controller".equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString())) {
            Direction positive = Direction.fromAxisAndDirection(state.getValue(BlockStateProperties.HORIZONTAL_AXIS), Direction.AxisDirection.POSITIVE);
            if (rotation.rotate(positive).getAxisDirection() == Direction.AxisDirection.NEGATIVE)
                copy.putInt("ScrollValue", -look.getInt("ScrollValue"));
        }
        // A mechanical arm's targets are offsets from the arm.
        if (look.contains("InteractionPoints", Tag.TAG_LIST)) {
            ListTag points = new ListTag();
            for (Tag element : look.getList("InteractionPoints", Tag.TAG_COMPOUND)) {
                CompoundTag point = ((CompoundTag) element).copy();
                if (point.get("Pos") instanceof net.minecraft.nbt.IntArrayTag pos && pos.getAsIntArray().length == 3) {
                    int[] v = pos.getAsIntArray();
                    BlockPos r = new BlockPos(v[0], v[1], v[2]).rotate(rotation);
                    point.put("Pos", new net.minecraft.nbt.IntArrayTag(new int[] {r.getX(), r.getY(), r.getZ()}));
                }
                points.add(point);
            }
            copy.put("InteractionPoints", points);
        }
        if (!look.contains("Connections", Tag.TAG_LIST)) return copy;
        ListTag links = new ListTag();
        for (Tag element : look.getList("Connections", Tag.TAG_INT_ARRAY)) {
            int[] v = ((net.minecraft.nbt.IntArrayTag) element).getAsIntArray();
            if (v.length != 3) continue;
            BlockPos r = new BlockPos(v[0], v[1], v[2]).rotate(rotation);
            links.add(new net.minecraft.nbt.IntArrayTag(new int[] {r.getX(), r.getY(), r.getZ()}));
        }
        copy.put("Connections", links);
        return copy;
    }

    private static List<SchematicBlock> readSchematic(ServerLevel level, CompoundTag tag) {
        ListTag paletteTag = tag.contains("palette", Tag.TAG_LIST) ? tag.getList("palette", Tag.TAG_COMPOUND)
                : tag.getList("palettes", Tag.TAG_LIST).getList(0);
        List<BlockState> palette = new ArrayList<>();
        var blocks = level.holderLookup(Registries.BLOCK);
        for (Tag state : paletteTag) palette.add(NbtUtils.readBlockState(blocks, (CompoundTag) state));
        List<SchematicBlock> result = new ArrayList<>();
        for (Tag element : tag.getList("blocks", Tag.TAG_COMPOUND)) {
            CompoundTag block = (CompoundTag) element;
            BlockState state = palette.get(block.getInt("state"));
            if (state.isAir() || state.is(Blocks_STRUCTURE_VOID)) continue;
            ListTag p = block.getList("pos", Tag.TAG_INT);
            CompoundTag nbt = block.getCompound("nbt");
            result.add(new SchematicBlock(new BlockPos(p.getInt(0), p.getInt(1), p.getInt(2)), state,
                    Data.settings(state, nbt)));
        }
        return result;
    }

    private static final Block Blocks_STRUCTURE_VOID = net.minecraft.world.level.block.Blocks.STRUCTURE_VOID;

    private record Alignment(Rotation rotation, BlockPos offset, double score) {}

    /** Finds the rotation and offset that put the most schematic blocks onto matching world blocks. */
    private static Alignment align(List<SchematicBlock> schematic, Map<BlockPos, Block> world) {
        Map<Block, List<BlockPos>> schemByType = new HashMap<>();
        for (SchematicBlock b : schematic) schemByType.computeIfAbsent(b.state().getBlock(), k -> new ArrayList<>()).add(b.pos());
        Map<Block, List<BlockPos>> worldByType = new HashMap<>();
        world.forEach((pos, block) -> {
            if (schemByType.containsKey(block)) worldByType.computeIfAbsent(block, k -> new ArrayList<>()).add(pos);
        });
        // Rare block types make the fewest wrong guesses.
        List<Block> anchors = worldByType.keySet().stream()
                .sorted(Comparator.comparingLong(b -> (long) schemByType.get(b).size() * worldByType.get(b).size())).toList();

        List<SchematicBlock> sample = new ArrayList<>();
        int step = Math.max(1, schematic.size() / SAMPLE);
        for (int i = 0; i < schematic.size(); i += step) sample.add(schematic.get(i));

        Alignment best = null;
        for (Rotation rotation : Rotation.values()) {
            Map<BlockPos, Integer> votes = new HashMap<>();
            long pairs = 0;
            for (Block type : anchors) {
                List<BlockPos> s = schemByType.get(type), w = worldByType.get(type);
                if (pairs > 0 && pairs + (long) s.size() * w.size() > PAIR_BUDGET) break;
                pairs += (long) s.size() * w.size();
                for (BlockPos sp : s) {
                    BlockPos r = sp.rotate(rotation);
                    for (BlockPos wp : w) votes.merge(wp.subtract(r), 1, Integer::sum);
                }
            }
            List<BlockPos> candidates = votes.entrySet().stream().sorted(Map.Entry.<BlockPos, Integer>comparingByValue().reversed())
                    .limit(8).map(Map.Entry::getKey).toList();
            for (BlockPos offset : candidates) {
                int hits = 0;
                for (SchematicBlock b : sample) {
                    if (world.get(b.pos().rotate(rotation).offset(offset)) == b.state().getBlock()) hits++;
                }
                double score = (double) hits / sample.size();
                if (best == null || score > best.score) best = new Alignment(rotation, offset, score);
            }
        }
        return best;
    }

    // ---- placing ----

    /** Properties that say how a block was placed (not ones that change while it works, like powered or open). */
    private static final java.util.Set<String> PLACEMENT = java.util.Set.of(
            "facing", "horizontal_facing", "axis", "half", "type", "rotation", "face", "attach_face", "layers", "hinge", "orientation");

    /** Switches that a player flips: block id path to the on/off property. */
    private static final java.util.Map<String, String> CONTROLS = java.util.Map.of(
            "lever", "powered", "powered_toggle_latch", "powering", "powered_latch", "powering");

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState controlsLike(BlockState now, BlockState wanted) {
        String property = CONTROLS.get(BuiltInRegistries.BLOCK.getKey(now.getBlock()).getPath());
        if (property == null) return now;
        for (var p : wanted.getProperties()) {
            if (p.getName().equals(property) && now.hasProperty(p)) {
                return now.setValue((net.minecraft.world.level.block.state.properties.Property) p, (Comparable) wanted.getValue(p));
            }
        }
        return now;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState placedLike(BlockState now, BlockState wanted) {
        BlockState result = now;
        for (var property : wanted.getProperties()) {
            if (PLACEMENT.contains(property.getName()) && result.hasProperty(property)) {
                result = result.setValue((net.minecraft.world.level.block.state.properties.Property) property, (Comparable) wanted.getValue(property));
            }
        }
        return result;
    }

    private static boolean sameLook(CompoundTag a, CompoundTag b) {
        List<String> x = new ArrayList<>(Looks.materials(a)), y = new ArrayList<>(Looks.materials(b));
        java.util.Collections.sort(x);
        java.util.Collections.sort(y);
        return x.equals(y);
    }

    private static CompoundTag tagAt(ServerLevel level, BlockPos pos) {
        var entity = level.getBlockEntity(pos);
        return entity == null ? null : entity.saveWithoutMetadata(level.registryAccess());
    }

    private static ItemStack asItems(BlockState state) {
        Item item = state.getBlock().asItem();
        int count = state.hasProperty(BlockStateProperties.SLAB_TYPE)
                && state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE ? 2 : 1;
        return item == Items.AIR ? ItemStack.EMPTY : new ItemStack(item, count);
    }

    private static int apply(CommandSourceStack source, ServerPlayer player, ServerLevel level, List<Target> targets, boolean preview, boolean all, boolean exact) {
        boolean free = player.getAbilities().instabuild || RESET;
        Map<Item, Integer> have = new HashMap<>();
        Inventory inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty()) have.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        Map<Item, Integer> lacking = new LinkedHashMap<>();
        Map<Item, Integer> used = new HashMap<>();
        Map<Item, Integer> returned = new LinkedHashMap<>();
        List<BlockPos> changed = new ArrayList<>();
        int placed = 0, looks = 0, turned = 0, replaced = 0, blocked = 0, waiting = 0, moving = 0, settingsFilled = 0;
        Map<String, Integer> settingsByBlock = new java.util.TreeMap<>();
        Map<BlockPos, BlockState> carried = Map.of();
        int copies = 0;
        if (!targets.isEmpty()) {
            net.minecraft.world.phys.AABB area = new net.minecraft.world.phys.AABB(targets.get(0).pos());
            for (Target t : targets) area = area.minmax(new net.minecraft.world.phys.AABB(t.pos()));
            carried = Carried.in(level, area);
        }
        MissingData data = MissingData.get(level);
        Undo.Batch undo = new Undo.Batch();
        if (preview) {
            // Fresh red boxes for this build.
            java.util.Set<BlockPos> spots = new java.util.HashSet<>();
            targets.forEach(t -> spots.add(t.pos()));
            data.entries.keySet().removeIf(spots::contains);
        }

        // Belt pieces, by belt: a broken belt is rebuilt whole with Create's own belt code, not piece by piece.
        Map<Long, BlockPos[]> belts = new java.util.HashMap<>();
        Map<BlockPos, BlockState> beltStates = new HashMap<>();
        for (Target target : targets) {
            BlockPos pos = target.pos();
            if (!MissingData.isReadable(level, pos)) continue;
            if (target.look() != null && target.look().contains(Data.BELT)) {
                CompoundTag belt = target.look().getCompound(Data.BELT);
                int length = belt.getInt("Length"), index = belt.getInt("Index");
                if (length > 0 && index >= 0 && index < length) {
                    belts.computeIfAbsent(belt.getLong("Group"), k -> new BlockPos[length])[index] = pos;
                    beltStates.put(pos, target.state());
                }
                continue;
            }
            BlockState away = carried.get(pos);
            if (away != null) {
                // A door, propeller or other moving part owns this spot; its block comes back when it stops.
                BlockState here = level.getBlockState(pos);
                if (here.isAir() || here.canBeReplaced()) {
                    moving++;
                } else if (MissingData.sameKind(here, away)) {
                    // A copy of the moving part's own block, left in its spot (by an older fix): it jams the part.
                    copies++;
                    if (preview) {
                        data.entries.put(pos, new MissingData.Entry(here, MissingData.ownerAt(level, pos)));
                    } else if (all) {
                        ItemStack back = asItems(here);
                        if (!back.isEmpty()) returned.merge(back.getItem(), back.getCount(), Integer::sum);
                        CompoundTag look = tagAt(level, pos);
                        if (look != null && Looks.isLook(look)) Looks.cost(look).forEach(st -> returned.merge(st.getItem(), st.getCount(), Integer::sum));
                        undo.remember(level, pos);
                        level.setBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                        changed.add(pos);
                    }
                }
                continue;
            }
            BlockState now = level.getBlockState(pos);
            List<ItemStack> cost = new ArrayList<>();
            List<ItemStack> refund = new ArrayList<>();
            BlockState newState = null;
            CompoundTag newLook = null;
            boolean isPlace = false, isReplace = false, isLook = false, isTurn = false, isControl = false;

            if (now.is(target.state().getBlock())) {
                if (all) {
                    BlockState fixed = placedLike(now, target.state());
                    if (!fixed.equals(now)) {
                        newState = fixed;
                        isTurn = true;
                    }
                }
                // Exact copy: levers and latches go back to on/off as in the source.
                if (exact) {
                    BlockState base = newState != null ? newState : now;
                    BlockState switched = controlsLike(base, target.state());
                    if (!switched.equals(base)) {
                        newState = switched;
                        isControl = true;
                        settingsFilled++;
                        settingsByBlock.merge(now.getBlock().getName().getString(), 1, Integer::sum);
                    }
                }
                CompoundTag current = tagAt(level, pos);
                if (target.look() != null && Looks.isLook(target.look()) && current != null && Looks.isLook(current)) {
                    if (Looks.isBlank(current)) {
                        isLook = true;
                    } else if (all && !sameLook(current, target.look())) {
                        isLook = true;
                        refund.addAll(Looks.cost(current));
                    }
                    if (isLook) {
                        newLook = target.look();
                        cost.addAll(Looks.cost(target.look()));
                    }
                }
                // Settings that were wiped (a link with no frequency, an empty filter) come back from the source.
                if (!isLook && target.look() != null && !Looks.isLook(target.look()) && !target.look().contains(Data.BELT) && current != null) {
                    CompoundTag merged = current.copy();
                    boolean filled = false;
                    for (String key : target.look().getAllKeys()) {
                        Tag have2 = current.get(key), want = target.look().get(key);
                        boolean empty = have2 == null || have2 instanceof CompoundTag c && c.isEmpty() || have2 instanceof ListTag l && l.isEmpty();
                        boolean wantSomething = want instanceof CompoundTag c2 && !c2.isEmpty() || want instanceof ListTag l2 && !l2.isEmpty();
                        if (empty && wantSomething) {
                            merged.put(key, want.copy());
                            filled = true;
                        }
                    }
                    // Exact copy: every setting goes back to the source (a steam engine's direction, a lever's level...).
                    if (exact) {
                        for (String key : target.look().getAllKeys()) {
                            Tag want = target.look().get(key);
                            if (!want.equals(merged.get(key))) {
                                merged.put(key, want.copy());
                                filled = true;
                            }
                        }
                    }
                    if (filled) {
                        newLook = merged;
                        settingsFilled++;
                        settingsByBlock.merge(now.getBlock().getName().getString(), 1, Integer::sum);
                    }
                }
                if (!isTurn && !isLook && !isControl && newLook == null) continue;
            } else {
                // Variants of the same item (an empty or a lava cauldron, say) are the player's to choose.
                Item sameItem = target.state().getBlock().asItem();
                if (sameItem != Items.AIR && now.getBlock().asItem() == sameItem && !RESET) continue;
                boolean empty = now.isAir() || now.canBeReplaced();
                boolean swappable = all && !empty && now.getDestroySpeed(level, pos) >= 0
                        && (level.getBlockEntity(pos) == null || exact && !keeps(level, pos, now));
                if (!empty && !swappable) {
                    blocked++;
                    continue;
                }
                ItemStack item = asItems(target.state());
                if (item.isEmpty()) continue;
                cost.add(item);
                if (target.look() != null && Looks.isLook(target.look())) cost.addAll(Looks.cost(target.look()));
                if (swappable) {
                    ItemStack old = asItems(now);
                    if (!old.isEmpty()) refund.add(old);
                    isReplace = true;
                } else {
                    isPlace = true;
                }
                newState = target.state();
                newLook = target.look();
            }

            if (!free && !canPay(have, cost)) {
                if (preview && (isPlace || isReplace)) data.entries.put(pos, new MissingData.Entry(target.state(), MissingData.ownerAt(level, pos)));
                cost.forEach(s -> lacking.merge(s.getItem(), s.getCount(), Integer::sum));
                waiting++;
                continue;
            }
            if (!free) {
                cost.forEach(s -> {
                    have.merge(s.getItem(), -s.getCount(), Integer::sum);
                    used.merge(s.getItem(), s.getCount(), Integer::sum);
                });
            }
            refund.forEach(s -> {
                have.merge(s.getItem(), s.getCount(), Integer::sum);
                returned.merge(s.getItem(), s.getCount(), Integer::sum);
            });
            if (preview && (isPlace || isReplace)) data.entries.put(pos, new MissingData.Entry(target.state(), MissingData.ownerAt(level, pos)));
            if (isPlace) placed++;
            if (isReplace) replaced++;
            if (isTurn) turned++;
            if (isLook) looks++;
            if (preview) continue;

            undo.remember(level, pos);
            if (newState != null) {
                level.setBlock(pos, newState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                changed.add(pos);
                if (isControl) {
                    // Let the new signal spread: the lever's neighbours and the block it hangs on.
                    level.updateNeighborsAt(pos, newState.getBlock());
                    for (Direction d : Direction.values()) level.updateNeighborsAt(pos.relative(d), newState.getBlock());
                }
            }
            if (newLook != null) Looks.apply(level, pos, newLook);
        }

        int beltsRebuilt = 0, beltsBlocked = 0;
        net.minecraft.world.item.Item beltItem = net.minecraft.core.registries.BuiltInRegistries.ITEM.get(
                net.minecraft.resources.ResourceLocation.parse("create:belt_connector"));
        for (BlockPos[] chain : belts.values()) {
            if (java.util.Arrays.stream(chain).anyMatch(java.util.Objects::isNull)) continue;
            boolean whole = java.util.Arrays.stream(chain).allMatch(p -> level.getBlockState(p).getBlock().getDescriptionId().equals("block.create.belt"));
            if (whole) continue;
            // Every spot must be free, a shaft, or a leftover belt piece.
            boolean clear = java.util.Arrays.stream(chain).allMatch(p -> {
                BlockState here = level.getBlockState(p);
                String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(here.getBlock()).getPath();
                return here.isAir() || here.canBeReplaced() || id.equals("shaft") || id.equals("belt");
            });
            // In a fix, plain blocks standing in the belt's path are taken out (and given back) to make room.
            List<BlockPos> inTheWay = new ArrayList<>();
            if (!clear && all) {
                boolean movable = true;
                for (BlockPos p : chain) {
                    BlockState here = level.getBlockState(p);
                    String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(here.getBlock()).getPath();
                    if (here.isAir() || here.canBeReplaced() || id.equals("shaft") || id.equals("belt")) continue;
                    CompoundTag tag = tagAt(level, p);
                    boolean plain = here.getDestroySpeed(level, p) >= 0 && !keeps(level, p, here)
                            && (tag == null || Looks.isLook(tag) || exact);
                    if (!plain) movable = false;
                    inTheWay.add(p);
                }
                clear = movable;
            }
            if (!clear || beltItem == Items.AIR) {
                beltsBlocked++;
                continue;
            }
            List<ItemStack> cost = List.of(new ItemStack(beltItem));
            if (!free && !canPay(have, cost)) {
                lacking.merge(beltItem, 1, Integer::sum);
                waiting++;
                continue;
            }
            if (!free) {
                have.merge(beltItem, -1, Integer::sum);
                used.merge(beltItem, 1, Integer::sum);
            }
            for (BlockPos p : inTheWay) {
                BlockState here = level.getBlockState(p);
                ItemStack back = asItems(here);
                if (!back.isEmpty()) returned.merge(back.getItem(), back.getCount(), Integer::sum);
                CompoundTag tag = tagAt(level, p);
                if (tag != null && Looks.isLook(tag)) Looks.cost(tag).forEach(st -> returned.merge(st.getItem(), st.getCount(), Integer::sum));
                if (!preview) {
                    undo.remember(level, p);
                    level.setBlock(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                }
            }
            beltsRebuilt++;
            if (preview) {
                for (BlockPos p : chain) data.entries.put(p, new MissingData.Entry(level.getBlockState(p).isAir()
                        ? net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse("create:belt")).defaultBlockState()
                        : level.getBlockState(p), MissingData.ownerAt(level, p)));
                continue;
            }
            for (BlockPos p : chain) {
                undo.remember(level, p);
                // Leftover pieces of the broken belt go first, so Create can lay the new one.
                if (level.getBlockState(p).getBlock().getDescriptionId().equals("block.create.belt")) {
                    level.setBlock(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                }
            }
            Belts.create(level, chain[0], chain[chain.length - 1], beltStates.get(chain[0]));
            for (BlockPos p : chain) changed.add(p);
        }
        if (beltsRebuilt > 0 || beltsBlocked > 0) {
            player.sendSystemMessage(Component.literal((preview ? "Can rebuild " : "Rebuilt ") + beltsRebuilt + " broken belt(s)"
                    + (beltsBlocked > 0 ? "; " + beltsBlocked + " can't be rebuilt because something is in the belt's way" : "")
                    + (free ? "" : " (1 Mechanical Belt each)")).withStyle(beltsRebuilt > 0 ? ChatFormatting.GREEN : ChatFormatting.GRAY));
        }
        LOGGER.info("{} belts rebuilt {} blocked {}", player.getGameProfile().getName(), beltsRebuilt, beltsBlocked);

        // Exact copy: take out everything in the build that the source doesn't have.
        Map<String, Integer> extras = new java.util.TreeMap<>();
        int keptStorage = 0;
        if (exact && !targets.isEmpty()) {
            java.util.Set<BlockPos> wanted = new java.util.HashSet<>();
            int[] lo = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE}, hi = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
            for (Target t : targets) {
                wanted.add(t.pos());
                lo[0] = Math.min(lo[0], t.pos().getX()); lo[1] = Math.min(lo[1], t.pos().getY()); lo[2] = Math.min(lo[2], t.pos().getZ());
                hi[0] = Math.max(hi[0], t.pos().getX()); hi[1] = Math.max(hi[1], t.pos().getY()); hi[2] = Math.max(hi[2], t.pos().getZ());
            }
            SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
            Iterable<BlockPos> area;
            if (contraption != null && contraption.getPlot().getBoundingBox().contains(lo[0], lo[1], lo[2])) {
                BoundingBox3ic b = contraption.getPlot().getBoundingBox();
                area = BlockPos.betweenClosed(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
            } else {
                area = BlockPos.betweenClosed(lo[0], lo[1], lo[2], hi[0], hi[1], hi[2]);
            }
            for (BlockPos pos : area) {
                if (wanted.contains(pos) || carried.containsKey(pos) || !MissingData.isReadable(level, pos)) continue;
                BlockState now = level.getBlockState(pos);
                if (now.isAir() || now.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock || now.getDestroySpeed(level, pos) < 0) continue;
                if (keeps(level, pos, now)) {
                    keptStorage++;
                    continue;
                }
                extras.merge(now.getBlock().getName().getString(), 1, Integer::sum);
                ItemStack back = asItems(now);
                if (!back.isEmpty()) returned.merge(back.getItem(), back.getCount(), Integer::sum);
                CompoundTag look = tagAt(level, pos);
                if (look != null && Looks.isLook(look)) Looks.cost(look).forEach(st -> returned.merge(st.getItem(), st.getCount(), Integer::sum));
                if (!preview) {
                    undo.remember(level, pos.immutable());
                    level.setBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    changed.add(pos.immutable());
                }
            }
        }
        int extraCount = extras.values().stream().mapToInt(Integer::intValue).sum();
        if (extraCount > 0) {
            player.sendSystemMessage(Component.literal((preview ? "Would remove " : "Removed ") + extraCount + " block(s) that aren't in the source: "
                    + extras.entrySet().stream().map(e -> e.getValue() + "x " + e.getKey()).collect(Collectors.joining(", "))).withStyle(ChatFormatting.YELLOW));
        }
        if (keptStorage > 0) {
            player.sendSystemMessage(Component.literal("Kept " + keptStorage + " storage block(s) that aren't in the source (chests, barrels, vaults, tanks, cauldrons...)")
                    .withStyle(ChatFormatting.GRAY));
        }
        LOGGER.info("{} exact={} extras {} kept storage {}", player.getGameProfile().getName(), exact, extraCount, keptStorage);

        if (!preview) {
            // Give back first, so items returned here can pay for later spots.
            if (!RESET) returned.forEach((item, count) -> give(player, new ItemStack(item, count)));
            if (!free) used.forEach((item, count) -> take(inventory, item, count));
            for (BlockPos pos : changed) level.updateNeighborsAt(pos, level.getBlockState(pos).getBlock());
            Undo.push(data, undo);
            data.verify(level);
        } else {
            data.changed(level);
        }

        int done = placed + looks + turned + replaced;
        String verb = preview ? "Can " : "";
        List<String> parts = new ArrayList<>();
        parts.add((preview ? "put back " : "Put back ") + placed + " block(s)");
        parts.add(looks + " copycat look(s)");
        if (all) {
            parts.add((preview ? "turn " : "turned ") + turned + " block(s) to face the right way");
            parts.add((preview ? "replace " : "replaced ") + replaced + " wrong block(s)");
        }
        StringBuilder text = new StringBuilder(verb + String.join(", ", parts));
        if (!free && !used.isEmpty()) text.append(preview ? "; uses " : "; used ").append(list(used));
        if (!returned.isEmpty() && !RESET) text.append(preview ? "; gives back " : "; gave back ").append(list(returned));
        player.sendSystemMessage(Component.literal(text.toString()).withStyle(done > 0 ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
        LOGGER.info("{} ran {}{}: {}; waiting {} ({}); blocked {}", player.getGameProfile().getName(), preview ? "needs" : "restore",
                all ? " all" : "", text, waiting, list(lacking), blocked);
        if (waiting > 0) {
            player.sendSystemMessage(Component.literal(waiting + " more need items you don't have: " + list(lacking)).withStyle(ChatFormatting.RED));
        }
        if (copies > 0) {
            player.sendSystemMessage(Component.literal(copies + " copied block(s) sit in the path of a moving part (a spinning propeller or open door) and jam it"
                    + (preview ? "; /mb fix removes them" : all ? "; removed them" : "")).withStyle(ChatFormatting.YELLOW));
        }
        if (settingsFilled > 0) {
            String which = settingsByBlock.entrySet().stream().map(e -> e.getValue() + "x " + e.getKey()).collect(Collectors.joining(", "));
            player.sendSystemMessage(Component.literal((preview ? "Can reset " : "Reset ") + "the settings of " + settingsFilled
                    + " block(s) to the source: " + which).withStyle(ChatFormatting.GREEN));
            LOGGER.info("{} settings {}: {}", player.getGameProfile().getName(), preview ? "to reset" : "reset", which);
        }
        if (moving > 0) {
            player.sendSystemMessage(Component.literal(moving + " spot(s) belong to a door or other moving part that's open right now; left alone. Close it and check again.")
                    .withStyle(ChatFormatting.GRAY));
        }
        if (preview && placed + replaced + waiting > 0) {
            player.sendSystemMessage(Component.literal("Missing blocks are marked with red boxes.").withStyle(ChatFormatting.GRAY));
        }
        if (blocked > 0) {
            player.sendSystemMessage(Component.literal(blocked + " spot(s) have a different block in the way; left alone"
                    + (all ? " (it holds items or data)" : ". Add 'all' to swap plain blocks")).withStyle(ChatFormatting.GRAY));
        }
        if (all) {
            // Copycats that are blank in the source too: copy their neighbours.
            done += FillBlank.run(source, preview);
        } else if (done == 0 && waiting == 0 && blocked == 0) {
            player.sendSystemMessage(Component.literal("Nothing missing").withStyle(ChatFormatting.GREEN));
        }
        if (preview) Status.report(player, level, targets.stream().map(Target::pos).toList());
        return done;
    }

    private static final java.util.regex.Pattern STORAGE = java.util.regex.Pattern.compile(
            "chest|barrel|vault|tank|crate|drawer|shulker|toolbox|basin|cauldron|hopper|storage|bin|cabinet|safe|locker|physics_assembler");

    /** Blocks that hold the player's things (items or fluids): exact mode never removes or replaces them. */
    static boolean keeps(ServerLevel level, BlockPos pos, BlockState state) {
        if (RESET) return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().equals("physics_assembler");
        if (state.getBlock() instanceof net.minecraft.world.level.block.AbstractCauldronBlock) return true;
        if (level.getBlockEntity(pos) instanceof net.minecraft.world.Container) return true;
        String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        return STORAGE.matcher(id).find();
    }

    private static void give(ServerPlayer player, ItemStack stack) {
        while (!stack.isEmpty()) {
            ItemStack part = stack.split(stack.getMaxStackSize());
            if (!player.getInventory().add(part) && !part.isEmpty()) player.drop(part, false);
        }
    }

    private static boolean canPay(Map<Item, Integer> have, List<ItemStack> cost) {
        Map<Item, Integer> need = new HashMap<>();
        cost.forEach(s -> need.merge(s.getItem(), s.getCount(), Integer::sum));
        return need.entrySet().stream().allMatch(e -> have.getOrDefault(e.getKey(), 0) >= e.getValue());
    }

    static void take(Inventory inventory, Item item, int count) {
        for (int i = 0; i < inventory.getContainerSize() && count > 0; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.is(item)) {
                int n = Math.min(count, stack.getCount());
                stack.shrink(n);
                count -= n;
            }
        }
        inventory.setChanged();
    }

    static String list(Map<Item, Integer> items) {
        return items.entrySet().stream().sorted(Map.Entry.<Item, Integer>comparingByValue().reversed())
                .map(e -> e.getValue() + "x " + new ItemStack(e.getKey()).getHoverName().getString())
                .collect(Collectors.joining(", "));
    }
}
