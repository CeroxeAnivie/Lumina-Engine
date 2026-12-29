package top.ceroxe.luminaengine.bridge;

import java.nio.ByteBuffer;
import java.util.BitSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RasterOwnerTableTest {
    private static CameraFrame camera(long sequence){
        return CameraFrame.create(sequence,854,498,new Matrix4f().perspective(1f,854f/498f,.05f,512,true),
                new Matrix4f(),-16385.5,70.25,-65.5);
    }

    private static TerrainMesh quads(ChunkSectionLayer layer,boolean emissive){
        var bytes=ByteBuffer.allocate(3*4*28);
        var emit=new BitSet();if(emissive)emit.set(4);
        return TerrainMesh.copyRayQuads(bytes,12,layer,new BitSet(),emit);
    }

    @AfterEach void clear(){RasterOwnerTable.begin(null);}

    @Test void packedDrawRowsResolveOnlyAgainstTheCurrentCameraAndSource(){
        var current=camera(7);
        var solid=quads(ChunkSectionLayer.SOLID,false);
        var cutout=quads(ChunkSectionLayer.CUTOUT,false);
        var emitter=quads(ChunkSectionLayer.SOLID,true);
        RasterOwnerTable.begin(current);
        RasterOwnerTable.register(1,solid,-1025,-1,-5,2);
        RasterOwnerTable.register(2,cutout,-1025,-1,-5,0);
        RasterOwnerTable.register(3,emitter,-1025,-1,-5,0);
        RasterOwnerTable.register(4,solid,-1025,-1,-5,-1);
        RasterOwnerTable.register(5,solid,-1025,-1,-5,32768);
        assertEquals((2<<16)|4,RasterOwnerTable.drawBase(1),"Draw index is one-based; a quad emits two primitives");
        for(int row:new int[]{-1,0,2,3,4,5,16383})assertEquals(0,RasterOwnerTable.drawBase(row));
        var here=new TerrainFrame.Location(-1025,-1,-5,ChunkSectionLayer.SOLID);
        assertArrayEquals(new long[]{0,41,0,0,0,0},RasterOwnerTable.snapshot(current,(at,source)->{
            assertEquals(here,at);assertEquals(solid.id,source);return 41;
        }));
        assertArrayEquals(new long[6],RasterOwnerTable.snapshot(current,(at,source)->0),"No native row for an uncommitted source");
        assertArrayEquals(new long[0],RasterOwnerTable.snapshot(camera(7),(at,source)->{throw new AssertionError("Stale draw list escaped camera");}));
        RasterOwnerTable.register(1,solid,-1025,-1,-5,0);
        assertEquals(0,RasterOwnerTable.drawBase(1),"Duplicate draw rows are ambiguous");
        assertArrayEquals(new long[6],RasterOwnerTable.snapshot(current,(at,source)->{throw new AssertionError("Ambiguous owner reached the scene");}));
        RasterOwnerTable.begin(camera(8));
        assertArrayEquals(new long[0],RasterOwnerTable.snapshot(current,(at,source)->{throw new AssertionError("Previous frame owner leaked");}));
        assertEquals(0,RasterOwnerTable.drawBase(1));
    }
}
