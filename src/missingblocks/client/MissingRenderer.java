package missingblocks.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalDouble;
import missingblocks.MissingBlocks;
import missingblocks.MissingPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3d;
import org.lwjgl.opengl.GL11;

@EventBusSubscriber(modid = MissingBlocks.ID, value = Dist.CLIENT)
public class MissingRenderer {
    private static final double RANGE = 256;
    private static final double GHOST_RANGE = 96;
    private static final double LABEL_RANGE = 24;
    private static final float GHOST_ALPHA = 0.8f;
    /** Keeps the box faces from flickering against neighbouring blocks. */
    private static final float INSET = 0.002f;

    private abstract static class Types extends RenderType {
        static final RenderType FILL = create("missingblocks_fill", DefaultVertexFormat.POSITION_COLOR,
                VertexFormat.Mode.QUADS, 1536, false, true, CompositeState.builder()
                        .setShaderState(POSITION_COLOR_SHADER)
                        .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(NO_CULL)
                        .setDepthTestState(NO_DEPTH_TEST)
                        .createCompositeState(false));
        static final RenderType LINES = create("missingblocks_lines", DefaultVertexFormat.POSITION_COLOR_NORMAL,
                VertexFormat.Mode.LINES, 1536, false, false, CompositeState.builder()
                        .setShaderState(RENDERTYPE_LINES_SHADER)
                        .setLineState(new RenderStateShard.LineStateShard(OptionalDouble.of(6)))
                        .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(NO_CULL)
                        .setDepthTestState(NO_DEPTH_TEST)
                        .createCompositeState(false));
        static final RenderType GHOST = create("missingblocks_ghost", DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.QUADS, 1536, false, true, CompositeState.builder()
                        .setShaderState(RENDERTYPE_ENTITY_TRANSLUCENT_CULL_SHADER)
                        .setTextureState(BLOCK_SHEET_MIPPED)
                        .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                        .setLightmapState(LIGHTMAP)
                        .setOverlayState(OVERLAY)
                        .createCompositeState(false));

        private Types() {
            super(null, null, null, 0, false, false, null, null);
        }
    }

    /** {@code toCamera} maps the unit cube of the block to camera-relative space. */
    private record Marker(BlockState state, Matrix4f toCamera, Vector3d center, double distance) {}

    private record FadingConsumer(VertexConsumer target) implements VertexConsumer {
        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            target.addVertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            target.setColor(red, green, blue, (int) (alpha * GHOST_ALPHA));
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            target.setUv(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            target.setUv1(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            target.setUv2(u, v);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            target.setNormal(x, y, z);
            return this;
        }
    }

    @SubscribeEvent
    public static void onLeave(ClientPlayerNetworkEvent.LoggingOut event) {
        MissingPayload.latest = null;
    }

    /** Runs after shader packs have finished their image, so nothing in the world can cover the markers. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRender(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) return;
        Minecraft mc = Minecraft.getInstance();
        MissingPayload missing = MissingPayload.latest;
        if (mc.level == null || missing == null || missing.spots().isEmpty()
                || !missing.dimension().equals(mc.level.dimension())) return;

        List<Marker> markers = collect(mc, missing, event.getCamera().getPosition(),
                event.getPartialTick().getGameTimeDeltaPartialTick(false));
        if (markers.isEmpty()) return;

        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.mul(event.getModelViewMatrix());
        RenderSystem.applyModelViewMatrix();
        mc.getMainRenderTarget().bindWrite(false);
        // Vanilla clears depth right after this stage; doing it first lets ghosts ignore the world but not themselves.
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);

        PoseStack poseStack = new PoseStack();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        for (Marker marker : markers) {
            if (marker.distance() < GHOST_RANGE) ghost(mc.getBlockRenderer(), poseStack, buffers, marker);
        }
        buffers.endBatch();
        float pulse = 0.5f + 0.5f * (float) Math.sin(System.currentTimeMillis() % 2000 / 2000.0 * Math.PI * 2);
        for (Marker marker : markers) box(poseStack, buffers.getBuffer(Types.FILL), marker, (int) (60 + 50 * pulse));
        buffers.endBatch(Types.FILL);
        for (Marker marker : markers) outline(poseStack, buffers.getBuffer(Types.LINES), marker);
        buffers.endBatch(Types.LINES);
        for (Marker marker : markers) {
            if (marker.distance() < LABEL_RANGE) label(mc, poseStack, buffers, event, marker);
        }
        buffers.endBatch();

        modelView.popMatrix();
        RenderSystem.applyModelViewMatrix();
    }

    private static List<Marker> collect(Minecraft mc, MissingPayload missing, Vec3 camera, float partialTick) {
        List<Marker> markers = new ArrayList<>();
        for (MissingPayload.Spot spot : missing.spots()) {
            BlockPos pos = spot.pos();
            ClientSubLevel subLevel = Sable.HELPER.getContainingClient(pos);
            if (subLevel == null && Sable.HELPER.isInPlotGrid(mc.level, pos.getX() >> 4, pos.getZ() >> 4)) continue;
            Vector3d origin = toCamera(subLevel, partialTick, camera, pos.getX(), pos.getY(), pos.getZ());
            Vector3d center = toCamera(subLevel, partialTick, camera, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            double distance = center.length();
            if (distance > RANGE) continue;
            Vector3d x = toCamera(subLevel, partialTick, camera, pos.getX() + 1, pos.getY(), pos.getZ()).sub(origin);
            Vector3d y = toCamera(subLevel, partialTick, camera, pos.getX(), pos.getY() + 1, pos.getZ()).sub(origin);
            Vector3d z = toCamera(subLevel, partialTick, camera, pos.getX(), pos.getY(), pos.getZ() + 1).sub(origin);
            Matrix4f matrix = new Matrix4f(
                    (float) x.x, (float) x.y, (float) x.z, 0,
                    (float) y.x, (float) y.y, (float) y.z, 0,
                    (float) z.x, (float) z.y, (float) z.z, 0,
                    (float) origin.x, (float) origin.y, (float) origin.z, 1);
            markers.add(new Marker(spot.state(), matrix, center, distance));
        }
        markers.sort(Comparator.comparingDouble(Marker::distance).reversed());
        return markers;
    }

    private static Vector3d toCamera(ClientSubLevel subLevel, float partialTick, Vec3 camera, double x, double y, double z) {
        Vector3d point = new Vector3d(x, y, z);
        if (subLevel != null) subLevel.renderPose(partialTick).transformPosition(point);
        return point.sub(camera.x, camera.y, camera.z);
    }

    private static void ghost(BlockRenderDispatcher renderer, PoseStack poseStack, MultiBufferSource buffers, Marker marker) {
        BlockState state = marker.state();
        poseStack.pushPose();
        poseStack.mulPose(marker.toCamera());
        if (state.getRenderShape() == RenderShape.MODEL) {
            renderer.getModelRenderer().renderModel(poseStack.last(), new FadingConsumer(buffers.getBuffer(Types.GHOST)),
                    state, renderer.getBlockModel(state), 1, 1, 1, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
        } else {
            renderer.renderSingleBlock(state, poseStack, buffers, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
        }
        poseStack.popPose();
    }

    private static final int[][] FACES = {{0, 1, 3, 2}, {4, 5, 7, 6}, {0, 1, 5, 4}, {2, 3, 7, 6}, {0, 2, 6, 4}, {1, 3, 7, 5}};

    private static float corner(int corner, int axis) {
        return (corner >> axis & 1) == 0 ? -INSET : 1 + INSET;
    }

    private static void box(PoseStack poseStack, VertexConsumer fill, Marker marker, int alpha) {
        poseStack.pushPose();
        poseStack.mulPose(marker.toCamera());
        for (int[] face : FACES) {
            for (int i : face) {
                fill.addVertex(poseStack.last(), corner(i, 0), corner(i, 1), corner(i, 2)).setColor(255, 30, 30, alpha);
            }
        }
        poseStack.popPose();
    }

    private static void outline(PoseStack poseStack, VertexConsumer lines, Marker marker) {
        poseStack.pushPose();
        poseStack.mulPose(marker.toCamera());
        for (int i = 0; i < 8; i++) {
            for (int axis = 0; axis < 3; axis++) {
                if ((i >> axis & 1) != 0) continue;
                for (int end : new int[] {i, i | 1 << axis}) {
                    lines.addVertex(poseStack.last(), corner(end, 0), corner(end, 1), corner(end, 2))
                            .setColor(255, 60, 60, 255)
                            .setNormal(poseStack.last(), axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0);
                }
            }
        }
        poseStack.popPose();
    }

    private static void label(Minecraft mc, PoseStack poseStack, MultiBufferSource buffers, RenderLevelStageEvent event,
                              Marker marker) {
        var name = marker.state().getBlock().getName();
        float scale = (float) Math.max(0.02, marker.distance() * 0.004);
        poseStack.pushPose();
        poseStack.translate(marker.center().x, marker.center().y + 0.8, marker.center().z);
        poseStack.mulPose(event.getCamera().rotation());
        poseStack.scale(scale, -scale, scale);
        mc.font.drawInBatch(name, -mc.font.width(name) / 2f, -4, 0xFFFFFFFF, false, poseStack.last().pose(), buffers,
                Font.DisplayMode.SEE_THROUGH, 0x80000000, LightTexture.FULL_BRIGHT);
        poseStack.popPose();
    }
}
