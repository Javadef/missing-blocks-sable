package missingblocks;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

public record MissingPayload(ResourceKey<Level> dimension, List<Spot> spots) implements CustomPacketPayload {
    public static final int MAX_SPOTS = 8192;
    public static final Type<MissingPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(MissingBlocks.ID, "missing"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MissingPayload> CODEC = StreamCodec.composite(
            ResourceKey.streamCodec(Registries.DIMENSION), MissingPayload::dimension,
            Spot.CODEC.apply(ByteBufCodecs.list(MAX_SPOTS)), MissingPayload::spots,
            MissingPayload::new);

    public static volatile MissingPayload latest;

    public record Spot(BlockPos pos, BlockState state) {
        static final StreamCodec<RegistryFriendlyByteBuf, Spot> CODEC = StreamCodec.composite(
                BlockPos.STREAM_CODEC, Spot::pos,
                ByteBufCodecs.idMapper(Block.BLOCK_STATE_REGISTRY), Spot::state,
                Spot::new);
    }

    @Override
    public Type<MissingPayload> type() {
        return TYPE;
    }
}
