package top.ceroxe.luminaengine.mixin;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import top.ceroxe.luminaengine.lighting.PacketSkyLightSurface;

@Mixin(ChunkSkyLightSources.class)
public interface PacketSkyLightEdgeAccess extends PacketSkyLightSurface.Destination {
    @Override @Invoker("set") void luminaengine$setSkyEdge(int index, int edgeY);

    @Invoker("isEdgeOccluded") static boolean luminaengine$edgeOccluded(BlockState above, BlockState below) {
        throw new AssertionError();
    }
}
