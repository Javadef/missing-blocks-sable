package missingblocks;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

@Mod(MissingBlocks.ID)
public class MissingBlocks {
    public static final String ID = "missingblocks";

    public MissingBlocks(IEventBus modBus) {
        modBus.addListener(RegisterPayloadHandlersEvent.class, event -> event.registrar("1").optional()
                .playToClient(MissingPayload.TYPE, MissingPayload.CODEC, (payload, context) -> MissingPayload.latest = payload));
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.ServerTickEvent.Post.class,
                event -> Rebuild.tick(event.getServer()));
    }
}
