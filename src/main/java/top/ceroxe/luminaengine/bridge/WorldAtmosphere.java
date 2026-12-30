package top.ceroxe.luminaengine.bridge;

import top.ceroxe.luminaengine.diagnostics.StageTiming;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.*;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import top.ceroxe.luminaengine.RenderSettings;

/** Presentation effects consume only the final native world and its depth. */
public final class WorldAtmosphere {
    private static final Identifier WEATHER = id("textures/environment/weather.png");
    private static final RenderPipeline SKY = pipeline("cloud_layer", null, "NativeSampler");
    private static final RenderPipeline AIR = pipeline("cloud_resolve", BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA,
            "InSampler", "NativeSampler", "DepthSampler");
    private static final RenderPipeline HIGHLIGHTS = pipeline("highlight_filter", null, "NativeSampler");
    private static final RenderPipeline SPREAD = pipeline("highlight_resolve", null, "InSampler", "DepthSampler", "NativeSampler");
    private static final RenderPipeline LENS = pipeline("highlight_add", BlendFunction.ADDITIVE, "InSampler");
    private static final RenderPipeline PRINT = pipeline("print_resolve", null, "InSampler", "SceneSampler");
    private static final RenderPipeline FINISH = pipeline("image_finish", null, "InSampler");
    private static final SmallTarget finishedWorld = new SmallTarget("image finish source",1);
    private static final SmallTarget clouds = new SmallTarget("cloud radiance", 4),
            highlights = new SmallTarget("world highlights", 8), glow = new SmallTarget("lens glow", 8);
    private static final ByteBuffer data = ByteBuffer.allocateDirect(192).order(ByteOrder.nativeOrder());
    private static final Matrix4f clip = new Matrix4f();
    private static final Vector4f solar = new Vector4f();
    private static GpuBufferSlice uniform;
    private static boolean eligible;
    private static final BlockPos.MutableBlockPos skyCell=new BlockPos.MutableBlockPos();
    private WorldAtmosphere() {}

    private static Identifier id(String name) { return Identifier.fromNamespaceAndPath("luminaengine", name); }
    private static RenderPipeline pipeline(String name, BlendFunction blend, String... samplers) {
        var bindings = BindGroupLayout.builder();
        if (!name.equals("highlight_add")) bindings.withUniform("AtmosphereFrame", UniformType.UNIFORM_BUFFER);
        for (var sampler : samplers) bindings.withSampler(sampler);
        var builder=RenderPipeline.builder().withLocation(id("pipeline/" + name)).withVertexShader(id(name.equals("highlight_resolve")?"core/highlight_resolve":"core/screenquad"));
        return builder.withFragmentShader(id("core/" + name)).withBindGroupLayout(bindings.build())
                .withColorTargetState(new ColorTargetState(Optional.ofNullable(blend), GpuFormat.RGBA8_UNORM,
                        blend == null ? ColorTargetState.WRITE_ALL : ColorTargetState.WRITE_COLOR))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false).build();
    }

    public static void begin(boolean sky) {
        WorldFrameCapture.begin();
        uniform = null;
        eligible = sky && RenderSettings.CINEMATIC_ATMOSPHERE.enabled() && RenderSettings.RT.enabled() && top.ceroxe.luminaengine.shaders.AsyncGlPrograms.ready();
        if(!eligible) {
            DrySurfaceAtlas.suspend();
        }
    }

    public static boolean airView() {
        if (!eligible) return false;
        var mc = Minecraft.getInstance();
        var level = mc.gameRenderer.gameRenderState().levelRenderState;
        var camera = level.cameraRenderState;
        return mc.level != null && level.skyRenderState.skybox == DimensionType.Skybox.OVERWORLD && !camera.entityRenderState.doesMobEffectBlockSky
                && (camera.fogType == FogType.ATMOSPHERIC || camera.fogType == FogType.NONE) && !LiquidMedia.submerged();
    }
    public static boolean replacesClouds(){return TerrainBridge.nativeWorldPresented() && uniform!=null;}
    static void prepareNativePost(Matrix4fc projection){
        // The distance fog is already part of native shading. The atmospheric
        // veil, sky and lens share one exposure frame and one cloud slab.
        if(projection==null||!airView())return;
        var mc=Minecraft.getInstance();var game=mc.gameRenderer.gameRenderState();var level=game.levelRenderState;
        var target=mc.gameRenderer.mainRenderTarget();
        if(target.getDepthTextureView()==null||target.getColorTexture().getFormat()!=GpuFormat.RGBA8_UNORM)return;
        writeFrame(projection,level,game.optionsRenderState.cloudStatus!=CloudStatus.OFF,AtmosphericMedium.skyAccess(mc.level,level.cameraRenderState.pos,skyCell),
                mc.getDeltaTracker().getGameTimeDeltaPartialTick(false));
        var enc=RenderSystem.getDevice().createCommandEncoder();
        uniform=enc.transientMemory().uploadGpu(data,256,GpuBuffer.USAGE_UNIFORM);
        clouds.ensure(target);
        var cache=RenderSystem.getSamplerCache();
        var weather=mc.getTextureManager().getTexture(WEATHER).getTextureView();
        try(var pass=enc.createRenderPass(()->"Lumina Engine cloud layer",clouds.view,Optional.empty())){
            pass.setPipeline(SKY);pass.setUniform("AtmosphereFrame",uniform);
            pass.bindTexture("NativeSampler",weather,cache.getRepeat(FilterMode.LINEAR));pass.draw(3,1,0,0);
        }
        try(var pass=enc.createRenderPass(()->"Lumina Engine aerial perspective",target.getColorTextureView(),Optional.empty())){
            pass.setPipeline(AIR);pass.setUniform("AtmosphereFrame",uniform);
            pass.bindTexture("InSampler",clouds.view,cache.getClampToEdge(FilterMode.LINEAR));
            pass.bindTexture("NativeSampler",weather,cache.getRepeat(FilterMode.LINEAR));
            pass.bindTexture("DepthSampler",target.getDepthTextureView(),cache.getClampToEdge(FilterMode.NEAREST));
            pass.draw(3,1,0,0);
        }
    }

    private static void writeFrame(Matrix4fc projection, LevelRenderState level, boolean showClouds, float skyLight, float partial) {
        var cam = level.cameraRenderState; var sky = level.skyRenderState;
        float sx = -(float)Math.sin(sky.sunAngle), sy = (float)Math.cos(sky.sunAngle);
        projection.mul(cam.viewRotationMatrix, clip);
        clip.transform(solar.set(sx, sy, 0, 0));
        data.clear(); clip.invert().get(0, data); data.position(64);
        // Each tile is periodic, including wind. Reduce in double before sending coordinates to the GPU.
        double wind = Boolean.getBoolean("luminaengine.freezePlantWind") ? 30.0 : WeatherClock.CLOUD.time(level.gameTime + (double)partial)*.022;
        data.putFloat((float)((cam.pos.x + wind) % 2048.)).putFloat((float)((cam.pos.z + wind*.37) % 2048.));
        data.putFloat((float)(cam.pos.y-level.cloudHeight)).putFloat(showClouds ? (level.cloudColor >>> 24)/255f * RenderSettings.CLOUD_OPACITY.factor() : 0);
        data.putFloat(sx).putFloat(sy).putFloat(0).putFloat(Math.clamp(sky.rainBrightness,0,1));
        float invW = solar.w > .001f ? .5f/solar.w : 0f;
        data.putFloat(.5f+solar.x*invW).putFloat(.5f+solar.y*invW).putFloat(invW>0 ? 1:0).putFloat(skyLight);
        int tint = level.cloudColor;
        data.putFloat(((tint>>16)&255)/255f).putFloat(((tint>>8)&255)/255f).putFloat((tint&255)/255f)
                .putFloat(Math.clamp(1f-Math.abs(sy)*2.6f,0,1));
        int zenith = sky.skyColor;
        data.putFloat(((zenith>>16)&255)/255f).putFloat(((zenith>>8)&255)/255f).putFloat((zenith&255)/255f).putFloat(RenderSettings.LOCAL_DIFFUSE_FILL.enabled()?1:0);
        top.ceroxe.luminaengine.lighting.ClientDynamicLights.writeHandScattering(data,cam.pos);
        data.putFloat((float)(cam.pos.y-Minecraft.getInstance().level.getSeaLevel()));
        float twilight=Math.clamp((sy+.10f)/.44f,0,1);
        float sunStrength=twilight*twilight*(3-2*twilight)*(.76f+.24f*Math.clamp(sky.rainBrightness,0,1));
        float daylight=skyLight*sunStrength;
        // Orbiting the third-person camera may put the lens above a roof. Keep
        // physical sky visibility at the lens, but adapt at the observer's eyes.
        var client=Minecraft.getInstance();
        var observer=client.getCameraEntity();
        float access=observer!=null && !client.options.getCameraType().isFirstPerson()
                ? AtmosphericMedium.skyAccess(client.level,observer.getEyePosition(partial),skyCell) : skyLight;
        float observerDay=access*sunStrength;
        data.putFloat(RenderSettings.PHOTO_DETAIL.value()).putFloat(daylight).putFloat(CameraExposure.printGain(access,observerDay))
                .putFloat(RenderSettings.BLOOM.factor() - 1f).flip();
    }

    public static void finish() {
        WorldFrameCapture.scene("11-pre-print");
        if (!TerrainBridge.nativeWorldPresented() || uniform==null) {
            // Submerged frames bypass the atmospheric print, but still complete a world frame.
            WorldFrameCapture.scene("13-world-final");
            PhotographicSensor.close(); PhotoOptics.close(); finishedWorld.close(); return;
        }
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        highlights.ensure(target);
        glow.ensure(target);
        var cache = RenderSystem.getSamplerCache(); var linear = cache.getClampToEdge(FilterMode.LINEAR);
        var enc = RenderSystem.getDevice().createCommandEncoder();
        try (var timing=StageTiming.gl("post.highlights");var pass = enc.createRenderPass(() -> "Lumina Engine highlight extraction", highlights.view, Optional.empty())) {
            pass.setPipeline(HIGHLIGHTS); pass.setUniform("AtmosphereFrame", uniform);
            pass.bindTexture("NativeSampler", target.getColorTextureView(), linear); pass.draw(3,1,0,0);
        }
        try (var timing=StageTiming.gl("post.spread");var pass = enc.createRenderPass(() -> "Lumina Engine highlight spread", glow.view, Optional.empty())) {
            pass.setPipeline(SPREAD); pass.setUniform("AtmosphereFrame", uniform);
            pass.bindTexture("DepthSampler", target.getDepthTextureView(),cache.getClampToEdge(FilterMode.NEAREST));
            pass.bindTexture("NativeSampler", clouds.view,linear);
            pass.bindTexture("InSampler", highlights.view, linear); pass.draw(3,1,0,0);
        }
        // The gameplay grade replaces the additive glow draw; do not allocate an exposure meter
        // or camera history for a fixed response. Optional cameras grade after exposure instead.
        boolean directPrint = PhotographicSensor.directPrint();
        // PRINT reads its own output pixel exactly once with texelFetch; the neighbouring
        // lens taps come from a different texture. Only this draw can omit the snapshot.
        boolean inPlace=directPrint && HostColorBarrier.canCompositeInPlace(target.getColorTexture());
        if (inPlace) HostColorBarrier.nativeColorBarrier();
        else if (directPrint) {
            finishedWorld.ensure(target);
            enc.copyTextureToTexture(target.getColorTexture(),finishedWorld.texture,0,0,0,0,0,target.width,target.height);
        }
        try (var timing=StageTiming.gl("post.lens");var pass = enc.createRenderPass(() -> "Lumina Engine lens response", target.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(directPrint ? PRINT : LENS);
            if (directPrint) {
                var nearest=cache.getClampToEdge(FilterMode.NEAREST);
                pass.setUniform("AtmosphereFrame",uniform);
                pass.bindTexture("SceneSampler", inPlace?target.getColorTextureView():finishedWorld.view,nearest);
            }
            pass.bindTexture("InSampler", glow.view, linear); pass.draw(3,1,0,0);
        }
        WorldFrameCapture.texture("11a-lens",glow.texture);
        WorldFrameCapture.scene("12-print");
        if(RenderSettings.PHOTO_DETAIL.value()>0) {
            finishedWorld.ensure(target);
            enc.copyTextureToTexture(target.getColorTexture(),finishedWorld.texture,0,0,0,0,0,target.width,target.height);
            try(var timing=StageTiming.gl("post.detail");var pass=enc.createRenderPass(()->"Lumina Engine photographic detail",target.getColorTextureView(),Optional.empty())) {
                pass.setPipeline(FINISH);pass.setUniform("AtmosphereFrame",uniform);pass.bindTexture("InSampler",finishedWorld.view,linear);
                pass.draw(3,1,0,0);
            }
        } else if (!directPrint || inPlace) finishedWorld.close();
        var meter = PhotographicSensor.meter(target, directPrint);
        try(var timing=StageTiming.gl("post.photoOptics")){PhotoOptics.draw(meter, CameraExposure.aperture(RenderSettings.PHOTO_APERTURE.value()));}
        PhotographicSensor.finish(target, meter);
        WorldFrameCapture.scene("13-world-final");
    }
    public static void close() { eligible=false; uniform=null; clouds.close(); highlights.close(); glow.close(); finishedWorld.close(); PhotographicSensor.close(); PhotoOptics.close(); }

    private static final class SmallTarget {
        private final String name; private final int scale;
        private GpuTexture texture; private GpuTextureView view;
        SmallTarget(String name, int scale) { this.name=name; this.scale=scale; }
        void ensure(RenderTarget screen) {
            int w=Math.ceilDiv(screen.width,scale), h=Math.ceilDiv(screen.height,scale);
            if(texture!=null && texture.getWidth(0)==w && texture.getHeight(0)==h) return;
            close(); var dev=RenderSystem.getDevice();
            int usage=scale==1 ? GpuTexture.USAGE_COPY_DST : GpuTexture.USAGE_RENDER_ATTACHMENT;
            texture=dev.createTexture(() -> "Lumina Engine "+name, usage | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM,w,h,1,1);
            view=dev.createTextureView(texture);
        }
        void close() { if(view!=null){view.close();view=null;} if(texture!=null){texture.close();texture=null;} }
    }
}
