package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RenderSectionRegion.class)
public interface RenderSectionRegionAccess {
    @Accessor("level") ClientLevel luminaengine$level();
    @Accessor("minSectionX") int luminaengine$minSectionX();
    @Accessor("minSectionY") int luminaengine$minSectionY();
    @Accessor("minSectionZ") int luminaengine$minSectionZ();
    @Accessor("sections") SectionCopy[] luminaengine$sections();
}
