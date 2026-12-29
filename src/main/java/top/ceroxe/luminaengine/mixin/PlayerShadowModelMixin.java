package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import top.ceroxe.luminaengine.bridge.PlayerShadowPolicy;
import top.ceroxe.luminaengine.lighting.EntityLightStates;
import net.minecraft.client.renderer.entity.state.EntityRenderState;

@Mixin(ModelFeatureRenderer.class)
abstract class PlayerShadowModelMixin {
    @WrapMethod(method = "prepareModel")
    private void model(ModelFeatureRenderer.Submit<?> node, Operation<Void> original) {
        boolean previous = PlayerShadowPolicy.capture(node);
        var light=top.ceroxe.luminaengine.lighting.EquipmentLightCapture.capture(node);
        var owner=node.state() instanceof EntityRenderState state?EntityLightStates.owner(state):null;
        var rigid=top.ceroxe.luminaengine.bridge.ModelPartGeometry.begin(node);
        try { original.call(node); }
        finally { top.ceroxe.luminaengine.bridge.ModelPartGeometry.end(rigid); top.ceroxe.luminaengine.lighting.EquipmentLightCapture.restoreCapture(light); PlayerShadowPolicy.restoreCapture(previous); }
    }
}
