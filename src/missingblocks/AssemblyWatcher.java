package missingblocks;

import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.api.SubLevelAssemblyHelper.AssemblyTransform;
import dev.ryanhcode.sable.sublevel.SubLevel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.slf4j.Logger;

@EventBusSubscriber(modid = MissingBlocks.ID)
public class AssemblyWatcher {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int SETTLE_TICKS = 20;
    private static final int VERIFY_INTERVAL = 10;
    private static final double MESSAGE_RANGE = 128;

    private record Attached(BlockPos target, BlockState before, BlockState expected, boolean supported) {}

    private static class Pending {
        final ServerLevel source;
        final ServerLevel target;
        final Map<BlockPos, BlockState> moved = new HashMap<>();
        final Map<BlockPos, Attached> attached = new HashMap<>();
        int ticks = SETTLE_TICKS;

        Pending(ServerLevel source, ServerLevel target) {
            this.source = source;
            this.target = target;
        }
    }

    private static final List<Pending> PENDING = new ArrayList<>();

    public static void capture(ServerLevel level, AssemblyTransform transform, Iterable<BlockPos> blocks) {
        Set<BlockPos> sources = new HashSet<>();
        blocks.forEach(pos -> sources.add(pos.immutable()));

        // A block that is moved again before it settled is judged by the newer move. Sable also "moves" spots
        // that just became empty; those are exactly the losses to report, so they stay with the older move.
        List<BlockPos> movedAgain = sources.stream().filter(pos -> !level.getBlockState(pos).isAir()).toList();
        for (Pending other : PENDING) {
            if (other.target == level) movedAgain.forEach(other.moved::remove);
            if (other.source == level) movedAgain.forEach(other.attached::remove);
        }

        Pending pending = new Pending(level, transform.getLevel());
        for (BlockPos pos : sources) {
            BlockState state = level.getBlockState(pos);
            if (!state.isAir() && !(state.getBlock() instanceof LiquidBlock)) {
                pending.moved.put(transform.apply(pos), transform.apply(state));
            }
            for (Direction direction : Direction.values()) {
                BlockPos side = pos.relative(direction);
                if (sources.contains(side) || pending.attached.containsKey(side)) continue;
                BlockState sideState = level.getBlockState(side);
                if (!sideState.canBeReplaced() && !(sideState.getBlock() instanceof FallingBlock)) {
                    pending.attached.put(side, new Attached(transform.apply(side), sideState,
                            transform.apply(sideState), sideState.canSurvive(level, side)));
                }
            }
        }
        PENDING.add(pending);
        carryEntries(level, transform, sources);
        carryBlueprints(level, transform, sources);
        MoveGuard.begin(sources, sources.stream().map(transform::apply).collect(Collectors.toSet()));
    }

    /** Spots already reported on a contraption follow it when it is disassembled or split. */
    private static void carryEntries(ServerLevel level, AssemblyTransform transform, Set<BlockPos> sources) {
        MissingData from = MissingData.get(level);
        if (from.entries.isEmpty()) return;
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Set<BlockPos> carried = new HashSet<>();
        for (BlockPos pos : from.entries.keySet()) {
            for (Direction direction : Direction.values()) {
                if (sources.contains(pos.relative(direction)) && carried.add(pos)) queue.add(pos);
            }
        }
        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            for (Direction direction : Direction.values()) {
                BlockPos side = pos.relative(direction);
                if (from.entries.containsKey(side) && carried.add(side)) queue.add(side);
            }
        }
        if (carried.isEmpty()) return;
        ServerLevel target = transform.getLevel();
        MissingData to = MissingData.get(target);
        Map<BlockPos, MissingData.Entry> relocated = new HashMap<>();
        for (BlockPos pos : carried) {
            BlockState state = from.entries.remove(pos).state();
            BlockPos newPos = transform.apply(pos);
            relocated.put(newPos, new MissingData.Entry(transform.apply(state), MissingData.ownerAt(target, newPos)));
        }
        to.entries.putAll(relocated);
        from.changed(level);
        if (to != from) to.changed(target);
    }

    private static void carryBlueprints(ServerLevel level, AssemblyTransform transform, Set<BlockPos> sources) {
        MissingData from = MissingData.get(level);
        List<Blueprint> moving = from.blueprints.stream().filter(blueprint -> blueprint.movesWith(level, sources)).toList();
        if (moving.isEmpty()) return;
        MissingData to = MissingData.get(transform.getLevel());
        UUID owner = MissingData.ownerAt(transform.getLevel(), transform.apply(sources.iterator().next()));
        from.blueprints.removeAll(moving);
        moving.forEach(blueprint -> to.blueprints.add(blueprint.moved(transform, owner)));
        from.setDirty();
        to.setDirty();
    }

    private static int saveBlueprint(CommandSourceStack source, String name) {
        ServerLevel level = source.getLevel();
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        if (contraption == null) {
            source.sendFailure(Component.literal("No assembled contraption here. Assemble it and stand on it first."));
            return 0;
        }
        MissingData data = MissingData.get(level);
        Blueprint blueprint = Blueprint.of(level, contraption, name);
        data.blueprints.removeIf(blueprint::sameContraption);
        data.blueprints.add(blueprint);
        data.entries.values().removeIf(entry -> contraption.getUniqueId().equals(entry.owner()));
        data.changed(level);
        String tail = name.equals(Blueprint.DEFAULT) ? "" : " " + name;
        source.sendSuccess(() -> Component.literal("Saved this contraption as '" + name + "': " + blueprint.blocks().size()
                + " blocks, " + blueprint.looks().size() + " copycat looks. Restore it with /missingblocks restore"
                + (tail.isEmpty() ? "" : " save" + tail)), false);
        return blueprint.blocks().size();
    }

    private static int checkBlueprint(CommandSourceStack source, String name) {
        ServerLevel level = source.getLevel();
        MissingData data = MissingData.get(level);
        Blueprint blueprint = Blueprint.find(data, level, source.getPosition(), name);
        if (blueprint == null) {
            source.sendFailure(Component.literal("No save called '" + name + "' for a contraption here. Use /missingblocks saves to list them."));
            return 0;
        }
        Map<BlockPos, BlockState> missing = blueprint.findMissing(level);
        missing.forEach((pos, state) -> data.entries.put(pos, new MissingData.Entry(state, blueprint.owner())));
        data.changed(level);
        source.sendSuccess(() -> missing.isEmpty()
                ? Component.literal("All " + blueprint.blocks().size() + " saved blocks are in place").withStyle(ChatFormatting.GREEN)
                : Component.literal(missing.size() + " block(s) missing or different: " + summarize(missing.values()))
                        .withStyle(ChatFormatting.RED), false);
        return missing.size();
    }

    private static void settle(Pending pending) {
        Map<BlockPos, BlockState> missing = new HashMap<>();
        pending.moved.forEach((pos, state) -> {
            if (MissingData.isReadable(pending.target, pos) && !MissingData.sameKind(pending.target.getBlockState(pos), state)) {
                missing.put(pos, state);
            }
        });
        pending.attached.forEach((pos, attached) -> {
            if (!MissingData.isReadable(pending.source, pos)) return;
            BlockState now = pending.source.getBlockState(pos);
            boolean popped = !now.is(attached.before().getBlock());
            boolean leftFloating = attached.supported() && !now.canSurvive(pending.source, pos);
            if (popped || leftFloating) missing.put(attached.target(), attached.expected());
        });
        if (missing.isEmpty()) return;

        MissingData data = MissingData.get(pending.target);
        missing.forEach((pos, state) ->
                data.entries.put(pos, new MissingData.Entry(state, MissingData.ownerAt(pending.target, pos))));
        data.changed(pending.target);

        String summary = summarize(missing.values());
        LOGGER.info("{} block(s) lost during assembly: {}", missing.size(), summary);
        Component message = Component.literal(missing.size() + " block(s) lost during assembly: " + summary)
                .withStyle(ChatFormatting.RED);
        Vec3 where = Sable.HELPER.projectOutOfSubLevel(pending.target, Vec3.atCenterOf(missing.keySet().iterator().next()));
        for (ServerPlayer player : pending.target.players()) {
            if (player.position().closerThan(where, MESSAGE_RANGE)) player.sendSystemMessage(message);
        }
    }

    private static String summarize(Iterable<BlockState> states) {
        Map<String, Integer> counts = new TreeMap<>();
        states.forEach(state -> counts.merge(state.getBlock().getName().getString(), 1, Integer::sum));
        return counts.entrySet().stream().map(e -> e.getValue() + "x " + e.getKey()).collect(Collectors.joining(", "));
    }

    @SubscribeEvent
    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        List<Pending> ready = new ArrayList<>();
        for (Iterator<Pending> it = PENDING.iterator(); it.hasNext(); ) {
            Pending pending = it.next();
            if (pending.target == level && --pending.ticks <= 0) {
                it.remove();
                ready.add(pending);
            }
        }
        ready.forEach(AssemblyWatcher::settle);
        if (level.getGameTime() % VERIFY_INTERVAL == 0) MissingData.get(level).verify(level);
    }

    @SubscribeEvent
    public static void onStopped(ServerStoppedEvent event) {
        PENDING.clear();
    }

    @SubscribeEvent
    public static void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        sync(event);
    }

    @SubscribeEvent
    public static void onChangeDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        sync(event);
    }

    @SubscribeEvent
    public static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        sync(event);
    }

    private static void sync(PlayerEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) MissingData.get(player.serverLevel()).sendTo(player);
    }

    static final com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> SAVES = (context, builder) ->
            net.minecraft.commands.SharedSuggestionProvider.suggest(Blueprint.around(MissingData.get(context.getSource().getLevel()),
                    context.getSource().getLevel(), context.getSource().getPosition()).stream().map(Blueprint::name), builder);

    @SubscribeEvent
    public static void onCommands(RegisterCommandsEvent event) {
        var dispatcher = event.getDispatcher();
        dispatcher.register(tree("missingblocks"));
        dispatcher.register(simple());
    }

    /** The short /mb: four commands, and the schematic is found by itself. */
    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> simple() {
        return Commands.literal("mb")
                .executes(c -> simpleHelp(c.getSource()))
                .then(Commands.literal("check").executes(c -> named(c.getSource(), null, n -> Restore.byName(c.getSource(), n, true, true)))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                                .executes(c -> named(c.getSource(), StringArgumentType.getString(c, "name"), n -> Restore.byName(c.getSource(), n, true, true)))))
                .then(Commands.literal("fix").executes(c -> named(c.getSource(), null, n -> Restore.byName(c.getSource(), n, false, true)))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                                .executes(c -> named(c.getSource(), StringArgumentType.getString(c, "name"), n -> Restore.byName(c.getSource(), n, false, true)))))
                .then(Commands.literal("rebuild").executes(c -> named(c.getSource(), null, n -> Restore.rebuild(c.getSource(), n, false)))
                        .then(Commands.literal("confirm").executes(c -> named(c.getSource(), null, n -> Restore.rebuild(c.getSource(), n, true))))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                                .executes(c -> named(c.getSource(), StringArgumentType.getString(c, "name"), n -> Restore.rebuild(c.getSource(), n, false)))
                                .then(Commands.literal("confirm").executes(c ->
                                        named(c.getSource(), StringArgumentType.getString(c, "name"), n -> Restore.rebuild(c.getSource(), n, true))))))
                .then(Commands.literal("undo").executes(c -> Undo.run(c.getSource())));
    }

    private static int named(CommandSourceStack source, String given, java.util.function.ToIntFunction<String> run) {
        String name = given != null ? given : Restore.autoName(source);
        if (name == null) {
            source.sendFailure(Component.literal("Couldn't tell which schematic this build is. Stand on it, or name it: /mb fix <schematic>"));
            return 0;
        }
        if (given == null) source.sendSystemMessage(Component.literal("Using " + name + " (name another one to switch)").withStyle(ChatFormatting.GRAY));
        else Restore.remember(source, name);
        return run.applyAsInt(name);
    }

    private static int simpleHelp(CommandSourceStack source) {
        String[] lines = {
                "Missing Blocks - stand on your ship and use:",
                "/mb check  - show what's wrong",
                "/mb fix  - make it match its schematic (keeps your storage; uses your items, free in creative)",
                "/mb rebuild  - for a ship placed turned around; then /mb rebuild confirm",
                "/mb undo  - undo the last fix",
                "It finds the matching schematic itself; add a name to pick another, e.g. /mb fix mothership. All commands: /missingblocks"};
        for (int i = 0; i < lines.length; i++) {
            source.sendSystemMessage(Component.literal(lines[i]).withStyle(i == 0 ? ChatFormatting.GOLD : i == lines.length - 1 ? ChatFormatting.GRAY : ChatFormatting.WHITE));
        }
        return 1;
    }

    private static int help(CommandSourceStack source) {
        String[] lines = {
                "Missing Blocks, all commands (the short list is /mb) - stand on or next to your build:",
                "/missingblocks save <name>  - remember it exactly as it is now",
                "/missingblocks check <name>  - show what's different and which items you need",
                "/missingblocks fix <name>  - fix it from that save or schematic (uses your items; free in creative)",
                "/missingblocks check <name> exact / fix <name> exact  - make it a 1:1 copy: also removes blocks you added (keeps chests, vaults, tanks, cauldrons)",
                "/missingblocks reset <name>  - make it exactly the schematic/save: replaces everything, storage too, contents lost (op or creative)",
                "/missingblocks export <name>  - save the ship you're on as a schematic (op or creative)",
                "/missingblocks rebuild <schematic> [confirm] - rebuild a ship placed turned so it faces the schematic's way (op or creative)",
                "/missingblocks undo  - undo the last fix",
                "/missingblocks list  - your saves here and the schematics on the server",
                "/missingblocks delete <name>  - forget a save",
                "/missingblocks clear  - remove the red missing-block markers",
                "<name> can be one of your saves or a schematic file name. Leave it out to use 'default'."};
        for (int i = 0; i < lines.length; i++) {
            source.sendSystemMessage(Component.literal(lines[i]).withStyle(i == 0 ? ChatFormatting.GOLD : i == lines.length - 1 ? ChatFormatting.GRAY : ChatFormatting.WHITE));
        }
        return 1;
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> tree(String name) {
        return Commands.literal(name)
                .executes(context -> help(context.getSource()))
                .then(Commands.literal("help").executes(context -> help(context.getSource())))
                .then(Commands.literal("save").executes(context -> saveBlueprint(context.getSource(), Blueprint.DEFAULT))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(SAVES)
                                .executes(context -> saveBlueprint(context.getSource(), StringArgumentType.getString(context, "name")))))
                .then(Commands.literal("check").executes(context -> check(context.getSource(), Blueprint.DEFAULT))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                                .executes(context -> check(context.getSource(), StringArgumentType.getString(context, "name")))
                                .then(Commands.literal("exact").executes(context ->
                                        Restore.byName(context.getSource(), StringArgumentType.getString(context, "name"), true, true)))))
                .then(Commands.literal("fix").executes(context -> Restore.byName(context.getSource(), Blueprint.DEFAULT, false))
                        .then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                                .executes(context -> Restore.byName(context.getSource(), StringArgumentType.getString(context, "name"), false))
                                .then(Commands.literal("exact").executes(context ->
                                        Restore.byName(context.getSource(), StringArgumentType.getString(context, "name"), false, true)))))
                .then(Commands.literal("reset").then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                        .executes(context -> Restore.reset(context.getSource(), StringArgumentType.getString(context, "name")))))
                .then(Export.command())
                .then(Commands.literal("rebuild").then(Commands.argument("name", StringArgumentType.word()).suggests(Restore.NAMES)
                        .executes(c -> Restore.rebuild(c.getSource(), StringArgumentType.getString(c, "name"), false))
                        .then(Commands.literal("confirm").executes(c -> Restore.rebuild(c.getSource(), StringArgumentType.getString(c, "name"), true)))))
                .then(Commands.literal("undo").executes(context -> Undo.run(context.getSource())))
                .then(Commands.literal("list").executes(context -> {
                    CommandSourceStack source = context.getSource();
                    List<Blueprint> saves = Blueprint.around(MissingData.get(source.getLevel()), source.getLevel(), source.getPosition());
                    source.sendSystemMessage(Component.literal("Saves here: " + (saves.isEmpty() ? "none (use /mb save <name>)"
                            : saves.stream().map(b -> b.name() + " (" + b.blocks().size() + " blocks)").collect(Collectors.joining(", ")))));
                    List<String> schematics = Restore.schematicNames(source);
                    source.sendSystemMessage(Component.literal("Schematics: " + (schematics.isEmpty() ? "none" : String.join(", ", schematics)))
                            .withStyle(ChatFormatting.GRAY));
                    MissingData data = MissingData.get(source.getLevel());
                    if (!data.entries.isEmpty()) {
                        source.sendSystemMessage(Component.literal(data.entries.size() + " marked missing: "
                                + summarize(data.entries.values().stream().map(MissingData.Entry::state).toList())).withStyle(ChatFormatting.RED));
                    }
                    return saves.size();
                }))
                .then(Commands.literal("delete").then(Commands.argument("name", StringArgumentType.word()).suggests(SAVES).executes(context -> {
                    CommandSourceStack source = context.getSource();
                    MissingData data = MissingData.get(source.getLevel());
                    Blueprint save = Blueprint.find(data, source.getLevel(), source.getPosition(), StringArgumentType.getString(context, "name"));
                    if (save == null) {
                        source.sendFailure(Component.literal("No save with that name here. /mb list shows them."));
                        return 0;
                    }
                    data.blueprints.remove(save);
                    data.setDirty();
                    source.sendSuccess(() -> Component.literal("Deleted save '" + save.name() + "'"), false);
                    return 1;
                })))
                .then(Commands.literal("clear").executes(context -> {
                    ServerLevel level = context.getSource().getLevel();
                    MissingData data = MissingData.get(level);
                    int count = data.entries.size();
                    data.entries.clear();
                    data.changed(level);
                    context.getSource().sendSuccess(() -> Component.literal("Cleared " + count + " missing block marker(s)"), true);
                    return count;
                }));
    }

    /** Shows what a fix would do; for a save it also marks the missing blocks with red boxes. */
    private static int check(CommandSourceStack source, String name) {
        if (Blueprint.find(MissingData.get(source.getLevel()), source.getLevel(), source.getPosition(), name) != null) {
            checkBlueprint(source, name);
        }
        return Restore.byName(source, name, true);
    }
}
