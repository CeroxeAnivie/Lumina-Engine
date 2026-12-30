package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;
import top.ceroxe.luminaengine.diagnostics.WorldFaultTrace;
import top.ceroxe.luminaengine.diagnostics.StageTiming;
import top.ceroxe.luminaengine.shaders.AsyncGlPrograms;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldFrameLease;

import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.EXTMemoryObject.*;
import static org.lwjgl.opengl.EXTMemoryObjectWin32.GL_LUID_SIZE_EXT;
import static org.lwjgl.opengl.EXTMemoryObjectWin32.GL_DEVICE_LUID_EXT;
import static org.lwjgl.opengl.EXTMemoryObjectWin32.GL_HANDLE_TYPE_D3D12_RESOURCE_EXT;
import static org.lwjgl.opengl.EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT;
import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.EXTSemaphoreWin32.GL_HANDLE_TYPE_D3D12_FENCE_EXT;
import static org.lwjgl.opengl.EXTSemaphoreWin32.GL_D3D12_FENCE_VALUE_EXT;
import static org.lwjgl.opengl.EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT;

/** Imports only the complete native color/depth pair. MC's sky/backdrop and later passes stay on the host. */
public final class WorldFrameHandoff implements AutoCloseable {
    private static final int[] NO_BUFFERS={};
    private static final int[] LAYOUTS={GL_LAYOUT_GENERAL_EXT,GL_LAYOUT_GENERAL_EXT};
    private static final int[] CAPS={GL_SCISSOR_TEST,GL_STENCIL_TEST,GL_CULL_FACE,GL_DEPTH_TEST,GL_FRAMEBUFFER_SRGB,
            GL_RASTERIZER_DISCARD,GL_POLYGON_OFFSET_FILL,GL_COLOR_LOGIC_OP,GL_DITHER};
    private final Map<Integer,Imported> imports=new HashMap<>();
    private final long adapter;
    private int outputFbo,hostFbo,vao,color,depth,width,height,colorFormat;
    private Completion pending;

    public static boolean supported(RenderTarget target){
        if(!(target.getColorTexture() instanceof GlTexture color)||!(target.getDepthTexture() instanceof GlTexture depth)
                ||color.isClosed()||depth.isClosed())return false;
        var caps=GL.getCapabilities();
        return (caps.OpenGL45||caps.GL_ARB_direct_state_access)&&(caps.OpenGL45||caps.GL_ARB_clip_control)
                &&caps.GL_EXT_memory_object&&caps.GL_EXT_memory_object_win32&&caps.GL_EXT_semaphore&&caps.GL_EXT_semaphore_win32
                &&glGetInteger(GL_CLIP_ORIGIN)==GL_LOWER_LEFT&&glGetInteger(GL_CLIP_DEPTH_MODE)==GL_ZERO_TO_ONE
                &&AsyncGlPrograms.worldHandoff()!=0
                // The display shader decodes/encodes the vanilla RGBA8 color.
                // Do not assume an HDR or custom target uses that encoding.
                &&glGetTextureLevelParameteri(color.glId(),0,GL_TEXTURE_INTERNAL_FORMAT)==GL_RGBA8
                &&glGetTextureLevelParameteri(depth.glId(),0,GL_TEXTURE_INTERNAL_FORMAT)==GL_DEPTH_COMPONENT32F;
    }
    public WorldFrameHandoff(){
        try(var stack=MemoryStack.stackPush()){
            var luid=stack.malloc(GL_LUID_SIZE_EXT).order(ByteOrder.LITTLE_ENDIAN);
            org.lwjgl.opengl.EXTMemoryObject.glGetUnsignedBytevEXT(GL_DEVICE_LUID_EXT,luid);
            check("Read GL adapter LUID");adapter=luid.getLong(0);
        }
    }
    private static void check(String operation){
        int error=glGetError();
        if(error!=GL_NO_ERROR)throw new IllegalStateException(operation+": GL error 0x"+Integer.toHexString(error));
    }
    public boolean present(RtxptWorldFrameLease lease,RenderTarget target){
        boolean owned=false;
        try{
            finish();
            if(!supported(target))return false;
            var frame=lease.frame();
            if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.acquire","seq="+frame.sequence()+" slot="+frame.slot()
                    +" generation="+frame.generation()+" resourceGeneration="+frame.resourceGeneration()
                    +" ready="+frame.readyValue()+" completion="+frame.completionValue()+" output="+frame.width()+"x"+frame.height()
                    +" host="+target.width+"x"+target.height+" adapterMatches="+(frame.adapterLuid()==adapter));
            if(frame.width()!=target.width||frame.height()!=target.height)return false;
            if(frame.adapterLuid()!=adapter)throw new UnsupportedOperationException("Minecraft and D3D12 world require the same GPU adapter");
            var hostColor=(GlTexture)target.getColorTexture();var hostDepth=(GlTexture)target.getDepthTexture();
            if(hostColor.isClosed()||hostDepth.isClosed())return false;
            ensureTarget(hostColor.glId(),hostDepth.glId(),frame.width(),frame.height());
            var imported=imports.get(frame.slot());
            if(imported==null||imported.generation!=frame.generation()){
                var next=new Imported(frame);
                var previous=imports.put(frame.slot(),next);
                if(previous!=null)previous.close();
                imported=next;
            }
            try(var state=new DrawState()){
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER,outputFbo);
                glViewport(0,0,width,height);glDepthRange(0,1);
                for(int cap:CAPS)glDisable(cap);
                glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);glDepthMask(true);
                glDisablei(GL_BLEND,0);glColorMaski(0,true,true,true,true);
                glPolygonMode(GL_FRONT_AND_BACK,GL_FILL);
                glUseProgram(AsyncGlPrograms.worldHandoff());glBindVertexArray(vao);
                glBindTextureUnit(0,imported.textures[0]);glBindTextureUnit(1,imported.textures[1]);
                glBindTextureUnit(2,hostColor.glId());
                for(int i=0;i<3;i++)glBindSampler(i,0);
                check("Prepare final world composition");
                glSemaphoreParameterui64EXT(imported.semaphore,GL_D3D12_FENCE_VALUE_EXT,frame.readyValue());
                check("Set world ready value");
                if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.wait.begin","seq="+frame.sequence()+" ready="+frame.readyValue());
                // The CPU call queues a wait. GL timestamps around it measure
                // the queue interval, not the duration of the D3D12 dispatch.
                try(var timing=StageTiming.gl("handoff.ready",StageTiming.camera(),frame.sequence())){
                    if(timing!=null)timing.detail("slot="+frame.slot()+" gen="+frame.generation()+" ready="+frame.readyValue()+" done="+frame.completionValue());
                    glWaitSemaphoreEXT(imported.semaphore,NO_BUFFERS,imported.textures,LAYOUTS);
                    check("Wait for complete D3D12 world");
                }
                if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.wait.enqueued","seq="+frame.sequence());
                owned=true;pending=new Completion(lease,imported);
                try(var timing=StageTiming.gl("handoff.compose",StageTiming.camera(),frame.sequence())){
                    glDrawArrays(GL_TRIANGLES,0,3);
                    check("Compose world color and depth without touching Minecraft targets");
                }
                if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.compose.enqueued","seq="+frame.sequence());
                try(var timing=StageTiming.gl("handoff.completion",StageTiming.camera(),frame.sequence())){finish();}
                // One validated commit to both attachments. Until this point
                // the original main target and all original draw calls were intact.
                try(var timing=StageTiming.gl("handoff.commit",StageTiming.camera(),frame.sequence())){
                    glBlitNamedFramebuffer(outputFbo,hostFbo,0,0,width,height,0,0,width,height,
                            GL_COLOR_BUFFER_BIT|GL_DEPTH_BUFFER_BIT,GL_NEAREST);
                    check("Commit complete world color and depth");
                }
                if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.commit.enqueued","seq="+frame.sequence());
            }
            return true;
        }finally{
            if(owned)finish();else lease.close();
        }
    }
    private void ensureTarget(int hostColor,int hostDepth,int w,int h){
        int format=glGetTextureLevelParameteri(hostColor,0,GL_TEXTURE_INTERNAL_FORMAT);
        if(format!=GL_RGBA8)throw new UnsupportedOperationException("Unsupported Minecraft world color target");
        if(glGetTextureLevelParameteri(hostDepth,0,GL_TEXTURE_INTERNAL_FORMAT)!=GL_DEPTH_COMPONENT32F)
            throw new UnsupportedOperationException("Unsupported Minecraft world depth target");
        if(outputFbo==0){outputFbo=glCreateFramebuffers();hostFbo=glCreateFramebuffers();vao=glCreateVertexArrays();}
        if(width!=w||height!=h||format!=colorFormat){
            if(color!=0)glDeleteTextures(color);
            if(depth!=0)glDeleteTextures(depth);
            color=glCreateTextures(GL_TEXTURE_2D);depth=glCreateTextures(GL_TEXTURE_2D);
            glTextureStorage2D(color,1,format,w,h);glTextureStorage2D(depth,1,GL_DEPTH_COMPONENT32F,w,h);
            glNamedFramebufferTexture(outputFbo,GL_COLOR_ATTACHMENT0,color,0);
            glNamedFramebufferTexture(outputFbo,GL_DEPTH_ATTACHMENT,depth,0);
            glNamedFramebufferDrawBuffer(outputFbo,GL_COLOR_ATTACHMENT0);
            glNamedFramebufferReadBuffer(outputFbo,GL_COLOR_ATTACHMENT0);
            check("Allocate transactional world display target");
            width=w;height=h;colorFormat=format;
        }
        glNamedFramebufferTexture(hostFbo,GL_COLOR_ATTACHMENT0,hostColor,0);
        glNamedFramebufferTexture(hostFbo,GL_DEPTH_ATTACHMENT,hostDepth,0);
        glNamedFramebufferDrawBuffer(hostFbo,GL_COLOR_ATTACHMENT0);
        if(glCheckNamedFramebufferStatus(outputFbo,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE
                ||glCheckNamedFramebufferStatus(hostFbo,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("Final world composition framebuffers are incomplete");
        check("Validate world display targets");
    }
    private static final class DrawState implements AutoCloseable {
        private final int framebuffer=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),program=glGetInteger(GL_CURRENT_PROGRAM),
                vao=glGetInteger(GL_VERTEX_ARRAY_BINDING),depthFunc=glGetInteger(GL_DEPTH_FUNC),active=glGetInteger(GL_ACTIVE_TEXTURE);
        private final int[] viewport=new int[4],polygon=new int[2],textures=new int[3],samplers=new int[3];
        private final double[] range=new double[2];
        private final boolean[] enabled=new boolean[CAPS.length],mask=new boolean[4];
        private final boolean blend=glIsEnabledi(GL_BLEND,0),writeDepth=glGetBoolean(GL_DEPTH_WRITEMASK);
        DrawState(){
            glGetIntegerv(GL_VIEWPORT,viewport);glGetIntegerv(GL_POLYGON_MODE,polygon);glGetDoublev(GL_DEPTH_RANGE,range);
            try(var stack=MemoryStack.stackPush()){
                var out=stack.malloc(4);glGetBooleani_v(GL_COLOR_WRITEMASK,0,out);
                for(int i=0;i<4;i++)mask[i]=out.get(i)!=0;
            }
            for(int i=0;i<CAPS.length;i++)enabled[i]=glIsEnabled(CAPS[i]);
            for(int i=0;i<3;i++){
                glActiveTexture(GL_TEXTURE0+i);textures[i]=glGetInteger(GL_TEXTURE_BINDING_2D);
                samplers[i]=glGetIntegeri(GL_SAMPLER_BINDING,i);
            }
            glActiveTexture(active);
        }
        @Override public void close(){
            for(int i=0;i<3;i++){
                glActiveTexture(GL_TEXTURE0+i);glBindTexture(GL_TEXTURE_2D,textures[i]);glBindSampler(i,samplers[i]);
            }
            glActiveTexture(active);glUseProgram(program);glBindVertexArray(vao);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,framebuffer);
            glViewport(viewport[0],viewport[1],viewport[2],viewport[3]);glDepthRange(range[0],range[1]);
            glDepthFunc(depthFunc);glDepthMask(writeDepth);glPolygonMode(GL_FRONT_AND_BACK,polygon[0]);
            glColorMaski(0,mask[0],mask[1],mask[2],mask[3]);
            if(blend)glEnablei(GL_BLEND,0);else glDisablei(GL_BLEND,0);
            for(int i=0;i<CAPS.length;i++)if(enabled[i])glEnable(CAPS[i]);else glDisable(CAPS[i]);
        }
    }
    private static final class Imported implements AutoCloseable {
        final int semaphore=glGenSemaphoresEXT();
        final int[] textures=new int[2],memories=new int[2];
        final long generation;
        Imported(RtxptWorldFrameLease.Frame frame){
            generation=frame.generation();
            try{
                glImportSemaphoreWin32HandleEXT(semaphore,GL_HANDLE_TYPE_D3D12_FENCE_EXT,frame.fenceHandle());
                for(int i=0;i<textures.length;i++){
                    memories[i]=glCreateMemoryObjectsEXT();glMemoryObjectParameteriEXT(memories[i],GL_DEDICATED_MEMORY_OBJECT_EXT,GL_TRUE);
                    glImportMemoryWin32HandleEXT(memories[i],i==0?frame.colorBytes():frame.depthBytes(),GL_HANDLE_TYPE_D3D12_RESOURCE_EXT,
                            i==0?frame.colorHandle():frame.depthHandle());
                    textures[i]=glCreateTextures(GL_TEXTURE_2D);
                    glTextureStorageMem2DEXT(textures[i],1,i==0?GL_RGBA16F:GL_R32F,frame.width(),frame.height(),memories[i],0);
                    glTextureParameteri(textures[i],GL_TEXTURE_MIN_FILTER,GL_NEAREST);
                    glTextureParameteri(textures[i],GL_TEXTURE_MAG_FILTER,GL_NEAREST);
                }
                check("Import final native world color/depth");
            }catch(RuntimeException|LinkageError failure){close();throw failure;}
        }
        @Override public void close(){
            for(int texture:textures)if(texture!=0)glDeleteTextures(texture);
            for(int memory:memories)if(memory!=0)glDeleteMemoryObjectsEXT(memory);
            if(semaphore!=0)glDeleteSemaphoresEXT(semaphore);
        }
    }
    private static final class Completion {
        final RtxptWorldFrameLease lease;
        final Imported imported;
        boolean signaled,flushed,acknowledged;
        Completion(RtxptWorldFrameLease lease,Imported imported){this.lease=lease;this.imported=imported;}
    }
    public void finish(){
        var current=pending;if(current==null)return;
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.finish.begin","seq="+current.lease.frame().sequence()
                +" completion="+current.lease.frame().completionValue()+" signaled="+current.signaled
                +" flushed="+current.flushed+" acknowledged="+current.acknowledged);
        if(!current.signaled){
            glSemaphoreParameterui64EXT(current.imported.semaphore,GL_D3D12_FENCE_VALUE_EXT,current.lease.frame().completionValue());
            check("Set world consumer completion value");
            glSignalSemaphoreEXT(current.imported.semaphore,NO_BUFFERS,current.imported.textures,LAYOUTS);
            check("Signal world consumer completion");current.signaled=true;
        }
        if(!current.flushed){glFlush();check("Flush world consumer completion");current.flushed=true;}
        if(!current.acknowledged){current.lease.completionSignalEnqueued();current.acknowledged=true;}
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("gl.finish.enqueued","seq="+current.lease.frame().sequence());
        current.lease.close();pending=null;
    }
    @Override public void close(){
        finish();
        if(!imports.isEmpty()){
            long fence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);
            if(fence==0)throw new IllegalStateException("Unable to retire world display imports");
            try{
                int result=glClientWaitSync(fence,GL_SYNC_FLUSH_COMMANDS_BIT,5_000_000_000L);
                if(result!=GL_ALREADY_SIGNALED&&result!=GL_CONDITION_SATISFIED)
                    throw new IllegalStateException("World display imports did not retire");
            }finally{glDeleteSync(fence);}
        }
        imports.values().forEach(Imported::close);imports.clear();
        if(outputFbo!=0)glDeleteFramebuffers(outputFbo);
        if(hostFbo!=0)glDeleteFramebuffers(hostFbo);
        if(color!=0)glDeleteTextures(color);
        if(depth!=0)glDeleteTextures(depth);
        if(vao!=0)glDeleteVertexArrays(vao);
        outputFbo=hostFbo=color=depth=vao=width=height=colorFormat=0;
    }
}
