package top.ceroxe.luminaengine.renderer;

import java.lang.reflect.*;
import java.util.List;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.bridge.*;
import top.ceroxe.luminaengine.lighting.DynamicLightBuffer;
import top.ceroxe.rt.renderer.api.*;
import static org.junit.jupiter.api.Assertions.*;

/** Cancelling presentation must retain facts already accepted by the native submission. */
class TerrainCancellationTest {
    private static Object pending(TerrainFrame frame,CameraFrame view,CompletableFuture<NativeLightingDriver.WorldPacket> future) throws Exception {
        var constructor=pendingType().getDeclaredConstructors()[0];constructor.setAccessible(true);
        var request=constructor.newInstance(frame,view,1L,1L,RenderSettings.revision(),System.nanoTime(),null,future);
        var submitted=pendingType().getDeclaredMethod("submitted");submitted.setAccessible(true);
        assertEquals(Boolean.TRUE,submitted.invoke(request));
        return request;
    }
    @Test void identicalViewFromAnotherFrameNeverAuthorizesPresentation() throws Exception {
        var projection = new org.joml.Matrix4f().setPerspective(1.0f, 1.0f, 300, 0.05f, true);
        var rotation = new org.joml.Matrix4f();
        var first = CameraFrame.create(1, 64, 64, projection, rotation, 4, 5, 6);
        var sameView = CameraFrame.create(2, 64, 64, projection, rotation, 4, 5, 6);
        var moved = CameraFrame.create(2, 64, 64, projection, rotation, 4.01, 5, 6);
        var original = new TerrainFrame(1, true, List.of());
        var sameTerrain = new TerrainFrame(2, true, List.of());
        var updated = new TerrainFrame(2, true, List.of(),
                new TerrainFrame.SceneDelta(new Object(), 2, 1, List.of(), List.of()));
        for(var next:List.of(sameTerrain,updated))for(var nextView:List.of(sameView,moved)) {
            try(var terrain=new TerrainRenderer(Path.of("build/test-runtime"))) {
                var future=new CompletableFuture<NativeLightingDriver.WorldPacket>();
                var value=pending(original,first,future);
                field(TerrainRenderer.class,"worldPending").set(terrain,value);
                assertFalse(terrain.presentWorld(next,nextView));
                assertSame(value,field(TerrainRenderer.class,"worldPending").get(terrain));
                assertFalse(future.isCancelled());
            }
        }
    }
    @Test void relightSourceComparisonIgnoresOrderButTracksEveryAdmittedLight() {
        var near=NativeLightSources.source(1,1,0,0,.1f,12,1,.6f,0,true);
        var far=NativeLightSources.source(2,20,0,0,.1f,15,1,1,1,true);
        var lights=List.of(near,far);
        assertTrue(LightingValidity.sameLights(lights,List.of(far,near)));
        assertFalse(LightingValidity.sameLights(lights,List.of(near)));
        assertFalse(LightingValidity.sameLights(lights,List.of(near,NativeLightSources.source(2,20.01,0,0,.1f,15,1,1,1,true))));
        assertFalse(LightingValidity.sameLights(lights,List.of(near,NativeLightSources.source(2,20,0,0,.2f,15,1,1,1,true))));
        assertFalse(LightingValidity.sameLights(lights,List.of(near,NativeLightSources.source(3,20,0,0,.1f,15,1,1,1,true))));
        assertFalse(LightingValidity.sameLights(lights,List.of(near,near)));
    }
    @Test void ignoreOnlyUnpublishedLightsAndKeepSubBytePowerChanges(){
        var buffer=new DynamicLightBuffer();var sources=new NativeLightSources();var owner=new Object();
        var range=new top.ceroxe.luminaengine.lighting.BlockLightIndex.SectionRange(0,0,0,2,2,2);
        buffer.begin();buffer.addObserved(owner,20,1,1,15,0xffffff,.1f,.8f);
        var initial=sources.dynamic(buffer.finish(range));var rounded=buffer.snapshot();
        assertEquals(1,initial.size());
        buffer.begin();buffer.addObserved(owner,20,1,1,15,0xffffff,.1f,.801f);
        assertEquals(rounded,buffer.snapshot());
        assertFalse(LightingValidity.sameLights(initial,sources.dynamic(buffer.finish(range))));
        buffer.begin();buffer.addObserved(owner,20,1,1,15,0xffffff,.1f,.8f);
        buffer.add(170,1,1,15,0xff0000,.1f);
        assertTrue(LightingValidity.sameLights(initial,sources.dynamic(buffer.finish(range))));
    }
    private static DistanceFogState fog(float density){
        return DistanceFogState.builder().color(.2f,.4f,.5f).opacity(.7f).sphericalRange(5,10).cylindricalRange(10,20)
                .exteriorMedium(density,.1f,.2f,.3f).build();
    }
    private static LightingValidity baseline(){
        return new LightingValidity(RenderSettings.revision(),Long.MIN_VALUE,0,0,0,EnvironmentState.neutral(),null,0,fog(.01f),false,
                new NativeLightingHostResponse(new float[768]),List.of(),new FeatureScene.Selection(List.of(),List.of(),0,true));
    }
    @Test void fogWaterLightmapAndSkyArePartOfTheSameSubmission(){
        var v=baseline();var host=new NativeLightingHostResponse(new float[768]);var sky=EnvironmentState.neutral();
        assertNull(v.mismatch(v.settings(),v.world(),0,0,sky,null,0,fog(.01f),false,host));
        assertEquals("fog",v.mismatch(v.settings(),v.world(),0,0,sky,null,0,fog(.011f),false,host));
        assertEquals("camera-water-medium",v.mismatch(v.settings(),v.world(),0,0,sky,null,0,fog(.01f),true,host));
        assertEquals("environment-sky",v.mismatch(v.settings(),v.world(),0,0,EnvironmentState.builder().ambientIntensity(.01f).build(),null,0,fog(.01f),false,host));
        assertEquals("rain",v.mismatch(v.settings(),v.world(),0,0,sky,null,.001f,fog(.01f),false,host));
        float[] changed=host.values();changed[200]=.001f;
        assertEquals("host-lightmap-response",v.mismatch(v.settings(),v.world(),0,0,sky,null,0,fog(.01f),false,new NativeLightingHostResponse(changed)));
    }
    @Test void casterSelectionMatchesContentNotCaptureObjectsOrPartCounts(){
        var scene=new FeatureScene();Object id=new Object();
        var first=new FeatureGeometry.Frame(0,0,0,List.of(part(id,7)),true);
        assertTrue(scene.poll(first));
        scene.synchronize(SceneTransaction.builder(1));
        var selected=scene.selection();
        assertTrue(scene.stillSelected(selected,new FeatureGeometry.Frame(0,0,0,List.of(part(id,7)),true),null,null,null));
        var mesh=part(id,7);mesh.vertices().positions()[0]=.25f;
        for(var changed:List.of(mesh,part(id,8),part(new Object(),7),new FeatureGeometry.Part(new FeatureGeometry.Material(null,false,false),part(id,7).vertices(),2,mesh.transform(),id)))
            assertFalse(scene.stillSelected(selected,new FeatureGeometry.Frame(0,0,0,List.of(changed),true),null,null,null));
        assertFalse(scene.stillSelected(selected,new FeatureGeometry.Frame(0,0,0,List.of(),true),null,null,null));
        var empty=scene.selection();
        assertFalse(scene.stillSelected(empty,new FeatureGeometry.Frame(0,0,0,List.of(),false),null,null,null));
        assertFalse(selected.matches(selected.parts(),selected.poses(),selected.materials()+1));
        scene.close();
    }
    @Test void anonymousCasterUsesTheEffectiveWorldPoseAndRebuiltStaticContentCanBeReused(){
        var scene=new FeatureScene();
        assertTrue(scene.poll(new FeatureGeometry.Frame(-16,0,0,List.of(part(null,17)),true)));
        scene.synchronize(SceneTransaction.builder(1));
        var selected=scene.selection();
        assertTrue(scene.stillSelected(selected,new FeatureGeometry.Frame(0,0,0,List.of(part(null,1)),true),null,null,null));
        assertFalse(scene.stillSelected(selected,new FeatureGeometry.Frame(0,0,0,List.of(part(null,17)),true),null,null,null));
        assertTrue(scene.poll(new FeatureGeometry.Frame(0,0,0,List.of(),true)));
        scene.synchronize(SceneTransaction.builder(2));
        assertTrue(scene.stillSelected(scene.selection(),new FeatureGeometry.Frame(16,0,0,List.of(),true),null,null,null));
        scene.close();
    }
    private static Field field(Class<?> type,String name)throws Exception{var field=type.getDeclaredField(name);field.setAccessible(true);return field;}
    private static Class<?> pendingType(){return java.util.Arrays.stream(TerrainRenderer.class.getDeclaredClasses())
        .filter(nested->nested.getSimpleName().equals("WorldPending")).findFirst().orElseThrow();}
    private static FeatureGeometry.Part part(Object identity,float x) {
        var vertices=new FeatureVertices(new float[]{0,0,0,1,0,0,0,1,0},new float[0],new float[0],new float[0],new int[]{-1,-1,-1},new int[]{0,1,2});
        return new FeatureGeometry.Part(new FeatureGeometry.Material(null,true,false),vertices,2,
            new AffineTransform(new float[]{1,0,0,x,0,1,0,0,0,0,1,0}),identity);
    }
    @Test void sourceOnlyAcceptedRevisionAndFeaturePoseSurviveCancelledPresentation() throws Exception {
        var terrain=new TerrainRenderer(Path.of("build/test-runtime"));var driver=new NativeLightingDriver(Path.of("build/test-runtime"));
        field(TerrainRenderer.class,"driver").set(terrain,driver);field(TerrainRenderer.class,"revision").setLong(terrain,10);
        var features=(FeatureScene)field(TerrainRenderer.class,"features").get(terrain);Object identity=new Object();
        assertTrue(features.poll(new FeatureGeometry.Frame(0,0,0,List.of(part(identity,7)),true)));
        features.synchronize(SceneTransaction.builder(10));
        var request=RenderFrameRequest.builder(1,32,32,CameraState.lookAt(0,0,4,0,0,0).build())
            .minimumSceneRevision(11).primitiveBatch(features.primitives()).build();
        var future=CompletableFuture.completedFuture(new NativeLightingDriver.WorldPacket(request,java.util.Optional.empty()));
        field(TerrainRenderer.class,"worldPending").set(terrain,pending(null,null,future));
        try {
            var retire=TerrainRenderer.class.getDeclaredMethod("retireStaleWorld");retire.setAccessible(true);retire.invoke(terrain);
            assertEquals(11,field(TerrainRenderer.class,"revision").getLong(terrain),"Source-only accepted revision must advance the next geometry transaction");
            assertNull(field(TerrainRenderer.class,"worldPending").get(terrain));
            assertTrue(features.poll(new FeatureGeometry.Frame(0,0,0,List.of(part(identity,9)),true)));
            features.synchronize(SceneTransaction.builder(12));
            var primitive=features.primitives().primitives().getFirst();
            assertEquals(9,primitive.transform().element(3));
            assertEquals(7,primitive.previousTransform().element(3),"Previous pose belongs to the submitted cancelled frame");
        } finally {terrain.close();}
    }
    @Test void closingCancelsUnclaimedFutureAndPreventsLateDelivery() throws Exception {
        var terrain=new TerrainRenderer(Path.of("build/test-runtime"));
        var future=new CompletableFuture<NativeLightingDriver.WorldPacket>();
        field(TerrainRenderer.class,"worldPending").set(terrain,pending(null,null,future));
        terrain.close();
        assertTrue(future.isCancelled());
        assertNull(field(TerrainRenderer.class,"worldPending").get(terrain));
        assertFalse(future.complete(new NativeLightingDriver.WorldPacket(null,java.util.Optional.empty())));
        assertDoesNotThrow(terrain::close);
    }
}
