package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.feature.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.PlayerShadowPolicy;

@Mixin({ModelFeatureRenderer.Submit.class, ItemFeatureRenderer.Submit.class,
        CustomFeatureRenderer.Submit.class, BlockModelFeatureRenderer.Submit.class,
        MovingBlockFeatureRenderer.Submit.class})
abstract class PlayerShadowNodeMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void owner(CallbackInfo ci) { PlayerShadowPolicy.mark(this); top.ceroxe.luminaengine.lighting.EquipmentLightCapture.mark(this); }
}
