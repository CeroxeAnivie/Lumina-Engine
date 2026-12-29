package top.ceroxe.luminaengine.benchmark.mixin;

import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hold the vanilla lightmap's block flicker at its neutral value across fixture captures. */
@Mixin(LightmapRenderStateExtractor.class)
abstract class BrightnessLightmapMixin {
    @Shadow private float blockLightFlicker;

    @Inject(method = "tick", at = @At("RETURN"))
    private void luminaengine$stabilizeBrightnessFixture(CallbackInfo callback) {
        if (Boolean.getBoolean("luminaengine.lightBrightnessTest") || Boolean.getBoolean("luminaengine.receiverFixture")) blockLightFlicker = 0;
    }
}
