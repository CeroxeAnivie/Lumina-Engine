package top.ceroxe.luminaengine.bridge;

import java.util.BitSet;
import org.junit.jupiter.api.Test;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess;
import static org.junit.jupiter.api.Assertions.*;

class NearDiffuseTest {
    @Test void hostPaperUsesCurrentEmittersAndKeepsBrightInk(){
        assertEquals(208,MapPaper.response(0,1));assertEquals(222,MapPaper.response(222,1));
        assertEquals(0,MapPaper.response(0,0));assertEquals(120,MapPaper.response(0,.25/57));
        var index=new top.ceroxe.luminaengine.lighting.BlockLightIndex();
        var range=new top.ceroxe.luminaengine.lighting.BlockLightIndex.SectionRange(-1,-1,0,-1,-1,0);
        index.set(-1,-2,5,13);index.set(0,-2,5,15);
        var found=new java.util.ArrayList<Integer>();
        index.visitLocal(range,(x,y,z,power)->found.addAll(java.util.List.of(x,y,z,power)));
        assertEquals(java.util.List.of(-1,-2,5,13),found);
        index.set(-1,-2,5,0);index.visitLocal(range,(x,y,z,power)->fail("retired lamp"));
    }
    @Test void negativeSectionsAndWraparoundCannotAliasLiveNeighbors(){
        var slots=new BitSet(75);
        for(int y=-2;y<=0;y++)for(int x=-6;x<=-2;x++)for(int z=-2;z<=2;z++){
            int slot=NearDiffuse.slot(x,y,z);
            assertEquals(slot,NearDiffuse.slot(x+5,y-3,z-5));
            assertFalse(slots.get(slot));slots.set(slot);
        }
        assertEquals(75,slots.cardinality());
        assertEquals(75,slots.length());
    }
    @Test void submittedBrickAndSurfaceWindowAreImmutable(){
        var cells=new RtxptWorldAccess.BounceBrick[75];
        var brick=new RtxptWorldAccess.BounceBrick(-1,4,3,new int[4096]);
        cells[NearDiffuse.slot(-1,4,3)]=brick;
        assertFalse(brick.inColumn(4,3));assertTrue(brick.inColumn(-1,3));
        assertFalse(brick.owns(-1,1,3));
        var frame=new int[20];frame[15]=Float.floatToIntBits(15);
        var view=new RtxptWorldAccess.View(64,64,1,new float[16],new float[3],new float[4],new long[0],null,frame,cells);
        int slot=NearDiffuse.slot(-1,4,3);
        cells[slot]=null;view.nearby()[slot]=null;frame[15]=0;view.surfaceFrame()[15]=0;
        assertSame(brick,view.nearby()[slot]);assertEquals(15f,Float.intBitsToFloat(view.surfaceFrame()[15]));
        assertThrows(IllegalArgumentException.class,()->new RtxptWorldAccess.BounceBrick(0,0,0,new int[4095]));
    }
}
