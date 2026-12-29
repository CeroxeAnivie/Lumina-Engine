package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.texture.DynamicTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.DynamicTextureRevision;
import top.ceroxe.luminaengine.bridge.GpuTextureContent;

@Mixin(DynamicTexture.class)
abstract class DynamicTextureMixin implements DynamicTextureRevision {
    @Unique private long luminaengine$revision;
    @Unique private boolean luminaengine$watched;
    @Unique private Upload luminaengine$lastUpload;
    @Inject(method="upload",at=@At("RETURN"))
    private void uploaded(CallbackInfo ci) {
        luminaengine$revision++;
        if(!luminaengine$watched)return;
        luminaengine$lastUpload=null;
        var self=(DynamicTexture)(Object)this;var pixels=self.getPixels();var texture=self.getTexture();
        if(texture==null||pixels==null||pixels.isClosed()||texture.isClosed())return;
        if(pixels.format()!=com.mojang.blaze3d.platform.NativeImage.Format.RGBA)return;
        int width=pixels.getWidth(),height=pixels.getHeight();
        if(4L*width*height>4L*1024*1024||width!=texture.getWidth(0)||height!=texture.getHeight(0))return;
        byte[] rgba=new byte[width*height*4];
        for(int y=0;y<height;y++)for(int x=0;x<width;x++){
            int color=pixels.getPixel(x,y),p=(y*width+x)*4;
            rgba[p]=(byte)(color>>>16);rgba[p+1]=(byte)(color>>>8);rgba[p+2]=(byte)color;rgba[p+3]=(byte)(color>>>24);
        }
        long revision=texture instanceof GpuTextureContent content?content.luminaengine$contentRevision():luminaengine$revision;
        luminaengine$lastUpload=new Upload(texture,revision,width,height,rgba);
    }
    @Inject(method="close",at=@At("HEAD"))
    private void luminaengine$releaseUpload(CallbackInfo ci){luminaengine$stopWatchingUpload();}
    @Override public long luminaengine$revision() { return luminaengine$revision; }
    @Override public Upload luminaengine$watchUpload(){luminaengine$watched=true;return luminaengine$lastUpload;}
    @Override public void luminaengine$stopWatchingUpload(){luminaengine$lastUpload=null;luminaengine$watched=false;}
}
