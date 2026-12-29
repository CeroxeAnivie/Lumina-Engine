package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.lighting.EntityLightState;

@Mixin(LivingEntity.class)
abstract class EntityLightStateMixin implements EntityLightState {
    @Unique private Object luminaengine$lightRenderer;
    @Unique private LivingEntityRenderState luminaengine$lightState;
    @Unique private long luminaengine$lightFrame;
    @Unique private float luminaengine$lightPartial;
    @Unique private boolean luminaengine$needsLightState;

    @Override public boolean luminaengine$needsLightState() { return luminaengine$needsLightState; }
    @Override public void luminaengine$requestLightState() { luminaengine$needsLightState = true; }

    @Override public void luminaengine$lightState(Object renderer, long frame, float partial, LivingEntityRenderState state) {
        luminaengine$lightRenderer = renderer;
        luminaengine$lightFrame = frame;
        luminaengine$lightPartial = partial;
        luminaengine$lightState = state;
    }

    @Override public LivingEntityRenderState luminaengine$lightState(Object renderer, long frame, float partial) {
        return luminaengine$lightFrame == frame && luminaengine$lightRenderer == renderer
                && Float.compare(luminaengine$lightPartial, partial) == 0 ? luminaengine$lightState : null;
    }

    @Override public void luminaengine$clearLightState() {
        luminaengine$lightRenderer = null;
        luminaengine$lightState = null;
    }
}
