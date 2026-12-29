package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Queue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.terrain.LocalChunkPacing;

@Mixin(PacketProcessor.class)
abstract class LocalChunkDrainMixin {
    @Unique private boolean luminaengine$localFrame;
    @Unique private LocalChunkPacing luminaengine$currentPacing;

    @Inject(method = "processQueuedPackets", at = @At("HEAD"))
    private void luminaengine$startDrain(CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        luminaengine$localFrame = client != null && client.packetProcessor() == (Object) this && client.hasSingleplayerServer();
        luminaengine$currentPacing = null;
    }

    @WrapOperation(method = "processQueuedPackets", at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z"))
    private boolean luminaengine$yieldBeforeNextChunk(Queue<?> queue, Operation<Boolean> original) {
        if (!luminaengine$localFrame) return original.call(queue);
        // Stop BEFORE polling. The remaining updates, drops, cache-center moves and respawns must
        // retain their relative order, including during rapid reversals or a dimension change.
        LocalChunkQueuedPacketAccess next = (LocalChunkQueuedPacketAccess) queue.peek();
        if (next == null) return true;
        var packet = next.luminaengine$packet();
        LocalChunkPacing.Work work;
        if (packet instanceof ClientboundLevelChunkWithLightPacket) work = LocalChunkPacing.Work.LOAD;
        else if (packet instanceof ClientboundForgetLevelChunkPacket) work = LocalChunkPacing.Work.UNLOAD;
        else return false;

        if (!(next.luminaengine$listener() instanceof ClientPacketListener listener)
                || !listener.getConnection().isMemoryConnection() || !listener.isAcceptingMessages()) return false;
        LocalChunkPacing pacing = ((LocalChunkPacing.Client) listener).luminaengine$localChunkPacing();
        if (pacing != luminaengine$currentPacing) {
            luminaengine$currentPacing = pacing;
            pacing.beginFrame();
        }
        return pacing.shouldDefer(work);
    }
}
