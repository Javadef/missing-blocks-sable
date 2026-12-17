package missingblocks;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

/**
 * Helpers for {@code /mb rebuild}: what a container holds is carried over to the same container in the rebuilt
 * build. Contents are put back a second later, once multi-block vaults and tanks have joined up again.
 */
public final class Rebuild {
    private Rebuild() {}

    /** Items and fluids of one container, and where they go in the rebuilt build. */
    public record Contents(BlockPos to, List<ItemStack> items, List<FluidStack> fluids) {}

    private record Pending(ResourceKey<Level> level, java.util.UUID player, int dueTick, List<Contents> contents) {}

    private static final List<Pending> PENDING = new ArrayList<>();

    /** Reads what the containers at these spots hold. Each vault or tank is read once. */
    public static List<Contents> capture(ServerLevel level, Collection<BlockPos> spots, UnaryOperator<BlockPos> moveTo) {
        List<Contents> out = new ArrayList<>();
        Set<BlockPos> seenControllers = new HashSet<>();
        Map<Object, Boolean> seenHandlers = new IdentityHashMap<>();
        for (BlockPos pos : spots) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be == null) continue;
            BlockPos key = ModList.get().isLoaded("create") ? CreateSide.controllerOf(be) : null;
            if (key != null && !seenControllers.add(key)) continue;
            List<ItemStack> items = new ArrayList<>();
            if (be instanceof net.minecraft.world.Container c) {
                for (int i = 0; i < c.getContainerSize(); i++) if (!c.getItem(i).isEmpty()) items.add(c.getItem(i).copy());
            } else {
                IItemHandler h = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
                if (h != null && seenHandlers.put(h, true) == null) {
                    for (int i = 0; i < h.getSlots(); i++) if (!h.getStackInSlot(i).isEmpty()) items.add(h.getStackInSlot(i).copy());
                }
            }
            List<FluidStack> fluids = new ArrayList<>();
            IFluidHandler f = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, null);
            if (f != null && seenHandlers.put(f, true) == null) {
                for (int i = 0; i < f.getTanks(); i++) if (!f.getFluidInTank(i).isEmpty()) fluids.add(f.getFluidInTank(i).copy());
            }
            if (!items.isEmpty() || !fluids.isEmpty()) out.add(new Contents(moveTo.apply(key != null ? key : pos), items, fluids));
        }
        return out;
    }

    public static int itemCount(List<Contents> contents) {
        return contents.stream().mapToInt(c -> c.items().stream().mapToInt(ItemStack::getCount).sum()).sum();
    }

    /** Takes moving parts (doors, propellers) and glue off the old build; the rebuilt one gets fresh ones. */
    public static int clearMovingParts(ServerLevel level, AABB area) {
        return ModList.get().isLoaded("create") ? CreateSide.clear(level, area) : 0;
    }

    public static void putBackLater(ServerLevel level, ServerPlayer player, List<Contents> contents) {
        if (contents.isEmpty()) return;
        PENDING.add(new Pending(level.dimension(), player.getUUID(), level.getServer().getTickCount() + 20, contents));
    }

    /** Called every server tick. */
    public static void tick(MinecraftServer server) {
        if (PENDING.isEmpty()) return;
        for (Pending p : new ArrayList<>(PENDING)) {
            if (server.getTickCount() < p.dueTick()) continue;
            PENDING.remove(p);
            ServerLevel level = server.getLevel(p.level());
            ServerPlayer player = server.getPlayerList().getPlayer(p.player());
            if (level == null) continue;
            int items = 0, leftover = 0, fluids = 0;
            for (Contents c : p.contents()) {
                IItemHandler h = level.getCapability(Capabilities.ItemHandler.BLOCK, c.to(), null);
                for (ItemStack stack : c.items()) {
                    ItemStack rest = h == null ? stack : ItemHandlerHelper.insertItemStacked(h, stack.copy(), false);
                    items += stack.getCount() - rest.getCount();
                    if (!rest.isEmpty()) {
                        leftover += rest.getCount();
                        if (player != null && !player.getInventory().add(rest)) player.drop(rest, false);
                        else if (player == null) net.minecraft.world.Containers.dropItemStack(level, c.to().getX(), c.to().getY() + 1, c.to().getZ(), rest);
                    }
                }
                IFluidHandler f = level.getCapability(Capabilities.FluidHandler.BLOCK, c.to(), null);
                if (f != null) for (FluidStack fluid : c.fluids()) fluids += f.fill(fluid.copy(), IFluidHandler.FluidAction.EXECUTE);
            }
            String text = "Rebuild: put " + items + " item(s) and " + fluids + " mB of fluid back into the containers"
                    + (leftover > 0 ? "; " + leftover + " item(s) didn't fit and went to your inventory" : "");
            Restore.LOGGER.info("rebuild contents: {}", text);
            if (player != null) player.sendSystemMessage(Component.literal(text).withStyle(leftover > 0 ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        }
    }

    /** Separate class so Create's classes only load when Create is installed. */
    private static final class CreateSide {
        static BlockPos controllerOf(BlockEntity be) {
            if (be instanceof com.simibubi.create.foundation.blockEntity.IMultiBlockEntityContainer m) {
                BlockPos c = m.isController() ? be.getBlockPos() : m.getController();
                return c != null ? c : be.getBlockPos();
            }
            return null;
        }

        static int clear(ServerLevel level, AABB area) {
            int n = 0;
            for (var e : level.getEntitiesOfClass(com.simibubi.create.content.contraptions.AbstractContraptionEntity.class, area.inflate(16))) {
                e.discard();
                n++;
            }
            for (var e : level.getEntitiesOfClass(com.simibubi.create.content.contraptions.glue.SuperGlueEntity.class, area.inflate(1))) e.discard();
            return n;
        }
    }
}
