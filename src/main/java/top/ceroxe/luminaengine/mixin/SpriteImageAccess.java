package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.bridge.SpriteAnimation;
import top.ceroxe.luminaengine.bridge.MaterialSource;

/** Borrow the already-decoded resource image; ownership stays entirely with Minecraft. */
@Mixin(SpriteContents.class)
public abstract class SpriteImageAccess implements top.ceroxe.luminaengine.bridge.SpritePixels,top.ceroxe.luminaengine.bridge.TerrainRoughness.Sprite,MaterialSource.Access {
    @Unique private MaterialSource luminaengine$materialSource;
    public void luminaengine$source(MaterialSource source){luminaengine$materialSource=source;}
    public MaterialSource luminaengine$source(){return luminaengine$materialSource;}
    @Shadow @Final private NativeImage originalImage;
    @Shadow public abstract net.minecraft.resources.Identifier name();
    @Unique private volatile byte luminaengine$roughnessKind=-1;
    @Override public byte luminaengine$roughnessKind(){
        byte kind=luminaengine$roughnessKind;
        if(kind<0){
            var base=top.ceroxe.luminaengine.bridge.SurfaceRoughness.spriteTexture(name());
            var resources=net.minecraft.client.Minecraft.getInstance().getResourceManager();
            kind=(byte)(MaterialSource.mapped(resources,base,this)?2:
                top.ceroxe.luminaengine.bridge.SurfaceRoughness.fallback(base)!=top.ceroxe.luminaengine.bridge.SurfaceRoughness.UNSPECIFIED
                &&MaterialSource.vanilla(resources,base,this)?1:0);
            luminaengine$roughnessKind=kind;
        }
        return kind;
    }
    @Unique private SpriteAnimation luminaengine$animation;
    @Unique private top.ceroxe.luminaengine.bridge.SpritePixelWriter.Pixels luminaengine$source;
    public boolean luminaengine$writeRgba(int width,int height,boolean rgb,byte[] destination) {
        if(luminaengine$source==null)luminaengine$source=originalImage::getPixel;
        return luminaengine$animation==null
                ?top.ceroxe.luminaengine.bridge.SpritePixelWriter.write(luminaengine$source,width,height,0,0,1,0,rgb,destination)
                :luminaengine$animation.writeRgba(luminaengine$source,width,height,rgb,destination);
    }
    public NativeImage luminaengine$image() { return originalImage; }
    public void luminaengine$animation(SpriteAnimation animation) { luminaengine$animation=animation; }
    public SpriteAnimation luminaengine$animation() { return luminaengine$animation; }
    public long luminaengine$revision() { return luminaengine$animation==null ? 0 : luminaengine$animation.revision(); }
    public int luminaengine$currentFrameIndex() { return luminaengine$animation==null ? 0 : luminaengine$animation.currentFrameIndex(); }
    public int luminaengine$frameColumns() { return luminaengine$animation==null ? 1 : luminaengine$animation.columns(); }
}
