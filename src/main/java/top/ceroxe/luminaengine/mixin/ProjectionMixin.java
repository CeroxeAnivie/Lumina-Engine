package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import top.ceroxe.luminaengine.bridge.TerrainBridge;
import top.ceroxe.luminaengine.bridge.FrameDeliveryProbe;
import top.ceroxe.luminaengine.bridge.FrameGenerationInputs;

@Mixin(GameRenderer.class)
abstract class ProjectionMixin {
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;", ordinal = 0), index = 0)
    private Matrix4f projection(Matrix4f projection) {
        TerrainBridge.projection(projection);
        if (FrameDeliveryProbe.available()) FrameGenerationInputs.projection(projection);
        return projection;
    }
}
