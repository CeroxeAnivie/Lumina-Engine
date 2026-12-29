package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.AtmosphericMedium;
import top.ceroxe.luminaengine.diagnostics.WorldFaultTrace;

@Mixin(AtmosphericFogEnvironment.class)
abstract class RainFogStepMixin {
    @Shadow private float rainFogMultiplier;

    @ModifyExpressionValue(method = "updateRainFogState", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/DeltaTracker;getGameTimeDeltaTicks()F"))
    private float luminaengine$boundRainStep(float ticks) {
        float step = AtmosphericMedium.rainStepTicks(ticks);
        if (WorldFaultTrace.ENABLED) WorldFaultTrace.log("rain.before", "envId=" + System.identityHashCode(this)
                + " rawTicks=" + ticks + " stepTicks=" + step + " rawWeight=" + ticks * .2f + " weight=" + step * .2f
                + " multiplier=" + rainFogMultiplier + " rawErrorGain=" + (1f - ticks * .2f));
        return step;
    }

    @Inject(method = "updateRainFogState", at = @At("RETURN"))
    private void luminaengine$traceRain(CallbackInfo ci, @Local(ordinal = 0) float step,
            @Local(ordinal = 1) float partial, @Local(ordinal = 2) float sky, @Local(ordinal = 3) float target) {
        if (WorldFaultTrace.ENABLED) WorldFaultTrace.log("rain.after", "envId=" + System.identityHashCode(this)
                + " stepTicks=" + step + " partialTick=" + partial + " skyLightMultiplier=" + sky + " target=" + target
                + " multiplier=" + rainFogMultiplier + " finite=" + Float.isFinite(rainFogMultiplier)
                + " startOffset=" + (-160f * rainFogMultiplier) + " endOffset=" + (-256f * rainFogMultiplier));
    }
}
