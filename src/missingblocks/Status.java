package missingblocks;

import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;

/** Part of {@code /mb check}: how the ship's blaze burners and boilers are doing, so a ship that won't start can be read at a glance. */
public final class Status {
    private Status() {}

    public static void report(ServerPlayer player, ServerLevel level, Collection<BlockPos> positions) {
        if (!ModList.get().isLoaded("create")) return;
        CreateSide.report(player, level, positions);
    }

    /** Separate class so Create's classes only load when Create is installed. */
    private static final class CreateSide {
        static void report(ServerPlayer player, ServerLevel level, Collection<BlockPos> positions) {
            Map<com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel, Integer> heat =
                    new EnumMap<>(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel.class);
            int burners = 0, creative = 0, lowestFuel = Integer.MAX_VALUE;
            java.util.Set<BlockPos> boilers = new java.util.HashSet<>();
            for (BlockPos pos : positions) {
                if (!MissingData.isReadable(level, pos)) continue;
                var entity = level.getBlockEntity(pos);
                if (entity != null && level.getBlockState(pos).hasProperty(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HEAT_LEVEL)) {
                    burners++;
                    heat.merge(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.getHeatLevelOf(level.getBlockState(pos)), 1, Integer::sum);
                    net.minecraft.nbt.CompoundTag data = entity.saveWithoutMetadata(level.registryAccess());
                    int fuel = data.getInt("burnTimeRemaining");
                    if (data.getBoolean("isCreative")) creative++;
                    else if (fuel > 0) lowestFuel = Math.min(lowestFuel, fuel);
                } else if (entity instanceof com.simibubi.create.content.fluids.tank.FluidTankBlockEntity tank) {
                    var controller = tank.getControllerBE();
                    if (controller != null && (controller.boiler.attachedEngines > 0 || controller.boiler.activeHeat > 0 || controller.boiler.passiveHeat)) {
                        boilers.add(controller.getBlockPos());
                    }
                }
            }
            if (burners > 0) {
                StringBuilder line = new StringBuilder("Blaze burners: " + burners);
                StringBuilder parts = new StringBuilder();
                heat.forEach((h, n) -> parts.append(parts.length() == 0 ? "" : ", ").append(n).append(' ').append(describe(h)));
                line.append(" (").append(parts).append(")");
                if (creative > 0) line.append(", ").append(creative).append(" creative");
                if (lowestFuel != Integer.MAX_VALUE) line.append(". Least fuel left: ").append(lowestFuel / 20).append(" s");
                int unlit = heat.getOrDefault(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel.NONE, 0)
                        + heat.getOrDefault(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel.SMOULDERING, 0);
                player.sendSystemMessage(Component.literal(line.toString()).withStyle(unlit == 0 ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
                Restore.LOGGER.info("{} status: {}", player.getGameProfile().getName(), line);
            }
            for (BlockPos pos : boilers) {
                if (!(level.getBlockEntity(pos) instanceof com.simibubi.create.content.fluids.tank.FluidTankBlockEntity tank)) continue;
                var boiler = tank.boiler;
                int waterLevel = boiler.getMaxHeatLevelForWaterSupply();
                String state;
                ChatFormatting colour;
                if (boiler.activeHeat == 0 && !boiler.passiveHeat) {
                    state = "no heat: the burners under it need fuel";
                    colour = ChatFormatting.RED;
                } else if (waterLevel == 0) {
                    state = "no water: its water pump isn't turning or isn't connected";
                    colour = ChatFormatting.RED;
                } else if (waterLevel < Math.min(boiler.activeHeat, boiler.getMaxHeatLevelForBoilerSize(tank.getTotalTankSize()))) {
                    state = "short of water: only enough for level " + waterLevel;
                    colour = ChatFormatting.YELLOW;
                } else {
                    state = "running at level " + Math.min(waterLevel, Math.min(boiler.activeHeat, boiler.getMaxHeatLevelForBoilerSize(tank.getTotalTankSize())));
                    colour = ChatFormatting.GREEN;
                }
                String text = "Boiler: heat " + boiler.activeHeat + (boiler.passiveHeat ? " (passive)" : "")
                        + ", water for level " + waterLevel + ", " + boiler.attachedEngines + " engine(s) - " + state;
                player.sendSystemMessage(Component.literal(text).withStyle(colour));
                Restore.LOGGER.info("{} status: {}", player.getGameProfile().getName(), text);
            }
        }

        private static String describe(com.simibubi.create.content.processing.burner.BlazeBurnerBlock.HeatLevel h) {
            return switch (h) {
                case NONE -> "empty";
                case SMOULDERING -> "out of fuel";
                case FADING -> "running out";
                case KINDLED -> "lit";
                case SEETHING -> "seething";
            };
        }
    }
}
