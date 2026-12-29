package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ItemStackRenderState.class)
public interface ItemEmissionAccess {
    @Accessor("activeLayerCount") int luminaengine$layerCount();
    @Accessor("layers") ItemStackRenderState.LayerRenderState[] luminaengine$layers();
}
