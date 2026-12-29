package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.shaders.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice$ShaderCompilationKey")
public interface GlShaderCompilationKeyAccess {
    @Accessor("id") Identifier luminaengine$id();
    @Accessor("type") ShaderType luminaengine$type();
    @Accessor("defines") ShaderDefines luminaengine$defines();
}
