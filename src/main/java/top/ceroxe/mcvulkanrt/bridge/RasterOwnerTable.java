package top.ceroxe.mcvulkanrt.bridge;

import java.util.Arrays;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/** One current terrain draw list. Never carry a GPU row or a borrowed mesh to another frame. */
public final class RasterOwnerTable {
    private RasterOwnerTable() {}
    private static final int LIMIT=16383;
    private static TerrainFrame.Location[] locations=new TerrainFrame.Location[0];
    private static long[] sources=new long[0];
    private static int[] bases=new int[0];
    private static int count;
    private static CameraFrame camera;

    public static void begin(CameraFrame current){
        Arrays.fill(locations,0,count,null);Arrays.fill(bases,0,count,0);
        count=0;camera=current;
    }

    // A primitive number is draw-relative. For a split draw there is no single
    // constant offset; leave that section to the ordinary native query.
    public static void register(int row,TerrainMesh mesh,int x,int y,int z,int firstQuad){
        if(row<0||row>=LIMIT||camera==null)return;
        if(row>=sources.length){
            int size=Math.min(LIMIT,Math.max(64,Integer.highestOneBit(row+1)<<1));
            locations=Arrays.copyOf(locations,size);sources=Arrays.copyOf(sources,size);bases=Arrays.copyOf(bases,size);
        }
        count=Math.max(count,row+1);
        if(bases[row]!=0||mesh==null||mesh.layer!=ChunkSectionLayer.SOLID||firstQuad<0||firstQuad>=mesh.indexCount()/6
                ||mesh.indexCount()/3>65535||mesh.hasEmissiveVertices()){
            bases[row]=-1;locations[row]=null;return;
        }
        locations[row]=new TerrainFrame.Location(x,y,z,mesh.layer);
        sources[row]=mesh.id;
        bases[row]=((row+1)<<16)|(firstQuad*2);
    }

    static int drawBase(int row){return row>=0&&row<count&&locations[row]!=null?bases[row]:0;}

    @FunctionalInterface public interface Lookup {long instance(TerrainFrame.Location at,long source);}
    public static long[] snapshot(CameraFrame current,Lookup scene){
        if(current!=camera||count==0)return new long[0];
        long[] ids=new long[count];
        for(int i=0;i<count;i++)if(locations[i]!=null)ids[i]=scene.instance(locations[i],sources[i]);
        return ids;
    }
}
