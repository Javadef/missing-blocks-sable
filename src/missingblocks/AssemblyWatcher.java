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

    private static int saveBlueprint(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        if (contraption == null) {
            source.sendFailure(Component.literal("No assembled contraption here. Assemble it and stand on it first."));
            return 0;
        }
        MissingData data = MissingData.get(level);
        Blueprint blueprint = Blueprint.of(level, contraption);
        data.blueprints.removeIf(blueprint::sameContraption);
        data.blueprints.add(blueprint);
        data.entries.values().removeIf(entry -> contraption.getUniqueId().equals(entry.owner()));
        data.changed(level);
        source.sendSuccess(() -> Component.literal("Saved this contraption: " + blueprint.blocks().size()
                + " blocks. Use /missingblocks check to compare it later."), false);
        return blueprint.blocks().size();
    }

    private static int checkBlueprint(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        MissingData data = MissingData.get(level);
        SubLevel contraption = Blueprint.contraptionAt(level, source.getPosition());
        Blueprint blueprint = data.blueprints.stream()
                .filter(b -> contraption != null && contraption.getUniqueId().equals(b.owner())).findFirst()
                .or(() -> data.blueprints.stream().filter(b -> b.owner() == null && b.isAround(source.getPosition())).findFirst())
                .orElse(null);
        if (blueprint == null) {
            source.sendFailure(Component.literal("Nothing saved for a contraption here. Use /missingblocks save first."));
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
            if (MissingData.isReadable(pending.target, pos) && !pending.target.getBlockState(pos).is(state.getBlock())) {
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

    @SubscribeEvent
    public static void onCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("missingblocks")
                .then(Commands.literal("save").executes(context -> saveBlueprint(context.getSource())))
                .then(Commands.literal("check").executes(context -> checkBlueprint(context.getSource())))
                .then(Commands.literal("list").executes(context -> {
                    MissingData data = MissingData.get(context.getSource().getLevel());
                    String text = data.entries.isEmpty() ? "No missing blocks"
                            : data.entries.size() + " missing: " + summarize(data.entries.values().stream().map(MissingData.Entry::state).toList());
                    context.getSource().sendSuccess(() -> Component.literal(text), false);
                    return data.entries.size();
                }))
                .then(Commands.literal("clear").executes(context -> {
                    ServerLevel level = context.getSource().getLevel();
                    MissingData data = MissingData.get(level);
                    int count = data.entries.size();
                    data.entries.clear();
                    data.changed(level);
                    context.getSource().sendSuccess(() -> Component.literal("Cleared " + count + " missing block marker(s)"), true);
                    return count;
                })));
    }
}
