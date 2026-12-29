package top.ceroxe.luminaengine.diagnostics;

import static org.lwjgl.opengl.GL33C.*;

/** Render-context only. No flush, finish, waits, or reuse of outstanding query IDs. */
final class GlStageQueries {
    private static final int CAPACITY=256;
    private static final int[] ids=new int[2*CAPACITY];
    private static final StageTiming.Host[] pending=new StageTiming.Host[CAPACITY];
    private static final boolean[] ended=new boolean[CAPACITY];
    private static int cursor,count;
    private GlStageQueries(){}

    static int begin(StageTiming.Host host){
        if(count==CAPACITY){emit(host,"overflow",-1,-1);return -1;}
        int i=cursor;
        while(pending[i]!=null)i=(i+1)%CAPACITY;
        cursor=(i+1)%CAPACITY;
        if(ids[2*i]==0){ids[2*i]=glGenQueries();ids[2*i+1]=glGenQueries();}
        pending[i]=host;ended[i]=false;count++;
        glQueryCounter(ids[2*i],GL_TIMESTAMP);
        return i;
    }
    static void end(int i){glQueryCounter(ids[2*i+1],GL_TIMESTAMP);ended[i]=true;}
    static void collect(){
        if(count==0)return;
        for(int i=0;i<CAPACITY;i++){
            if(pending[i]==null||!ended[i])continue;
            int first=ids[2*i],last=ids[2*i+1];
            if(glGetQueryObjecti(last,GL_QUERY_RESULT_AVAILABLE)==0||glGetQueryObjecti(first,GL_QUERY_RESULT_AVAILABLE)==0)continue;
            long start=glGetQueryObjectui64(first,GL_QUERY_RESULT),end=glGetQueryObjectui64(last,GL_QUERY_RESULT);
            emit(pending[i],end>=start?"complete":"invalid",start,end);
            pending[i]=null;count--;
        }
    }
    static void close(){
        collect();
        for(int i=0;i<CAPACITY;i++){
            if(pending[i]!=null)emit(pending[i],ended[i]?"pending":"unclosed",-1,-1);
            pending[i]=null;
            if(ids[2*i]!=0){glDeleteQueries(ids[2*i]);glDeleteQueries(ids[2*i+1]);ids[2*i]=ids[2*i+1]=0;}
        }
        count=cursor=0;
    }
    private static void emit(StageTiming.Host host,String status,long start,long end){
        var result=new StageTiming.Gpu();result.id=host.id;result.stage=host.stage;
        result.frame=host.frame;result.camera=host.camera;result.sequence=host.sequence;result.status=status;
        result.gpuStart=start;result.gpuEnd=end;result.elapsedNs="complete".equals(status)?end-start:-1;
        result.commit();
    }
}
