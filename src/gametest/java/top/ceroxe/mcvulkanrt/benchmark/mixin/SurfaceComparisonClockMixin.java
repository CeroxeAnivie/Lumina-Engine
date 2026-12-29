package top.ceroxe.mcvulkanrt.benchmark.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import top.ceroxe.mcvulkanrt.bridge.TerrainWind;

/** The same authored wind pose for paired camera sweeps, without disabling plant motion in the mod. */
@Mixin(value = TerrainWind.class, remap = false)
abstract class SurfaceComparisonClockMixin {
    @ModifyVariable(method = "currentFrame", at = @At("STORE"), ordinal = 1)
    private static double mcvulkanrt$pairedSurfaceTime(double seconds) {
        return Boolean.getBoolean("mcvulkanrt.receiverFixture") ? 30.0 : seconds;
    }
}
