package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.resources.model.sprite.AtlasManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.TerrainBridge;

@Mixin(AtlasManager.class)
abstract class MaterialAtlasReloadMixin {
    @Inject(method="updateSpriteMaps",at=@At("RETURN"))
    private void publishMaterialAtlases(CallbackInfo ci){TerrainBridge.atlasesReady();}
}
