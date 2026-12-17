package missingblocks;

import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Rotation;
import net.neoforged.fml.ModList;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** Turning a Sable ship in the world, so a rebuild inside it doesn't change how it sits outside. */
final class Ships {
    private Ships() {}

    /**
     * After the blocks inside the ship at {@code inside} were moved by {@code move} (turned by the inverse of
     * {@code turned}), turns the ship itself so every block is back where it was in the world.
     * Returns a short note for the log, or null if {@code inside} isn't on a ship.
     */
    static String turnBack(ServerLevel level, BlockPos inside, Rotation turned, UnaryOperator<Vector3d> move) {
        if (!ModList.get().isLoaded("sable")) return null;
        return SableSide.turnBack(level, inside, turned, move);
    }

    private static final class SableSide {
        static String turnBack(ServerLevel level, BlockPos inside, Rotation turned, UnaryOperator<Vector3d> move) {
            for (var sub : dev.ryanhcode.sable.api.sublevel.SubLevelContainer.getContainer(level).getAllSubLevels()) {
                if (!(sub instanceof dev.ryanhcode.sable.sublevel.ServerSubLevel ship) || ship.isRemoved()) continue;
                var b = ship.getPlot().getBoundingBox();
                if (inside.getX() < b.minX() || inside.getX() > b.maxX() || inside.getY() < b.minY() || inside.getY() > b.maxY()
                        || inside.getZ() < b.minZ() || inside.getZ() > b.maxZ()) continue;
                var system = dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem.get(level);
                if (system == null) return "no physics system";
                double angle = switch (turned) {
                    case CLOCKWISE_90 -> -Math.PI / 2;
                    case CLOCKWISE_180 -> Math.PI;
                    case COUNTERCLOCKWISE_90 -> Math.PI / 2;
                    default -> 0;
                };
                var pose = ship.logicalPose();
                dev.ryanhcode.sable.companion.math.Pose3d best = null;
                double bestError = Double.MAX_VALUE;
                // Try the turn both ways round and keep the one that puts the blocks back where they were.
                for (double a : new double[] {angle, -angle}) {
                    var after = new dev.ryanhcode.sable.companion.math.Pose3d(pose);
                    after.orientation().mul(new Quaterniond().rotateY(a));
                    Vector3d r = new Vector3d(pose.rotationPoint());
                    Vector3d before = pose.transformPosition(new Vector3d(r));
                    Vector3d now = after.transformPosition(move.apply(new Vector3d(r)));
                    after.position().add(before).sub(now);
                    double error = 0;
                    for (Vector3d probe : new Vector3d[] {new Vector3d(r).add(11, 3, 7), new Vector3d(r).add(-9, -2, 13)}) {
                        error = Math.max(error, pose.transformPosition(new Vector3d(probe)).distance(after.transformPosition(move.apply(new Vector3d(probe)))));
                    }
                    if (error < bestError) { bestError = error; best = after; }
                }
                var pipeline = system.getPipeline();
                pipeline.teleport(ship, best.position(), best.orientation());
                pipeline.resetVelocity(ship);
                return String.format("turned the ship back (off by %.3f blocks)", bestError);
            }
            return null;
        }
    }
}
