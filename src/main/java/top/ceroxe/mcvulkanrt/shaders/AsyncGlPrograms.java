package top.ceroxe.mcvulkanrt.shaders;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderType;
import java.nio.file.Files;
import java.util.Set;
import java.util.concurrent.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.glfw.GLFW.*;
import top.ceroxe.mcvulkanrt.MCVulkanRTClient;
import top.ceroxe.mcvulkanrt.diagnostics.StageTiming;

/** The driver owns compilation. The render thread only borrows completed
 * programs from the same GL share group, including across atlas reloads. */
public final class AsyncGlPrograms {
    private static final String ROOT="assets/mcvulkanrt/shaders/precompiled/gl/";
    private static volatile AsyncGlPrograms active;
    private final ConcurrentMap<String,Integer> programs=new ConcurrentHashMap<>();
    private final Set<String> scheduled=ConcurrentHashMap.newKeySet();
    private final BlockingDeque<String> queue=new LinkedBlockingDeque<>();
    private final Thread worker;
    private volatile boolean ready,stopping;
    private volatile Throwable failure;
    private GlProgramCache cache;

    private AsyncGlPrograms(long window){
        worker=Thread.ofPlatform().daemon().name("MCVulkanRT-GL-link").unstarted(()->work(window));
    }
    public static void start(){
        if(active!=null)return;
        long share=glfwGetCurrentContext();
        if(share==0)throw new IllegalStateException("No current GL device");
        // GLFW requires window creation on its owner thread. Retain the exact
        // pixel format and context hints selected by Minecraft's GL backend.
        glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
        long window;
        try(var span=StageTiming.render("startup.createSharedContext")){window=glfwCreateWindow(1,1,"MCVulkanRT GL worker",0,share);}
        finally{glfwWindowHint(GLFW_VISIBLE,GLFW_TRUE);}
        if(window==0)throw new IllegalStateException("Cannot create shared GL context");
        var service=new AsyncGlPrograms(window);
        active=service;service.worker.start();
    }
    public static boolean running(){return active!=null;}
    public static boolean ready(){var s=active;return s==null||s.ready;}
    static void checkCompilerThread(){
        var s=active;
        if(s!=null&&Thread.currentThread()!=s.worker)throw new IllegalStateException("Synchronous mod shader compilation is forbidden");
    }
    public static boolean owns(int id){var s=active;return s!=null&&s.programs.containsValue(id);}
    public static void shutdown(){
        var s=active;if(s==null)return;
        s.stopping=true;s.worker.interrupt();
        // No join: the worker owns deletion and its context stays alive until it exits.
    }
    private static String key(RenderPipeline p,Identifier fragment){
        var defines=p.getShaderDefines();
        return DisplayShaderLayout.resource("gl",fragment.getPath().substring(5),"fsh",defines.values(),defines.flags()).substring(ROOT.length());
    }
    public static boolean request(RenderPipeline p){
        var s=active;if(s==null)return true;
        var key=key(p,p.getFragmentShader());
        if(s.programs.containsKey(key))return true;
        if(s.scheduled.add(key))s.queue.offerLast(key);
        return false;
    }
    public static int lookup(RenderPipeline p,Identifier fragment){
        var s=active;
        return s==null?0:s.programs.getOrDefault(key(p,fragment),0);
    }
    static int compute(String name){
        Integer id=active.programs.get(name+".comp.spv");
        if(id==null)throw new IllegalStateException("Compute program not ready: "+name,active.failure);
        return id;
    }
    private void work(long window){
        try{
            try(var span=StageTiming.cpu("startup.bindWorkerContext",0,0)){
            glfwMakeContextCurrent(window);
            if(glfwGetCurrentContext()!=window)throw new IllegalStateException("Cannot bind shared GL context");
            GL.createCapabilities();
            }
            MCVulkanRTClient.LOG.info("GL_ASYNC_START: {}",glGetString(GL_VERSION));
            try(var span=StageTiming.cpu("startup.openCache",0,0)){cache=new GlProgramCache();}
            var dir=FabricLoader.getInstance().getModContainer("mcvulkanrt").orElseThrow().findPath(ROOT).orElseThrow();
            try(var paths=Files.walk(dir)){
                var files=paths.filter(Files::isRegularFile).map(p->dir.relativize(p).toString().replace('\\','/'))
                        .filter(f->!f.startsWith("terrain_shadow.")&&(f.endsWith(".fsh.spv")||f.endsWith(".comp.spv"))).sorted().toList();
                if(files.isEmpty())throw new IllegalStateException("Missing packaged display shaders");
                for(String file:files){
                    if(stopping)return;
                    if(file.contains("terrain_diffuse_receiver.")&&file.contains(".cutout_layers-")
                            &&!PrecompiledDisplayShaders.cutoutSupport(GL.getCapabilities()).supported())continue;
                    link(file);
                }
            }
            ready=true;
            MCVulkanRTClient.LOG.info("GL_ASYNC_BASE_READY: programs={} hits={} stored={} rejected={}",programs.size(),cache.hits,cache.stored,cache.rejected);
            while(!stopping){
                String file=queue.takeFirst();
                link(file);
                MCVulkanRTClient.LOG.info("GL_ASYNC_READY: {} hits={} stored={} rejected={}",file,cache.hits,cache.stored,cache.rejected);
            }
        }catch(Throwable e){
            if(!stopping){failure=e;MCVulkanRTClient.LOG.error("GL_ASYNC_FAILED",e);}
        }finally{
            if(glfwGetCurrentContext()==window){
                if(stopping)programs.values().forEach(org.lwjgl.opengl.GL20C::glDeleteProgram);
                GL.setCapabilities(null);glfwMakeContextCurrent(0);
            }
        }
    }
    private void link(String file){
        String vertex=file.endsWith(".comp.spv")?null:switch(file.substring(0,file.indexOf('.'))){
                case "liquid_surface"->file.replace("liquid_surface.","liquid_boundary.").replace(".fsh.",".vsh.");
                case "liquid_boundary","model_receiver","terrain_diffuse_receiver","dielectric_composite","highlight_resolve"->file.replace(".fsh.",".vsh.");
                case "cutout_owner","cutout_recover"->"cutout_tiles.vsh.spv";
                default->file.startsWith("air/")?file.replace(".fsh.",".vsh."):
                        file.contains(".cutout_layers-")?"cutout_tiles.vsh.spv":"screenquad.vsh.spv";
            };
        java.nio.file.Path entry;
        try(var span=StageTiming.cpu("program.readAndHash",0,0)){
            if(span!=null)span.detail(file);
            entry=cache.entry(vertex==null?null:ROOT+vertex,ROOT+file);
        }
        int id;
        try(var span=StageTiming.cpu("program.restoreBinary",0,0)){
            id=cache.load(entry);
            if(span!=null){span.detail(file);span.units(id==0?0:1);}
        }
        if(id!=0){glFlush();programs.put(file,id);return;}
        if(vertex==null)try(var span=StageTiming.cpu("program.compute",0,0)){
            if(span!=null)span.detail(file);
            id=PrecompiledDisplayShaders.compileCompute(file.substring(0,file.indexOf('.')),cache);
        }
        else{
            var label=Identifier.fromNamespaceAndPath("mcvulkanrt","core/"+file.substring(0,file.indexOf('.')));
            int v,f=0;
            try(var span=StageTiming.cpu("program.vertex",0,0)){
                if(span!=null)span.detail(vertex);
                v=PrecompiledDisplayShaders.loadStage(label,ShaderType.VERTEX,ROOT+vertex).getShaderId();
            }
            try{
                try(var span=StageTiming.cpu("program.fragment",0,0)){
                    if(span!=null)span.detail(file);
                    f=PrecompiledDisplayShaders.loadStage(label,ShaderType.FRAGMENT,ROOT+file).getShaderId();
                }
                id=glCreateProgram();cache.prepare(id);glAttachShader(id,v);glAttachShader(id,f);
                try(var span=StageTiming.cpu("program.link",0,0)){
                    if(span!=null)span.detail(file);
                    glLinkProgram(id);
                }
                try(var span=StageTiming.cpu("program.linkStatus",0,0)){
                    if(span!=null)span.detail(file);
                    if(glGetProgrami(id,GL_LINK_STATUS)==0){String error=glGetProgramInfoLog(id);glDeleteProgram(id);throw new IllegalStateException(file+": "+error);}
                }
                glDetachShader(id,v);glDetachShader(id,f);
            }finally{glDeleteShader(v);if(f!=0)glDeleteShader(f);}
        }
        glFlush();programs.put(file,id);
        try(var span=StageTiming.cpu("program.storeBinary",0,0)){
            if(span!=null)span.detail(file);
            cache.store(entry,id);
        }
    }
}
