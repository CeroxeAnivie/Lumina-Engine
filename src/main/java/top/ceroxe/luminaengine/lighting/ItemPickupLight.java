package top.ceroxe.luminaengine.lighting;

import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

public interface ItemPickupLight {
    ItemStackRenderState luminaengine$itemModel();
    Entity luminaengine$target();
    Vec3 luminaengine$position(float partialTick);
}
