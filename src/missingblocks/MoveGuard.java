package missingblocks;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;

/**
 * Sable moves a structure one block at a time in arbitrary order. A neighbour update in the middle of that (for example
 * a container telling a comparator its contents changed) makes attached blocks look for a support that is already gone
 * or not placed yet, so they pop off. Updates to blocks in transit are held back; Sable notifies every block itself once
 * all of them are placed.
 */
public class MoveGuard {
    private static volatile Thread mover;
    private static Set<BlockPos> sources = Set.of();
    private static Set<BlockPos> targets = Set.of();

    static void begin(Set<BlockPos> from, Set<BlockPos> to) {
        sources = from;
        targets = new HashSet<>(to);
        mover = Thread.currentThread();
    }

    public static void allPlaced() {
        targets = Set.of();
    }

    public static void end() {
        mover = null;
        sources = Set.of();
        targets = Set.of();
    }

    public static boolean inTransit(BlockPos pos) {
        return mover != null && mover == Thread.currentThread() && (sources.contains(pos) || targets.contains(pos));
    }
}
