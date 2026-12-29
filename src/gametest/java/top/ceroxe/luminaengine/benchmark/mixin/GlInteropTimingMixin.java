package top.ceroxe.luminaengine.benchmark.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.benchmark.CpuFrameTimeline;
import top.ceroxe.luminaengine.benchmark.GlFrameTimeline;
import top.ceroxe.luminaengine.bridge.WorldFrameHandoff;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldFrameLease;

@Mixin(value=WorldFrameHandoff.class,remap=false)
abstract class GlInteropTimingMixin {
    private static final String READY="Lorg/lwjgl/opengl/EXTSemaphore;glWaitSemaphoreEXT(I[I[I[I)V";
    @Inject(method="present",at=@At(value="INVOKE",target=READY))
    private void beforeReady(RtxptWorldFrameLease lease, RenderTarget target, CallbackInfoReturnable<Boolean> ci){
        long sequence=lease.frame().sequence();
        CpuFrameTimeline.sequence(sequence);
        GlFrameTimeline.sequence(sequence);
        GlFrameTimeline.mark(GlFrameTimeline.Point.BEFORE_READY);
    }
    @Inject(method="present",at=@At(value="INVOKE",target=READY,shift=At.Shift.AFTER))
    private void afterReady(CallbackInfoReturnable<Boolean> ci){GlFrameTimeline.mark(GlFrameTimeline.Point.AFTER_READY);}
    @Inject(method="present",at=@At("RETURN"))
    private void afterCommit(CallbackInfoReturnable<Boolean> ci){
        if(ci.getReturnValueZ())GlFrameTimeline.mark(GlFrameTimeline.Point.AFTER_COPY);
    }
}
