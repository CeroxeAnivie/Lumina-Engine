package top.ceroxe.luminaengine.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import top.ceroxe.luminaengine.LuminaEngineClient;
import top.ceroxe.luminaengine.mixin.TextureAtlasAccessor;

/** CPU-only lookup of the installed plant sprites; no companion GL material target. */
final class DrySurfaceAtlas {
    private static final int MAX_EDGE=2048;
    private record Tile(Identifier id,int x,int y,int w,int h,int padding,boolean animated) {}
    private record Pixels(int w,int h,byte[] rgba) {}
    private static CompletableFuture<Pixels> pending;
    private static TextureAtlas source;
    private static boolean requested;
    private static TerrainWind.Weights windWeights;
    private static volatile long generation;
    private DrySurfaceAtlas() {}

    static void prepare(TextureAtlas atlas) {
        close(); source=atlas;
    }
    private static void request(TextureAtlas atlas) {
        requested=true; long id=generation;
        int w=atlas.getTexture().getWidth(0), h=atlas.getTexture().getHeight(0);
        var tiles=new ArrayList<Tile>();
        for(var sprite:((TextureAtlasAccessor)atlas).luminaengine$sprites()) {
            var s=sprite.contents(); String path=s.name().getPath();
            if(!path.startsWith("block/") || !stalk(path))continue;
            // getX/Y is the allocation origin; the sprite sampled by terrain begins after its mip border.
            int x=Math.round(sprite.getU0()*w),y=Math.round(sprite.getV0()*h);
            tiles.add(new Tile(s.name(),x,y,s.width(),s.height(),x-sprite.getX(),s.isAnimated()));
        }
        pending=CompletableFuture.supplyAsync(()->build(tiles,w,h,id));
    }
    static boolean stalk(String path){
        return path.endsWith("/fern")||path.endsWith("/short_grass")||path.endsWith("/tall_grass_top")||path.endsWith("/large_fern_top")
                ||path.endsWith("/tall_grass_bottom")||path.endsWith("/large_fern_bottom");
    }
    private static Pixels build(List<Tile> tiles,int w,int h,long generationId) {
        int scale=1; while(Math.ceilDiv(Math.max(w,h),scale)>MAX_EDGE) scale*=2;
        int aw=Math.ceilDiv(w,scale),ah=Math.ceilDiv(h,scale); byte[] out=null;
        for(var tile:tiles) {
            if(generationId!=generation) return null;
            int tw=tile.w/scale,th=tile.h/scale;
            if(tw<4 || th<4 || (tile.x|tile.y|tile.w|tile.h)%scale!=0) continue;
            String path=tile.id.getPath();
            if(stalk(path)){
                // Only vertex wind weights; no need to open the albedo or synthesize normals.
                if(tile.padding<scale||tile.animated)continue;
                if(out==null)out=new byte[Math.multiplyExact(Math.multiplyExact(aw,ah),4)];
                for(int y=-1;y<=th;y++){
                    float tip=1-Math.clamp(y/(float)(th-1),0,1);
                    if(path.endsWith("_top"))tip=.5f+.5f*tip;else if(path.endsWith("_bottom"))tip*=.5f;
                    for(int x=-1;x<=tw;x++){
                        int off=((tile.y/scale+y)*aw+tile.x/scale+x)*4;
                        out[off+2]=(byte)255;out[off+3]=(byte)Math.round(tip*255);
                    }
                }
                continue;
            }
        }
        return out==null?null:new Pixels(aw,ah,out);
    }

    static int surfaceDetail(int layer,int edge,int localHeight){
        return layer==231 || layer==235 || layer==243 ? Math.min(edge,15)<<4 | localHeight>>4 : localHeight;
    }
    static TerrainWind.Weights windWeights() {
        if(source!=null && !requested)request(source);
        if(pending==null || !pending.isDone())return windWeights;
        var job=pending;pending=null;Pixels pixels;
        try {pixels=job.join();}catch(CompletionException e){LuminaEngineClient.LOG.error("Dry surface field failed to build; using flat materials",e.getCause());return null;}
        if(pixels==null)return null;
        return windWeights=TerrainWind.Weights.fromAtlas(pixels.w,pixels.h,pixels.rgba);
    }
    static void suspend() {
        if(!requested)return;
        generation++;requested=false;pending=null;windWeights=null;
    }
    static void close() {suspend();source=null;}
}
