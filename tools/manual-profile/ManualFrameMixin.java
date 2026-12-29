package top.ceroxe.luminaengine.manualprofile.mixin;

import top.ceroxe.luminaengine.manualprofile.ManualRecording;
import top.ceroxe.luminaengine.manualprofile.ManualFrameEvent;
import top.ceroxe.luminaengine.manualprofile.ManualPumpTiming;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.benchmark.GlFrameTimeline;

@Mixin(Minecraft.class)
abstract class ManualFrameMixin {
    @Unique private long luminaengine$manualOrdinal;
    @Unique private ManualFrameEvent luminaengine$manualFrame;
    @Unique private ClientLevel luminaengine$lastLevel;
    @Unique private long luminaengine$worldSerial;

    @Inject(method="renderFrame", at=@At("HEAD"))
    private void onBegin(CallbackInfo ci) {
        if (!ManualRecording.active) return;
        Minecraft client = (Minecraft)(Object)this;
        ManualFrameEvent frame = ManualPumpTiming.takeFrame();
        frame.ordinal = ++luminaengine$manualOrdinal;
        frame.inWorld = client.level != null;
        frame.paused = client.isPaused();
        frame.focused = client.isWindowActive();
        frame.cpuStart = System.nanoTime();
        frame.begin();
        if (client.level != luminaengine$lastLevel) {
            luminaengine$lastLevel = client.level;
            ++luminaengine$worldSerial;
        }
        if (frame.inWorld) {
            var camera = client.gameRenderer.mainCamera();
            if (camera.isInitialized() && camera.entity() != null && camera.entity().level() == client.level) {
                var pos = camera.position();
                frame.cameraWorld = luminaengine$worldSerial;
                frame.cameraX = pos.x;
                frame.cameraY = pos.y;
                frame.cameraZ = pos.z;
            }
        }
        luminaengine$manualFrame = frame;
        GlFrameTimeline.begin();
    }

    @Inject(method="renderFrame", at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"))
    private void beforeSubmit(CallbackInfo ci) { GlFrameTimeline.mark(GlFrameTimeline.Point.BEFORE_SUBMIT); }

    @Inject(method="renderFrame", at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V",shift=At.Shift.AFTER))
    private void afterSubmit(CallbackInfo ci) { GlFrameTimeline.mark(GlFrameTimeline.Point.AFTER_SUBMIT); }

    @Inject(method="renderFrame", at=@At("RETURN"))
    private void onEnd(CallbackInfo ci) {
        if (luminaengine$manualFrame == null) return;
        GlFrameTimeline.end();
        luminaengine$manualFrame.cpuEnd = System.nanoTime();
        luminaengine$manualFrame.commit();
        ManualPumpTiming.afterRender(luminaengine$manualFrame.ordinal);
        luminaengine$manualFrame = null;
    }
}
