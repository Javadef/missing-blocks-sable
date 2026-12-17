package missingblocks;

import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The settings of a block (a lever's level, a link's frequency, a sign's text, a sensor's config...), without
 * anything that would hand out free items or confuse a machine: contents, fuel, fluids, held items, rotation
 * state, and links to other blocks by position.
 */
public final class Data {
    private static final Set<String> DROP = Set.of(
            // contents: copying these would duplicate items, fuel or fluids
            "Items", "Inventory", "HeldItem", "Item", "ItemPosition", "OutputBuffer", "TankContent", "Tanks", "Boiler",
            "Stomach", "burnTimeRemaining", "fuelLevel", "BurnTime", "CookTime", "CookTimeTotal", "RecipesUsed",
            "HeldBox", "InsertedBox", "QueuedExitingPackages", "TravellingPackages", "LoopingPackages", "ReceivedPayments",
            // running state: the machine works this out again by itself
            "Network", "Source", "Speed", "NeedsSpeedUpdate", "ConnectedToExtraKinetics", "Running", "Angle", "RotationSpeed",
            "LastGenerated", "GeneratedSpeed", "TargetAngle", "InUse", "TorsionSpringOutput", "MovementProgress", "Phase",
            "Owner", "ChangeTimer", "Timer", "InstructionProgress", "InstructionIndex", "ProcessingTicks", "TransferCooldown",
            // links to other blocks by position, which may not be true here
            "Controller", "IsController", "Index", "Length", "LastKnownPos", "LastKnownPosition",
            "EnginePos", "LinkedGauges", "OwnStrand",
            // readings that machines and redstone work out by themselves while running
            "OutputSignal", "Powers", "Angle1", "Angle2", "Angle3", "Vel1", "Vel2", "Vel3", "x_angle", "zz_angle",
            "AdjustedVelocity", "SignedRedstoneStrength", "Oversaturated", "ReceivedChanged", "Transmit", "Receive", "Value",
            "IsPowered", "SignalStrength", "FlowScore", "DisassemblySlowdown", "Backwards", "BottomAirFlowDistance", "Pull",
            "Push", "RedstoneStrength", "Signal", "ExtraCogwheel", "Direction", "EnginePower", "EngineType", "PrevPowered",
            "north", "south", "east", "west", "up", "down", "neoforge:attachments");

    private Data() {}

    /** The settings worth restoring from a block's data, or null if there are none. */
    public static CompoundTag settings(BlockState state, CompoundTag tag) {
        if (tag == null) return null;
        if (Looks.isLook(tag)) return Looks.isBlank(tag) ? null : tag;
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
        // Multi-block parts (belts, tanks, vaults) only make sense together with their neighbours.
        if (id.equals("belt")) return beltInfo(tag);
        if (id.contains("fluid_tank") || id.contains("vault")) return null;
        // Chain conveyor links are offsets to the other end; only their own list is kept here.
        if (!id.equals("chain_conveyor")) tag = withoutKey(tag, "Connections");
        CompoundTag kept = new CompoundTag();
        for (String key : tag.getAllKeys()) {
            if (!DROP.contains(key) && !DROP.contains(key + "@" + id) && !key.equals("id") && !key.equals("x") && !key.equals("y") && !key.equals("z")
                    && !key.equals("keepPacked")) {
                kept.put(key, tag.get(key).copy());
            }
        }
        return kept.isEmpty() ? null : kept;
    }

    private static CompoundTag withoutKey(CompoundTag tag, String key) {
        if (!tag.contains(key)) return tag;
        CompoundTag copy = tag.copy();
        copy.remove(key);
        return copy;
    }

    /** Which belt a belt piece belongs to and where in it: enough to rebuild the belt with Create's own code. */
    private static CompoundTag beltInfo(CompoundTag tag) {
        var controller = net.minecraft.nbt.NbtUtils.readBlockPos(tag, "Controller");
        if (controller.isEmpty() || !tag.contains("Length")) return null;
        CompoundTag belt = new CompoundTag();
        belt.putLong("Group", controller.get().asLong());
        belt.putInt("Index", tag.getInt("Index"));
        belt.putInt("Length", tag.getInt("Length"));
        CompoundTag out = new CompoundTag();
        out.put(BELT, belt);
        return out;
    }

    public static final String BELT = "MissingBlocksBelt";

    /** What /mb save remembers for the block at a position. */
    public static CompoundTag read(ServerLevel level, BlockPos pos) {
        BlockEntity entity = level.getBlockEntity(pos);
        if (entity == null) return null;
        BlockState state = level.getBlockState(pos);
        if (!Looks.isLook(entity.saveWithoutMetadata(level.registryAccess())) && Restore.keeps(level, pos, state)) return null;
        return settings(state, entity.saveWithoutMetadata(level.registryAccess()));
    }
}
