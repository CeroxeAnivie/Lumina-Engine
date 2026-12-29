package top.ceroxe.luminaengine.mixin;

import java.util.Map;
import net.minecraft.client.particle.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ParticleEngine.class)
public interface ParticleEngineAccess {
    @Accessor("particles") Map<ParticleRenderType, ParticleGroup<?>> luminaengine$groups();
}
