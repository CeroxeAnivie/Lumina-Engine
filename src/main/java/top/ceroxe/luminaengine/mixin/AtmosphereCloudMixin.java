package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.CloudRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.WorldAtmosphere;

@Mixin(CloudRenderer.class)
abstract class AtmosphereCloudMixin {
    @Inject(method="render", at=@At("HEAD"), cancellable=true)
    private void skipReplacedClouds(CallbackInfo ci) {
        if (WorldAtmosphere.replacesClouds()) ci.cancel();
    }
    @Inject(method="close", at=@At("HEAD"))
    private void releaseWorldTargets(CallbackInfo ci) { WorldAtmosphere.close(); }
}
