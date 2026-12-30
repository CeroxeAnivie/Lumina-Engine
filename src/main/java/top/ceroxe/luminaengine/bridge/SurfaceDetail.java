package top.ceroxe.luminaengine.bridge;

import net.minecraft.resources.Identifier;

/** Bake a single isolated material tile from the installed sprite, never a second display atlas. */
final class SurfaceDetail {
    private SurfaceDetail(){}
    static byte[] bake(Identifier tile,SpritePixels sprite,int w,int h,boolean animated){
        String path=tile.getPath();
        if(w<4||h<4||!path.startsWith("block/")||DrySurfaceAtlas.stalk(path))return null;
        boolean vanilla=tile.getNamespace().equals("minecraft");
        String name=path.substring(6);
        var family=SurfaceFamily.sprite(tile);var ore=OreVeins.forSprite(tile);
        var ice=vanilla?FrozenSurface.forName(name):FrozenSurface.NONE;
        boolean leaf=family==SurfaceFamily.LEAF||path.endsWith("_leaves");
        int finish=vanilla&&SurfaceFamily.classified(name)&&ore!=OreVeins.LUMINOUS_SPRITE?family.rasterLayer():0;
        if(!leaf&&family.relief<=0&&ore==OreVeins.NONE&&ice==FrozenSurface.NONE&&finish==0)return null;
        if(animated&&(finish==0||ore!=OreVeins.NONE))return null;
        byte[] result=new byte[Math.multiplyExact(w*h,4)];
        if(animated){
            for(int p=0;p<result.length;p+=4){
                result[p]=result[p+1]=(byte)128;result[p+2]=(byte)finish;
                result[p+3]=(byte)DrySurfaceAtlas.surfaceDetail(finish,0,128);
            }
            return result;
        }
        byte[] pixels=new byte[result.length];sprite.luminaengine$writeRgba(w,h,true,pixels);
        float slope=family.relief>0?family.relief:.36f;
        for(int y=0;y<h;y++)for(int x=0;x<w;x++){
            int p=(y*w+x)*4,edge=Math.min(Math.min(x,w-1-x),Math.min(y,h-1-y));
            float left=luma(pixels,x==0?p:p-4),right=luma(pixels,x==w-1?p:p+4);
            float up=luma(pixels,y==0?p:p-4*w),down=luma(pixels,y==h-1?p:p+4*w),center=luma(pixels,p);
            result[p]=(byte)Math.round(128-(right-left)*slope);result[p+1]=(byte)Math.round(128+(down-up)*slope);
            int argb=(pixels[p+3]<<24)|((pixels[p]&255)<<16)|((pixels[p+1]&255)<<8)|(pixels[p+2]&255);
            boolean mineral=ore!=OreVeins.NONE&&ore.mineral(argb);
            if(finish!=0||ice!=FrozenSurface.NONE){
                int layer=mineral?243:finish!=0?finish:ice.layer;
                float cavity=center-.25f*(left+right+up+down);
                result[p+2]=(byte)layer;
                result[p+3]=(byte)DrySurfaceAtlas.surfaceDetail(layer,edge,Math.clamp(Math.round(128+2*cavity),0,255));
            }else if(ore==OreVeins.LUMINOUS_SPRITE){
                result[p+2]=64;if(name.equals("glow_lichen"))result[p+3]=(byte)255;
            }else{
                int tag=leaf?128:mineral?64:0;
                result[p+2]=(byte)(tag|(1+Math.min(leaf?100:62,edge)));
                result[p+3]=(byte)(family==SurfaceFamily.ROCK||family==SurfaceFamily.MINERAL_MATRIX||family==SurfaceFamily.WOOD
                        ?Math.round(184+center*.26f):255);
            }
        }
        return result;
    }
    private static float luma(byte[] pixels,int p){return ((pixels[p]&255)*54+(pixels[p+1]&255)*183+(pixels[p+2]&255)*19)/256f;}
}
