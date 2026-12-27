package top.ceroxe.mcvulkanrt.shaders;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL41C.*;
import top.ceroxe.mcvulkanrt.MCVulkanRTClient;
import top.ceroxe.mcvulkanrt.RuntimeCache;
import top.ceroxe.mcvulkanrt.diagnostics.StageTiming;

/** Device-local artifacts only. All filesystem and driver calls run on the GL worker. */
final class GlProgramCache {
    private static final int LIMIT=64*1024*1024;
    private final Path directory;
    private final MessageDigest hash;
    private boolean writable=true;
    int hits,stored,rejected;

    GlProgramCache() throws java.security.NoSuchAlgorithmException {
        hash=MessageDigest.getInstance("SHA-256");
        var caps=GL.getCapabilities();
        if(!(caps.OpenGL41||caps.GL_ARB_get_program_binary)||glGetInteger(GL_NUM_PROGRAM_BINARY_FORMATS)==0){directory=null;return;}
        String target="gl-v1\n"+glGetString(GL_VENDOR)+'\n'+glGetString(GL_RENDERER)+'\n'+glGetString(GL_VERSION)+'\n'
                +glGetString(GL_SHADING_LANGUAGE_VERSION)+'\n'+PrecompiledDisplayShaders.cutoutSupport(caps).spirvInterlock();
        String driver=HexFormat.of().formatHex(hash.digest(target.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        directory=RuntimeCache.root(System.getProperties(),FabricLoader.getInstance().getGameDir()).resolve("OpenGLProgramCache").resolve(driver);
        try{Files.createDirectories(directory);}catch(IOException e){disableWrite(e);}
    }
    Path entry(String vertex,String fragment){
        if(directory==null)return null;
        if(vertex!=null)hash.update(hash.digest(PrecompiledDisplayShaders.read(vertex)));
        return directory.resolve(HexFormat.of().formatHex(hash.digest(PrecompiledDisplayShaders.read(fragment)))+".glbin");
    }
    int load(Path entry){
        if(entry==null||!Files.isRegularFile(entry,LinkOption.NOFOLLOW_LINKS))return 0;
        try{
            long size=Files.size(entry);
            if(size<=36||size>LIMIT+36)throw new IOException("Invalid program size");
            byte[] bytes;
            try(var span=StageTiming.cpu("cache.diskRead",0,0)){
                bytes=Files.readAllBytes(entry);
                if(span!=null)span.units(bytes.length);
            }
            if(bytes.length!=size)throw new IOException("Truncated program");
            // Authenticate the entry identity and format as well as the payload.
            byte[] checksum;
            try(var span=StageTiming.cpu("cache.checksum",0,0)){checksum=checksum(entry,bytes);}
            if(!java.util.Arrays.equals(bytes,0,32,checksum,0,32))throw new IOException("Invalid program checksum");
            var binary=MemoryUtil.memAlloc(bytes.length-36);
            int program=0;
            try{
                binary.put(bytes,36,binary.capacity()).flip();
                program=glCreateProgram();
                try(var span=StageTiming.cpu("cache.driverLoad",0,0)){
                    glProgramBinary(program,ByteBuffer.wrap(bytes).getInt(32),binary);
                }
                try(var span=StageTiming.cpu("cache.driverValidate",0,0)){
                    if(glGetError()!=GL_NO_ERROR||glGetProgrami(program,GL_LINK_STATUS)==0)throw new IOException("Driver rejected binary");
                }
                int id=program;program=0;hits++;return id;
            }finally{if(program!=0)glDeleteProgram(program);MemoryUtil.memFree(binary);}
        }catch(IOException e){rejected++;return 0;}
    }
    private byte[] checksum(Path entry,byte[] bytes){
        hash.update(entry.getFileName().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        hash.update(bytes,32,bytes.length-32);return hash.digest();
    }
    void prepare(int program){if(directory!=null&&writable)glProgramParameteri(program,GL_PROGRAM_BINARY_RETRIEVABLE_HINT,GL_TRUE);}
    void store(Path entry,int program){
        if(entry==null||!writable)return;
        int size=glGetProgrami(program,GL_PROGRAM_BINARY_LENGTH);
        if(size<=0||size>LIMIT)return;
        var binary=MemoryUtil.memAlloc(size);
        try{
            int[] length={0},format={0};
            try(var span=StageTiming.cpu("cache.driverExport",0,0)){glGetProgramBinary(program,length,format,binary);}
            if(length[0]!=size||glGetError()!=GL_NO_ERROR)return;
            byte[] data=new byte[36+size];ByteBuffer.wrap(data).position(32).putInt(format[0]).put(binary);
            System.arraycopy(checksum(entry,data),0,data,0,32);
            Path temp=Files.createTempFile(directory,"program-",".part");
            try(var span=StageTiming.cpu("cache.diskWrite",0,0)){
                if(span!=null)span.units(data.length);
                Files.write(temp,data);
                Files.move(temp,entry,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                stored++;
            }finally{Files.deleteIfExists(temp);}
        }catch(IOException e){disableWrite(e);}finally{MemoryUtil.memFree(binary);}
    }
    private void disableWrite(IOException e){
        writable=false;MCVulkanRTClient.LOG.warn("OpenGL disk cache unavailable; retaining programs in memory",e);
    }
}
