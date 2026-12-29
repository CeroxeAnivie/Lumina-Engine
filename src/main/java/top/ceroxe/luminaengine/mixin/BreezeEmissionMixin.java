package top.ceroxe.luminaengine.mixin;
import net.minecraft.client.renderer.entity.layers.BreezeEyesLayer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.*;
import top.ceroxe.luminaengine.lighting.*;
@Mixin(BreezeEyesLayer.class)
abstract class BreezeEmissionMixin implements EmissionLayer {
    @Shadow @Final private static RenderType BREEZE_EYES;
    @Override public EmissionLayer.Emission luminaengine$emission(LivingEntityRenderState state) {
        return state.isInvisible ? EmissionLayer.Emission.NONE : new EmissionLayer.Emission(8,EmissionColors.renderType(BREEZE_EYES));
    }
}
