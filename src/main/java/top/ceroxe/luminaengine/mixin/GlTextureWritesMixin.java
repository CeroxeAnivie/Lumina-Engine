package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.textures.GpuTexture;
import java.nio.ByteBuffer;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.diagnostics.StageTiming;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.bridge.GpuTextureContent;

@Mixin(targets="com.mojang.blaze3d.opengl.GlCommandEncoder")
abstract class GlTextureWritesMixin {
    @Shadow @Final private long[] fences;
    @Shadow private long currentSubmitIndex;
    @Unique private StageTiming.Span luminaengine$clientWait;

    // Match the actual vanilla slot, not a guessed one-frame offset. Leave the
    // original wait, flags, timeout and lifetime of the sync object untouched.
    @Inject(method="submit",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/opengl/GlCommandEncoder;awaitSubmit(JJ)Z"))
    private void luminaengine$fenceInserted(CallbackInfo ci){
        if(!StageTiming.ENABLED)return;
        long index=currentSubmitIndex-1;
        try(var span=StageTiming.render("mc.fencePublished")){
            if(span!=null){span.units(index);span.detail("sync="+fences[(int)(index&1)]);}
        }
    }
    @Inject(method="awaitSubmit",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/opengl/GlStateManager;_glClientWaitSync(JIJ)I"))
    private void luminaengine$waitStart(long index,long timeout,CallbackInfoReturnable<Boolean> ci){
        if(!StageTiming.ENABLED)return;
        luminaengine$clientWait=StageTiming.render("mc.fenceWait");
        if(luminaengine$clientWait!=null){
            luminaengine$clientWait.units(index);
            luminaengine$clientWait.detail("sync="+fences[(int)(index&1)]+" timeout="+timeout);
        }
    }
    @Inject(method="awaitSubmit",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/opengl/GlStateManager;_glClientWaitSync(JIJ)I",shift=At.Shift.AFTER))
    private void luminaengine$waitEnd(long index,long timeout,CallbackInfoReturnable<Boolean> ci){
        if(luminaengine$clientWait!=null){luminaengine$clientWait.close();luminaengine$clientWait=null;}
    }

    @Inject(method="writeToTexture",at=@At("RETURN"))
    private void luminaengine$upload(GpuTexture dst,ByteBuffer src,int mip,int layer,int x,int y,int w,int h,CallbackInfo ci){
        if(mip==0)GpuTextureContent.written(dst);
    }
    @Inject(method="copyBufferToTexture",at=@At("RETURN"))
    private void luminaengine$uploadBuffer(GpuBufferSlice src,int sx,int sy,int sw,int sh,GpuTexture dst,
            int x,int y,int w,int h,int mip,int layer,CallbackInfo ci){
        if(mip==0)GpuTextureContent.written(dst);
    }
    @Inject(method="copyTextureToTexture",at=@At("RETURN"))
    private void luminaengine$blit(GpuTexture src,GpuTexture dst,int mip,int x,int y,int sx,int sy,int w,int h,CallbackInfo ci){
        // The current encoder's blit actually binds level zero.
        GpuTextureContent.written(dst);
    }
    @Inject(method="clearColorTexture",at=@At("RETURN"))
    private void luminaengine$clear(GpuTexture color,Vector4fc value,CallbackInfo ci){GpuTextureContent.written(color);}
    @Inject(method="clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;D)V",at=@At("RETURN"))
    private void luminaengine$clearColorDepth(GpuTexture color,Vector4fc value,GpuTexture depth,double depthValue,CallbackInfo ci){
        GpuTextureContent.written(color);
    }
    @Inject(method="clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;DIIII)V",at=@At("RETURN"))
    private void luminaengine$clearRegion(GpuTexture color,Vector4fc value,GpuTexture depth,double depthValue,
            int x,int y,int w,int h,CallbackInfo ci){GpuTextureContent.written(color);}
    @Inject(method="createRenderPass",at=@At("RETURN"))
    private void luminaengine$renderTarget(RenderPassDescriptor descriptor,CallbackInfoReturnable<?> ci){
        // Any attachment is potentially drawn to, even when no clear was requested.
        // Feature selection and readback happen outside the pass on the render thread.
        var colors=descriptor.colorAttachments();
        for(int i=0;i<colors.size();i++){
            var color=colors.get(i);
            if(color!=null)GpuTextureContent.written(color.textureView().texture());
        }
    }
}
