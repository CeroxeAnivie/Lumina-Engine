// JDK 25, offline only: java tools/StageTails.java recording.jfr report-dir [native.csv]
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import jdk.jfr.consumer.*;

/** Never sum overlapping queues. On the render thread the innermost interval
 * owns each nanosecond; uncovered gaps remain visible, including between ticks. */
final class StageTails {
    record Key(long frame,long camera,long sequence) {}
    record Span(long id,Key key,String name,long start,long end,long queue,boolean gpu,String detail,long units) {}
    record Device(Key key,String name,String status,long start,long end) {}
    record Range(long start,long end,String name) {}
    record Window(long group,String name) {}
    static final String TICK="frame.runTickInclusive";
    static final class Frame {
        final Key key;
        final long index,start,end;
        final String pose;
        final Map<String,Long> cost=new HashMap<>();
        final List<String> missing=new ArrayList<>();
        Frame(Key k,long i,long a,long b,String pose){
            if(b<=a)throw new IllegalArgumentException("Invalid frame interval: "+k);
            key=k;index=i;start=a;end=b;this.pose=pose;
        }
        long length(){return end-start;}
        void add(String name,long ns){if(ns>=0)cost.merge(name,ns,Long::sum);else missing.add(name+":invalid");}
    }
    final Map<Window,List<Frame>> windows=new LinkedHashMap<>();
    final Map<Long,Device> gpu=new HashMap<>();
    final Map<Long,List<Span>> render=new HashMap<>();
    final Map<Key,List<Span>> workers=new HashMap<>();
    final List<Span> startup=new ArrayList<>();
    final Map<Long,List<Range>> displays=new HashMap<>();
    final List<Range> pauses=new ArrayList<>();
    final List<Span> ticks=new ArrayList<>();
    final Map<Long,List<String[]>> nativeRows=new HashMap<>();
    final Set<Long> ambiguous=new HashSet<>();
    boolean nativeRequested;
    int lost;
    static Key key(RecordedEvent e){return new Key(e.getLong("frame"),e.getLong("camera"),e.getLong("sequence"));}
    static long epochNs(java.time.Instant t){return t.getEpochSecond()*1_000_000_000L+t.getNano();}
    void read(Path recording)throws IOException{
        Long clockOffset=null;
        try(var input=new RecordingFile(recording)){
            while(input.hasMoreEvents()){
                var e=input.readEvent();
                switch(e.getEventType().getName()){
                    case "luminaengine.StageInterval" -> {
                        var window=new Window(e.getLong("group"),Objects.toString(e.getString("window"),"benchmark"));
                        windows.computeIfAbsent(window,k->new ArrayList<>()).add(new Frame(key(e),e.getLong("index"),
                            e.getLong("startNs"),e.getLong("endNs"),e.getFloat("yaw")+"/"+e.getFloat("pitch")));
                    }
                    case "luminaengine.Stage" -> {
                        var s=new Span(e.getLong("id"),key(e),e.getString("stage"),e.getLong("startNs"),e.getLong("endNs"),
                            e.getLong("enqueuedNs"),e.getBoolean("gpuRequested"),e.getString("detail"),e.getLong("units"));
                        if(s.end<s.start)throw new IOException("Reversed stage: "+s);
                        if(s.name.equals(TICK)){
                            ticks.add(s);
                            if(clockOffset==null)clockOffset=epochNs(e.getStartTime())-s.start;
                        }else if(s.key.frame>0)render.computeIfAbsent(s.key.frame,k->new ArrayList<>()).add(s);
                        else if(s.key.camera>0&&s.key.sequence>0)workers.computeIfAbsent(s.key,k->new ArrayList<>()).add(s);
                        else startup.add(s);
                    }
                    case "luminaengine.GlStage" -> {
                        var d=new Device(key(e),e.getString("stage"),e.getString("status"),e.getLong("gpuStart"),e.getLong("gpuEnd"));
                        if(gpu.put(e.getLong("id"),d)!=null)throw new IOException("Duplicate GL event id");
                    }
                    case "luminaengine.FrameDeliveryTiming" -> {
                        if(!e.hasField("frame"))break;
                        var list=displays.computeIfAbsent(e.getLong("frame"),k->new ArrayList<>());
                        for(String field:List.of("drainNs","optionsNs","constantsNs","slotNs","inputFenceNs","glCopyNs","d3dSubmitNs","presentNs","stateNs"))
                            list.add(new Range(0,e.getLong(field),"DXGI/"+field.substring(0,field.length()-2)));
                    }
                    case "jdk.GCPhasePause" -> pauses.add(new Range(epochNs(e.getStartTime()),epochNs(e.getEndTime()),"JVM/gcPauseOverlap"));
                    case "jdk.DataLoss" -> lost++;
                }
            }
        }
        if(clockOffset!=null){long delta=clockOffset;pauses.replaceAll(p->new Range(p.start-delta,p.end-delta,p.name));}
        if(windows.isEmpty()){
            ticks.sort(Comparator.comparingLong(Span::end));
            var frames=new ArrayList<Frame>();
            for(int i=1;i<ticks.size();i++){
                Span a=ticks.get(i-1),b=ticks.get(i);
                if(b.key.frame==a.key.frame+1)frames.add(new Frame(b.key,i-1,a.end,b.end,""));
                else lost++;
            }
            if(!frames.isEmpty())windows.put(new Window(0,"runTick-return (includes menus; not benchmark)"),frames);
        }
        if(windows.isEmpty()||render.isEmpty())throw new IOException("No usable stage intervals; check luminaengine.stageTiming and JFR events");
        var seen=new HashSet<Long>();
        for(var t:ticks)if(t.key.sequence>0&&!seen.add(t.key.sequence))ambiguous.add(t.key.sequence);
    }
    void readNative(Path path)throws IOException{
        nativeRequested=true;
        Map<Long,String> identities=new HashMap<>();
        try(var lines=Files.newBufferedReader(path)){
            for(String line;(line=lines.readLine())!=null;){
                if(line.startsWith("# status=shutdown")){System.err.println(line);continue;}
                if(line.isBlank()||line.startsWith("#")||line.startsWith("frame,"))continue;
                var r=line.split(",",-1);
                if(r.length!=15)throw new IOException("Unexpected native GPU CSV schema");
                long seq=Long.parseLong(r[6]);String identity=r[13]+":"+r[0]+":"+r[7];
                String old=identities.putIfAbsent(seq,identity);
                if(old!=null&&!old.equals(identity))ambiguous.add(seq);
                nativeRows.computeIfAbsent(seq,k->new ArrayList<>()).add(r);
            }
        }
    }
    // Sweep the clipped ranges. Inputs may be nested, repeated, or cross a benchmark boundary.
    static void exclusive(Frame f,List<Range> spans){
        spans.sort(Comparator.comparingLong(Range::start).thenComparing(Comparator.comparingLong(Range::end).reversed()));
        var stack=new ArrayDeque<Range>();long cursor=f.start;
        for(var s:spans){
            long start=Math.max(f.start,s.start),end=Math.min(f.end,s.end);
            if(start>=end)continue;
            while(!stack.isEmpty()&&stack.peek().end<=start){
                Range old=stack.pop();f.add("CPU/"+old.name,old.end-cursor);cursor=old.end;
            }
            if(!stack.isEmpty()&&stack.peek().end<end){f.missing.add("crossing:"+s.name);continue;}
            if(start>cursor)f.add(stack.isEmpty()?"CPU/uncovered":"CPU/"+stack.peek().name,start-cursor);
            cursor=start;stack.push(new Range(start,end,s.name));
        }
        while(!stack.isEmpty()){Range s=stack.pop();f.add("CPU/"+s.name,s.end-cursor);cursor=s.end;}
        if(cursor<f.end)f.add("CPU/uncovered",f.end-cursor);
    }
    void measure(Frame f){
        List<Range> ranges=new ArrayList<>();
        List<Range> waits=new ArrayList<>();
        var workerKeys=new HashSet<Key>();
        for(long id=f.key.frame-1;id<=f.key.frame+1;id++)for(var s:render.getOrDefault(id,List.of())){
            if(s.end>f.start&&s.start<f.end){
                ranges.add(new Range(s.start,s.end,s.name));
                if(s.name.startsWith("wait."))waits.add(new Range(Math.max(s.start,f.start),Math.min(s.end,f.end),s.name));
            }
            if(id!=f.key.frame)continue;
            if(s.key.sequence>0&&s.key.camera>0)workerKeys.add(new Key(0,s.key.camera,s.key.sequence));
            if(!s.gpu)continue;
            Device d=gpu.get(s.id);
            if(d==null)f.missing.add(s.name+":missing");
            else if(!d.key.equals(s.key)||!d.name.equals(s.name))f.missing.add(s.name+":mismatch");
            else if(!"complete".equals(d.status)||d.end<d.start)f.missing.add(s.name+":"+d.status);
            else f.add("GL/"+d.name,d.end-d.start);
        }
        if(ranges.isEmpty())f.missing.add("no-render-events");
        exclusive(f,ranges);
        for(Key k:workerKeys)for(var s:workers.getOrDefault(k,List.of())){
            f.add("Worker/"+s.name,s.end-s.start);
            if(s.queue!=0)f.add("Worker/owner.queue",s.start-s.queue);
            for(var wait:waits){
                long overlap=Math.min(s.end,wait.end)-Math.max(s.start,wait.start);
                if(overlap>0)f.add("Overlap/"+wait.name+":"+s.name,overlap);
                if(s.queue!=0){
                    long queued=Math.min(s.start,wait.end)-Math.max(s.queue,wait.start);
                    if(queued>0)f.add("Overlap/"+wait.name+":owner.queue",queued);
                }
            }
        }
        for(var r:displays.getOrDefault(f.key.frame,List.of()))f.add(r.name,r.end);
        for(var r:pauses)if(r.start<f.end&&r.end>f.start)f.add(r.name,Math.min(f.end,r.end)-Math.max(f.start,r.start));
        if(nativeRequested&&f.key.sequence>0){
            if(ambiguous.contains(f.key.sequence)){f.missing.add("native:ambiguous-sequence");return;}
            var rows=nativeRows.get(f.key.sequence);
            if(rows==null){f.missing.add("native:no-row");return;}
            for(var r:rows){
                if(!r[12].equals("complete")||r[5].isBlank()){f.missing.add(r[4]+":"+r[12]);continue;}
                double ns=Double.parseDouble(r[5])*1e6;
                if(!Double.isFinite(ns)||ns<0){f.missing.add(r[4]+":invalid");continue;}
                f.add("D3D12-"+r[1]+"/"+r[4],Math.round(ns));
            }
        }
    }
    static int rank(int n,int percent){return (n*percent+99)/100-1;}
    static String ms(long ns){return String.format(Locale.ROOT,"%.4f",ns/1e6);}
    static String csv(String s){return "\""+s.replace("\"","\"\"")+"\"";}
    record Baseline(long median,int count) {}
    static Map<String,Baseline> baseline(List<Frame> normal){
        Map<String,List<Long>> values=new HashMap<>();
        for(Frame f:normal)f.cost.forEach((k,v)->values.computeIfAbsent(k,x->new ArrayList<>()).add(v));
        Map<String,Baseline> result=new HashMap<>();
        values.forEach((k,v)->{Collections.sort(v);result.put(k,new Baseline(v.get(rank(v.size(),50)),v.size()));});
        return result;
    }
    static long score(Frame f,String k,Map<String,Baseline> base){
        // Unmatched observations can be important, but are never labelled a delta.
        return base.containsKey(k)?f.cost.get(k)-base.get(k).median:f.cost.get(k);
    }
    static String top(Frame f,String prefix,Map<String,Baseline> base){
        return f.cost.keySet().stream().filter(k->k.startsWith(prefix)&&score(f,k,base)>0)
            .sorted(Comparator.<String>comparingLong(k->score(f,k,base)).reversed().thenComparing(k->k)).limit(3)
            .map(k->k+" "+ms(f.cost.get(k))+(base.containsKey(k)?" (+"+ms(score(f,k,base))+")":" (no baseline)"))
            .collect(Collectors.joining("; "));
    }
    static void recurring(Writer out,List<Frame> band,Map<String,Baseline> base)throws IOException{
        Map<String,List<Long>> excess=new HashMap<>();
        for(Frame f:band)for(String k:f.cost.keySet())if(base.containsKey(k))
            excess.computeIfAbsent(k,x->new ArrayList<>()).add(score(f,k,base));
        Map<String,Long> typical=new HashMap<>();
        excess.forEach((k,v)->{Collections.sort(v);long mid=v.get(rank(v.size(),50));if(mid>0&&2*v.size()>=band.size())typical.put(k,mid);});
        out.write("P95 band (P93-P97) recurring excess; observed/band:\n");
        for(String lane:List.of("CPU/","Worker/","Overlap/","GL/","D3D12-","DXGI/")){
            for(String k:typical.keySet().stream().filter(k->k.startsWith(lane)).sorted(Comparator.comparingLong((String k)->typical.get(k)).reversed()).limit(3).toList())
                out.write("  "+k+" +"+ms(typical.get(k))+"  "+excess.get(k).size()+"/"+band.size()+"\n");
        }
    }
    void report(Path out)throws IOException{
        Files.createDirectories(out);
        try(var summary=Files.newBufferedWriter(out.resolve("summary.txt"));var frames=Files.newBufferedWriter(out.resolve("frames.csv"));
            var details=Files.newBufferedWriter(out.resolve("tail-stages.csv"));var timeline=Files.newBufferedWriter(out.resolve("timeline.csv"))){
            summary.write("ms; nearest rank. CPU exclusive, other lanes may overlap. + = excess vs P25-P75 frame cohort, observed values only.\n");
            summary.write("JFR loss events / skipped tick gaps: "+lost+"; absence of GC events does not exclude GC.\n");
            frames.write("group,window,index,frame,camera,sequence,yaw_pitch,start_ns,end_ns,ms,rank,labels,cpu_top,worker_top,wait_overlap_top,gl_top,d3d_top,dxgi_top,missing\n");
            details.write("group,index,frame,sequence,stage,ms,normal_ms,excess_ms,observed_normal,normal_count\n");
            timeline.write("frame,camera,sequence,id,stage,start_ns,end_ns,queue_start_ns,units,detail,gl_status,gl_start,gl_end\n");
            var timelineRows=new ArrayList<>(startup);render.values().forEach(timelineRows::addAll);workers.values().forEach(timelineRows::addAll);
            timelineRows.sort(Comparator.comparingLong(Span::start));
            for(var s:timelineRows){
                Device d=gpu.get(s.id);
                timeline.write(s.key.frame+","+s.key.camera+","+s.key.sequence+","+s.id+","+s.name+","+s.start+","+s.end+","+s.queue+","+s.units+","+csv(Objects.toString(s.detail,""))+","+
                    (d==null?(s.gpu?"missing":"off")+",,":d.status+","+d.start+","+d.end)+"\n");
            }
            for(var entry:windows.entrySet()){
                var w=entry.getKey();var list=entry.getValue();int n=list.size();
                list.sort(Comparator.comparingLong(f->f.index));
                int gaps=0;
                for(int i=0;i<n;i++){
                    Frame f=list.get(i);measure(f);
                    if(i>0&&(f.index!=list.get(i-1).index+1||f.start!=list.get(i-1).end)){gaps++;f.missing.add("interval-gap");}
                }
                list.sort(Comparator.comparingLong(Frame::length));
                int p95=rank(n,95),p99=rank(n,99);
                var normal=list.subList(rank(n,25),rank(n,75)+1);var base=baseline(normal);
                summary.write("\n"+w+" n="+n+" gaps="+gaps+" incomplete="+list.stream().filter(f->!f.missing.isEmpty()).count()+
                    " P50="+ms(list.get(rank(n,50)).length())+" P95="+ms(list.get(p95).length())+" P99="+ms(list.get(p99).length())+" max="+ms(list.getLast().length())+"\n");
                if(n<100)summary.write("Small window: inspect raw ranks; P99 may be the maximum.\n");
                recurring(summary,list.subList(rank(n,93),rank(n,97)+1),base);
                for(int i=n-1;i>=0;i--){
                    Frame f=list.get(i);var tags=new ArrayList<String>();
                    if(i==n-1)tags.add("MAX");if(i==p99)tags.add("P99");if(i==p95)tags.add("P95");
                    if(Math.abs(i-p95)==1)tags.add(i<p95?"below-P95":"above-P95");
                    if(i>=p95)tags.add("tail");if(i>=n-5)tags.add("worst5");
                    String labels=String.join("|",tags);
                    String row=w.group+","+csv(w.name)+","+f.index+","+f.key.frame+","+f.key.camera+","+f.key.sequence+","+f.pose+","+f.start+","+f.end+","+ms(f.length())+","+(i+1)+","+labels;
                    boolean show=i>=n-5||Math.abs(i-p95)<=1||i==p99;
                    if(show)summary.write(labels+" index="+f.index+" frame="+f.key.frame+" camera="+f.key.camera+" seq="+f.key.sequence+" ms="+ms(f.length())+" missing="+f.missing+"\n");
                    for(String lane:List.of("CPU/","Worker/","Overlap/","GL/","D3D12-","DXGI/")){
                        String top=top(f,lane,base);row+=","+csv(top);if(show&&!top.isEmpty())summary.write("  "+top+"\n");
                    }
                    if(show&&f.cost.containsKey("JVM/gcPauseOverlap"))summary.write("  GC pause overlap ms="+ms(f.cost.get("JVM/gcPauseOverlap"))+"\n");
                    frames.write(row+","+csv(String.join(";",f.missing))+"\n");
                    if(!tags.isEmpty())for(String k:f.cost.keySet().stream().sorted(Comparator.<String>comparingLong(x->score(f,x,base)).reversed()).toList()){
                        Baseline b=base.get(k);
                        details.write(w.group+","+f.index+","+f.key.frame+","+f.key.sequence+","+csv(k)+","+ms(f.cost.get(k))+","+
                            (b==null?",,0":ms(b.median)+","+ms(score(f,k,base))+","+b.count)+","+normal.size()+"\n");
                    }
                }
            }
        }
    }
    public static void main(String[] args)throws IOException{
        if(args.length<2||args.length>3)throw new IllegalArgumentException("recording.jfr report-dir [native.csv]");
        var data=new StageTails();data.read(Path.of(args[0]));if(args.length==3)data.readNative(Path.of(args[2]));
        data.report(Path.of(args[1]));System.out.println(Files.readString(Path.of(args[1],"summary.txt")));
    }
}
