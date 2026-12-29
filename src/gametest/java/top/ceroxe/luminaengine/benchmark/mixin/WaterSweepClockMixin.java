package top.ceroxe.luminaengine.benchmark.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import top.ceroxe.luminaengine.GlassSweepGameTest;
import top.ceroxe.luminaengine.WaterSweepGameTest;
import top.ceroxe.luminaengine.renderer.TerrainRenderer;
import top.ceroxe.rt.renderer.api.FrameClock;

/** Keep deterministic capture clocks entirely out of the installed mod. */
@Mixin(value = TerrainRenderer.class, remap = false)
abstract class WaterSweepClockMixin {
    @Redirect(method = "prepareFrame", at = @At(value = "INVOKE",
            target = "Ltop/ceroxe/rt/renderer/api/FrameClock;system()Ltop/ceroxe/rt/renderer/api/FrameClock;"))
    private FrameClock sampleFixtureClock() {
        var glass = GlassSweepGameTest.forensicClock();
        return glass == null ? WaterSweepGameTest.waveClock() : glass;
    }
}
