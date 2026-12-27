import java.nio.file.*;
import java.util.*;

/** Synthetic clocks only. No recording, client, graphics driver, or native library. */
final class StageTailsTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        var data=new StageTails();var frames=new ArrayList<StageTails.Frame>();
        data.windows.put(new StageTails.Window(1,"test"),frames);
        long t=100_000_000;
        for(int i=1;i<=100;i++){
            var k=new StageTails.Key(i,100+i,200+i);
            long end=t+8_000_000L+(i>=93?3_000_000:0)+(i==100?15_000_000:0);
            frames.add(new StageTails.Frame(k,i-1,t,end,""));
            data.render.put((long)i,List.of(new StageTails.Span(i,k,"mc.render",t+1_000_000,end,0,false,null,-1),
                new StageTails.Span(i+100,k,"wait.lightingOutput",t+2_000_000,end-4_000_000,0,false,null,-1),
                new StageTails.Span(i+200,k,"resolve.witnessDraw",end-3_000_000,end-2_000_000,0,true,"opaque, test",1)));
            var worker=new StageTails.Key(0,k.camera(),k.sequence());
            data.workers.put(worker,List.of(new StageTails.Span(i+300,worker,"owner.plan",t+1_000_000,t+6_000_000,t+1,false,null,-1)));
            if(i!=100)data.gpu.put(i+200L,new StageTails.Device(k,"resolve.witnessDraw",i==99?"overflow":"complete",4,5_000_004));
            t=end;
        }
        Path out=Path.of(args[0]);Files.createDirectories(out);
        var csv=out.resolve("synthetic.csv");
        Files.writeString(csv,"1,graphics,43,2,ShareDirectGain,0.125,295,10,1,0,0,0,complete,1,100\n"+
            "2,graphics,44,3,ShareDirectGain,,296,10,1,0,0,0,shutdown_pending,1,101\n"+
            "3,graphics,45,3,ShareDirectGain,1,297,10,1,0,0,0,complete,1,102\n"+
            "4,graphics,46,3,ShareDirectGain,2,297,10,1,0,0,0,complete,2,103\n");
        data.readNative(csv);data.report(out);
        for(var f:frames)check(f.length()==f.cost.entrySet().stream().filter(e->e.getKey().startsWith("CPU/")).mapToLong(Map.Entry::getValue).sum());
        var p95=frames.get(94);
        check(p95.cost.get("CPU/wait.lightingOutput")==5_000_000);
        check(p95.cost.get("Worker/owner.plan")==5_000_000&&p95.cost.get("Worker/owner.queue")==999_999);
        check(p95.cost.get("Overlap/wait.lightingOutput:owner.plan")==4_000_000);
        check(p95.cost.get("D3D12-graphics/ShareDirectGain")==125_000);
        check(frames.get(95).missing.contains("ShareDirectGain:shutdown_pending"));
        check(frames.get(96).missing.contains("native:ambiguous-sequence"));
        check(frames.get(98).missing.contains("resolve.witnessDraw:overflow"));
        check(frames.getLast().missing.contains("resolve.witnessDraw:missing")&&!frames.getLast().cost.containsKey("GL/resolve.witnessDraw"));
        var result=Files.readString(out.resolve("summary.txt"));
        check(result.contains("P95=11.0000 P99=11.0000 max=26.0000"));
        check(result.contains("CPU/wait.lightingOutput +3.0000  5/5"));
        check(result.contains("P95|tail index=94 frame=95"));
        check(Files.readAllLines(out.resolve("frames.csv")).size()==101);
        System.out.println("PASS: exact ranks, exclusive host, worker queue, delayed GL, native ambiguity, missing data, CSV and tail report");
    }
}
