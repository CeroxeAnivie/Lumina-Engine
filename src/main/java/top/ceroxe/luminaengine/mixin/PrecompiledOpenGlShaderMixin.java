package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.opengl.GlProgram;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import top.ceroxe.luminaengine.shaders.AsyncGlPrograms;
import top.ceroxe.luminaengine.shaders.WorldFogPrograms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.shaders.PrecompiledDisplayShaders;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice")
abstract class PrecompiledOpenGlShaderMixin {
    @Inject(method="<init>",at=@At("RETURN"))
    private void luminaengine$start(CallbackInfo ci){
        AsyncGlPrograms.start();
    }
    @Inject(method="close",at=@At("RETURN"))
    private void luminaengine$shutdown(CallbackInfo ci){
        AsyncGlPrograms.shutdown();
    }
    @Redirect(method="clearPipelineCache",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/opengl/GlProgram;close()V"))
    private void luminaengine$release(GlProgram program){
        if(!AsyncGlPrograms.owns(program.getProgramId()))program.close();
    }
    @Inject(method="compileProgram",at=@At("HEAD"),cancellable=true)
    private void luminaengine$borrow(RenderPipeline pipeline,ShaderSource source,CallbackInfoReturnable<GlProgram> result){
        var fog=WorldFogPrograms.select(pipeline,source);
        var fragment=fog==null?pipeline.getFragmentShader():fog;
        if(!PrecompiledDisplayShaders.owns(fragment))return;
        int id=AsyncGlPrograms.lookup(pipeline,fragment);
        if(id==0&&fog!=null)return;
        if(id==0)throw new IllegalStateException("Unscheduled GL pipeline: "+pipeline.getLocation());
        var program=LinkedProgramAccess.luminaengine$create(id,pipeline.getLocation().toString());
        PrecompiledDisplayShaders.setupOpenGlBindings(program,pipeline.getBindGroupLayouts());
        result.setReturnValue(program);
    }
}
