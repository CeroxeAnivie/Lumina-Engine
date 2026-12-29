package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.bridge.*;

@Mixin(StagedVertexBuffer.class)
abstract class StagedFeatureCaptureMixin {
    @Shadow private BufferBuilder lastVertexBuilder;
    @Unique private BufferBuilder luminaengine$flushing;
    // Vanilla executeGroup accepts a null ExecuteInfo for an empty draw. Keep
    // the original staging lifetime and all feature cleanup/overlay phases.
    @Inject(method="getExecuteInfo",at=@At("HEAD"),cancellable=true)
    private void replacedWorldGeometry(StagedVertexBuffer.Draw draw,CallbackInfoReturnable<StagedVertexBuffer.ExecuteInfo> result){
        if(FeatureGeometry.replacesDraw(draw))result.setReturnValue(null);
    }
    @Inject(method = "getVertexBuilder", at = @At("RETURN"))
    private void track(StagedVertexBuffer.Draw draw, CallbackInfoReturnable<VertexConsumer> cir) {
        RigidFeatureCapture.track(cir.getReturnValue(), ((FeatureDraw)draw).luminaengine$renderType());
        top.ceroxe.luminaengine.lighting.EquipmentLightCapture.track(cir.getReturnValue());
    }
    @Inject(method = "finishLastVertexBuilder", at = @At("HEAD"))
    private void flush(CallbackInfo ci) {
        luminaengine$flushing=lastVertexBuilder;
        RigidFeatureCapture.flushing(luminaengine$flushing);
        top.ceroxe.luminaengine.lighting.EquipmentLightCapture.flushing(luminaengine$flushing);
    }
    @Inject(method = "finishLastVertexBuilder", at = @At("RETURN"))
    private void flushed(CallbackInfo ci) {
        RigidFeatureCapture.flushed(luminaengine$flushing);
        top.ceroxe.luminaengine.lighting.EquipmentLightCapture.flushed(luminaengine$flushing);luminaengine$flushing=null;
    }

    @Inject(method = "upload", at = @At(value = "INVOKE", shift = At.Shift.AFTER, target =
            "Lnet/minecraft/client/renderer/StagedVertexBuffer;finishLastVertexBuilder()V"))
    private void uploadSampledAnimations(CallbackInfo ci) { VisibleBlockAnimations.flush(); }
}
