package top.ceroxe.mcvulkanrt.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.mcvulkanrt.FrameTimings;
import top.ceroxe.mcvulkanrt.diagnostics.StageTiming;

@Mixin(Minecraft.class)
abstract class FrameTimingsMixin {
    @Inject(method = "runTick", at = @At("HEAD"))
    private void mcvulkanrt$frameBegin(boolean advanceGameTime, CallbackInfo ci) {
        StageTiming.beginFrame();
    }
    // Phase boundaries deliberately include the short bookkeeping gaps between calls.
    @Inject(method="runTick",at=@At(value="INVOKE",target="Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void mcvulkanrt$packets(CallbackInfo ci){StageTiming.phase("mc.packets");}
    @Inject(method="runTick",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;runAllTasks()V"))
    private void mcvulkanrt$tasks(CallbackInfo ci){StageTiming.phase("mc.tasks");}
    @Inject(method="runTick",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/texture/TextureManager;tick()V"))
    private void mcvulkanrt$textures(CallbackInfo ci){StageTiming.phase("mc.textureTick");}
    @Inject(method="runTick",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;tick()V"))
    private void mcvulkanrt$tick(CallbackInfo ci){StageTiming.phase("mc.clientTick");}
    @Inject(method="runTick",at=@At(value="INVOKE",target="Lnet/minecraft/client/sounds/SoundManager;updateSource(Lnet/minecraft/client/Camera;)V"))
    private void mcvulkanrt$sound(CallbackInfo ci){StageTiming.phase("mc.soundAndMouse");}
    @Inject(method="renderFrame",at=@At("HEAD"))
    private void mcvulkanrt$surface(CallbackInfo ci){StageTiming.phase("mc.surfaceSetup");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/GpuSurface;acquireNextTexture()V"))
    private void mcvulkanrt$acquire(CallbackInfo ci){StageTiming.phase("mc.acquire");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;pauseIfInactive()V"))
    private void mcvulkanrt$update(CallbackInfo ci){StageTiming.phase("mc.updateAndPick");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/GameRenderer;extract(Lnet/minecraft/client/DeltaTracker;Z)V"))
    private void mcvulkanrt$extract(CallbackInfo ci){StageTiming.phase("mc.extract");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;executePendingTasks()V"))
    private void mcvulkanrt$pending(CallbackInfo ci){StageTiming.phase("mc.pendingGpuTasks");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/GameRenderer;render(Lnet/minecraft/client/DeltaTracker;Z)V"))
    private void mcvulkanrt$render(CallbackInfo ci){StageTiming.phase("mc.render");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/GpuSurface;blitFromTexture(Lcom/mojang/blaze3d/systems/CommandEncoder;Lcom/mojang/blaze3d/textures/GpuTextureView;)V"))
    private void mcvulkanrt$blit(CallbackInfo ci){StageTiming.phase("mc.blit");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"))
    private void mcvulkanrt$submit(CallbackInfo ci){StageTiming.phase("mc.submit");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/GpuSurface;present()V"))
    private void mcvulkanrt$present(CallbackInfo ci){StageTiming.phase("mc.present");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/GpuSurface;present()V",shift=At.Shift.AFTER))
    private void mcvulkanrt$end(CallbackInfo ci){StageTiming.phase("mc.endFrame");}
    @Inject(method="renderFrame",at=@At(value="INVOKE",target="Lnet/minecraft/client/FramerateLimiter;limitDisplayFPS(I)V"))
    private void mcvulkanrt$limit(CallbackInfo ci){StageTiming.phase("mc.frameLimiter");}
    @Inject(method="renderFrame",at=@At("RETURN"))
    private void mcvulkanrt$post(CallbackInfo ci){StageTiming.phase("mc.postRender");}
    @Inject(method = "runTick", at = @At("RETURN"))
    private void frameCompleted(boolean advanceGameTime, CallbackInfo ci) {
        StageTiming.endFrame();
        if (Minecraft.getInstance().level == null) FrameTimings.reset();
        else FrameTimings.completed();
    }
}
