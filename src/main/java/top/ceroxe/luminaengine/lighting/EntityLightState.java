package top.ceroxe.luminaengine.lighting;

import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;

/** Entity-owned slot: no per-frame map, wrapper allocation, or reference to an unloaded entity. */
public interface EntityLightState {
    boolean luminaengine$needsLightState();
    void luminaengine$requestLightState();
    void luminaengine$lightState(Object renderer, long frame, float partial, LivingEntityRenderState state);
    LivingEntityRenderState luminaengine$lightState(Object renderer, long frame, float partial);
    void luminaengine$clearLightState();
}
