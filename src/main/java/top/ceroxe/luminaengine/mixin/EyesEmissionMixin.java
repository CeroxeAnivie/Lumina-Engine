package top.ceroxe.luminaengine.mixin;
import net.minecraft.client.renderer.entity.layers.EyesLayer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.*;
import top.ceroxe.luminaengine.lighting.*;
@Mixin(EyesLayer.class)
abstract class EyesEmissionMixin implements EmissionLayer {
    @Shadow public abstract RenderType renderType();
    @Override public EmissionLayer.Emission luminaengine$emission(LivingEntityRenderState state) {
        return state.isInvisible ? EmissionLayer.Emission.NONE : new EmissionLayer.Emission(8,EmissionColors.renderType(renderType()));
    }
}
