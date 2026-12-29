package top.ceroxe.luminaengine.mixin;

import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public interface LocalChunkQueuedPacketAccess {
    @Accessor("listener") PacketListener luminaengine$listener();
    @Accessor("packet") Packet<?> luminaengine$packet();
}
