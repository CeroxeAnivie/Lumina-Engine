package top.ceroxe.luminaengine.benchmark.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.WaterfallCoverage;
import net.minecraft.client.renderer.LevelRenderer;

final class WaterfallCoverageMixin {
    private WaterfallCoverageMixin() {}

    @Mixin(LevelRenderer.class)
    static abstract class World {
        @Inject(method = "render", at = @At("RETURN"), order = 2000)
        private void afterWorld(CallbackInfo ci) { WaterfallCoverage.worldFinished(); }
    }

    @Mixin(Minecraft.class)
    static abstract class Display {
        @Inject(method = "renderFrame", at = @At("HEAD"))
        private void beginPresentation(CallbackInfo ci) { WaterfallCoverage.newDisplayFrame(); }

        @Inject(method = "renderFrame", at = @At(value = "INVOKE",
                target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V", shift = At.Shift.AFTER))
        private void afterPresent(CallbackInfo ci) { WaterfallCoverage.presented(); }
    }
}
