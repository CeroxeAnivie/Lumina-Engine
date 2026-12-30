"""Offline v5 receiver ledger: audit-only sidecar, spatial joins and cohort comparison."""
import argparse
from collections import Counter,defaultdict
from pathlib import Path
import csv,hashlib,json,math,re,struct
from world_diagnostics import records,require,rows,write,DETAIL_BYTES,summarize
from world_focus import REASONS,BUCKET,ratio
from world_pressure import load
from world_study import identity

BANK=struct.Struct('<320Q')
OFFSET=DETAIL_BYTES-65536+11264
assert OFFSET+2*BANK.size==DETAIL_BYTES-65536+16384
NAMES=[('partial','overflowBed','native','secondary','ownership','support','retainBounce','retainDirect'),
       ('primaryExact','primaryShared','primaryMask','unused','secondaryExact','secondaryShared','secondaryMask','reserved')]
WORK='queries nodes candidates shadows dark sampled ticks thin'.split()
AREA=['published reads centers shared rejects partialRetained layeredHits reserved'.split(),
      'candidates loaded eligible evaluated published nodes candidatesVisited shadows'.split()]

def check(v,bank,s,old):
    require(v[0]==0x4c3301 and v[1]==s&0xffffffff and v[2] in (4,8,16,32,64),'ledger version/sequence/width')
    require(v[3]==old['entered'] and v[4]==old['eval']==sum(v[256::8]),'integration closure')
    require(v[27]==old['visitedSlots'] and v[28]==sum(v[224:240])==sum(v[240:256])==old['shadowRequests'],'shadow population')
    require(v[29]==old['local.dark']==sum(v[232:240])==sum(v[248:256]),'dark population')
    require(all(sum(v[257+j::8])<=v[26+j] for j in range(4)),'attributed work exceeds all queries')
    require(all(v[k+5]<=v[k] and v[k+7]<=v[k] and v[k+4]<=v[k+3] for k in range(256,320,8)),'evaluation bins')
    a=lambda j:sum(v[32+j:168:8])
    if bank:
        require(v[5]==old['groupScans']==a(0)==sum(v[168:200])==sum(v[200:217]),'scan closure')
        require(v[9]<=v[11] and v[13]<=v[5] and v[7]<=v[6] and v[10]==old['secondarySize'],'search work')
        require(a(0)-v[32]==old['secondCandidates'] and a(1)>=a(2)==a(3)==a(4)==old['partialSecondary'],'secondary production')
        require(all(v[i+3]==v[i+2]<=v[i+1]<=v[i] for i in range(32,168,8)),'size funnel')
        require(v[15]==v[44] and sum(v[288::8])==a(3),'representative downgrade')
    else:
        require(a(1)==old['secondaryReads'] and a(2)==old['secondaryCenters'] and a(3)==old['secondaryGroupHits'],'consumer totals')
        require(sum(v[5:13])==old['colorCompared'] and all(v[i+8]<=v[i] for i in range(5,13)),'proxy comparison')
        require(sum(v[168:222:3])==v[4] and sum(v[170:222:3])==v[304]+v[312],'fallback causes')
        require(not v[222] and not v[223],'unknown rejection')
        for i in range(32,168,8):
            n=(i-32)//8
            require(v[i+1]==sum(v[i+2:i+5]) and v[i+5]<=v[i+4] and v[i+6]<=v[i+2]+v[i+3]<=n*v[i] and v[i+2]<=v[i],'secondary consumption')

def dense(words,view,grid,v):
    import numpy as np
    w,h=view;gx,gy=grid;a=np.frombuffer(words,dtype='<u4').reshape(h,w)
    require(np.all(a>>31),'incomplete ledger pixels')
    cx=(2*np.arange(w)+1)*gx//(2*w);cy=(2*np.arange(h)+1)*gy//(2*h)
    cells=(cy[:,None]*gx+cx).ravel();n=gx*gy
    def count(mask):return np.bincount(cells[mask.ravel()],minlength=n)
    size=((a>>10)&31);route=(a>>16)&3;attempt=((a>>15)&1)!=0
    require(np.all(size<=16) and np.all(route<=2) and not np.any((route!=0)&~attempt),'invalid packet map')
    require(not np.any(count(size>0)>1),'duplicate publication')
    area=np.bincount(cells,weights=size.ravel(),minlength=n).astype(np.int64)
    hit=count(route>0);reads=count(attempt);centers=count(route==1)
    require(np.all(centers<=1) and np.all(hit<=area) and not np.any((reads>0)&(area==0)),'unmatched use')
    matrix=np.bincount(area*17+hit,minlength=289).reshape(17,17)
    for k in range(1,17):
        i=32+8*k;mask=area==k
        require(matrix[k].sum()==v[i] and reads[mask].sum()==v[i+1] and centers[mask].sum()==v[i+2] and hit[mask].sum()==v[i+2]+v[i+3],'cell totals disagree')
    errors=(a>>20)&15
    require(np.bincount(errors.ravel(),minlength=16)[8:].tolist()==list(v[5:13]),'proxy map mismatch')
    return dict(byPublishedAreaAndConsumers=matrix[1:].tolist(),unused=int(matrix[1:,0].sum()),onlyOne=int(matrix[1:,1].sum()),
                multiple=int(matrix[1:,2:].sum()),noRead=int(((area>0)&(reads==0)).sum()),rejectedOnly=int(((reads>0)&(hit==0)).sum()),
                retainedBed=np.bincount(((a>>18)&3).ravel(),minlength=4).tolist()[1:],
                comparableByLayer=[np.bincount(errors[((a>>25)&1)==b],minlength=16)[8:].tolist() for b in (0,1)])

def section(v,b):
    groups={}
    for i,name in enumerate(NAMES[b]):
        start=256+i*8;work=dict(zip(WORK,v[start:start+8]));n=work.pop('queries');work['eval']=n
        if n:groups[name]=dict(**work,meanSampledTicks=ratio(work['ticks'],work['sampled']),nodesPerEval=work['nodes']/n,shadowsPerEval=work['shadows']/n)
    out=dict(eval=v[4],pixels=v[3],groups=groups,byArea={n:dict(zip(AREA[b],v[32+8*n:40+8*n])) for n in range(17)},
        shadowSplit=v[224:240],potential={'visibleOrPartial':dict(zip(BUCKET,v[240:248])),'dark':dict(zip(BUCKET,v[248:256]))},
        work=dict(zip('collectorSteps roots executedTasks receiverQueries nodes candidates shadows dark'.split(),v[22:30])))
    if b:
        out.update(search=dict(zip('cells taps conditionalAboveReadSites islands expansions selectionVisits capacity waves sampled sampledTicks downgraded'.split(),v[5:16])),
                   expansionEfficiency=ratio(v[9],v[11]),steps31plus=v[168:200],islands16plus=v[200:217])
    else:
        out.update(proxy=dict(zip(BUCKET,v[5:13])),proxySupportOnly=dict(zip(BUCKET,v[13:21])),
                   rejects={name:dict(zip(('calls','headerPlusPayloadReads','retained'),v[168+3*j:171+3*j])) for j,name in enumerate(REASONS[4:])})
    return out

def decode(d):
    m=load(d,'meta');identity(m);require(m.get('ledgerVersion')==1 and m.get('pressureComplete'),'wrong package or incomplete pressure')
    f=load(d,'focus-summary');view=tuple(f['view']);grid=tuple(f['grid']);nb=1+(grid!=view)
    require(m['pid']==f['pid'] and m['focusVersion']==3 and m['auditVersion']==3,'identity')
    old=defaultdict(dict);revs={}
    for row in rows(d/'audit-counts.csv'):
        s=int(row['sequence']);r=int(row['revision']);b=int(row['pass']=='WorldLighting')
        require(revs.setdefault(s,r)==r,'revision mismatch');old[s,b][row['key']]=int(row['count'])
    require(len(revs)==f['audit']>1,'audit window')
    seqs={s:(revs[s],DETAIL_BYTES+(4*math.prod(view) if i%64==0 else 0)) for i,s in enumerate(sorted(revs)) if i%8==0}
    maps={};totals=[[0]*320 for _ in range(nb)]
    with (d/'audit.csv.tiles').open('rb') as src,(d/'ledger-frames.jsonl').open('w',encoding='utf8') as out:
        for s,r,data in records(src,seqs,view,3):
            display,producer=(BANK.unpack_from(data,OFFSET+2560*b) for b in range(2))
            require(all(display[k]==producer[k+4] for k in range(32,168,8)),'producer/consumer join')
            if nb==1:require(not any(producer),'unexpected native producer')
            for b,v in enumerate((display,producer)[:nb]):
                check(v,b,s,old[s,b]);totals[b]=[x+y for x,y in zip(totals[b],v)]
                out.write(json.dumps(dict(sequence=s,revision=r,passIndex=b,**section(v,b)))+'\n')
            if len(data)>DETAIL_BYTES:maps[s]=dense(data[DETAIL_BYTES:],view,grid,display)
    require(maps,'missing dense maps')
    result=dict(frames=len(seqs),pid=m['pid'],dense=maps,display=section(totals[0],0),grid=section(totals[1],1) if nb==2 else None,
        notes=['One neighborhood per eight instrumented frames; full maps every 64. Totals within this subset only.',
               'Producer costs use original component size; publications and reads use final size. Downgraded representatives move to size one.',
               'Shadow split index = dark*8 + dynamic*4 + couldWin*2 + firstStaticFullOpaque. Dark is not a visibility certificate.',
               'Audit ticks overlap and include instrumentation. No conversion to frame ms. Proxy error is linear pre-tonemap and same-owner only.'])
    write(d/'ledger-summary.json',result);print('Verified ledger:',len(seqs),'frames,',len(maps),'dense joins')


QUESTIONS='''
F OLD|实际减少了多少求值、节点、阴影|beforeAfter：两阶段每帧计数和变化，另看收集器步数
F OLD no_retain keep_children rewalk unsplit HW|少算后为何仍变慢|按派发拆成本，单变量差值与硬件停顿交叉核对
F|哪些条件使复用失败|rejects：首拒、读包、保留分量；byArea 二号包；focus 多重失败位
F OLD|有效求值的平均成本|stageNsPerEval 是整段摊销，分组时钟只看相对值
F OLD scan_only no_search|少一次求值的代价|amortization 及搜索与完整二号包净差；不可相加
F OLD HW|少发 Wave 还是少用线程|waves：实际发起、有效槽、薄波、密集图和硬件指令
REG OLDREG|每线程寄存器前后对比|按程序、变体分别读取寄存器数
LIMIT OLDLIMIT|是否跨分配临界点|registerLimitedWarps、分配单位与容量，不能用字节码大小推断
OCC OLDOCC|驻留是否下降|residentWarps、occupancyPct，保持同 GPU 同配置
SPILL OLDSPILL|是否溢出|spillBytes 和 local 读写分列，local 不等于 spill
J REG SUBHW|普通像素的固定负担|O/J 同一不透明子集，对照编译后资源与实测时间
IR ICACHE OLDICACHE|指令缓存压力|静态 DXIL 调用点、原生代码大小与硬件 I-cache miss
J B HW|综合着色器耦合|O/J 和 A/B，比较相同子集与省略高清回退的不同效应
F OLD|二号包新增多少|partialSecondary、候选、实际求值、降级为单点分别核对
F|生产后有几个消费者|dense 按发布面积×成功消费者，零读、全拒、单用、多用
F OLD scan_only|新增一次网格积分消除多少高清补算|amortization 跨版净比值及单独去除生产的实测差，非逐像素因果
F no_search scan_only|最大连续域多读多少|search 逻辑 ID/层头/条件上读与差分；不是物理访问量
F no_search scan_only|慢格是否拖累整组|steps31plus、expansionEfficiency 及两组相同输出的计时差
F skip_pair|两个像素值得共享吗|候选面积 2 漏斗、最终面积 2 命中和单独跳过的帧差
F Y D|正午仍有大量局部请求的原因|分阶段、动态位、可赢、潜在强度、接收层及暗结果
F keep_children unsplit rewalk|区域后仍遍历多少|根、实际任务、收集、叶和热点分段；失败重复量
F D|暗结果中哪些可提前排除|首遮挡状态、重复遮挡者、可赢位；全暗历史不能授权删除
F C|预组织候选的收益空间|N/C 列表回放，同帧验证、超限率；不是预构建净收益
F SOLO|邻域共享的上限|同帧并交集，匹配接收点，截断样本剔除
F P SOLO HW|树是否适配并发查询|区域长尾、额外候选、计算均衡度、硬件等待和 A/P
F|哪些重算涉及归属|分层、标识、支持和投影分开，未证明可省一律保留
F baseline X|精度补偿有多少|同面可比像素误差、基色门槛和插值两项独立代价
F B S VISUAL|只保基本关系的成本空间|材料底线与去补算不是可用方案，需实际画质和运动对照
F baseline VISUAL|低精度近似是否自然稳定|同面代理偏差和受控近似，必须有正常速度前后移动与显露复核
F OLD NATIVE B S|高清端追回了多少细节|两档工作放大率、层/归属/支持分类和反事实下界
'''.strip().splitlines()
assert len(QUESTIONS)==30

def questions(available):
    result=[]
    for i,line in enumerate(QUESTIONS,1):
        needs,title,source=line.split('|');missing=sorted(set(needs.split())-set(available))
        result.append(dict(id=i,title=title,evidence=source,missing=missing,
                           status='待补证据' if missing else '可分析；不等同于因果证明'))
    return result

def write_questions(out,available):
    with (out/'questions30.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f);w.writerow(['序号','问题','取证口径','状态','缺项'])
        for q in questions(available):w.writerow([q['id'],q['title'],q['evidence'],q['status'],','.join(q['missing'])])

def audit_row(d,m):
    from world_study import scale_row
    result=scale_row(d,m);p=load(d,'pressure-summary');a=load(d,'audit-summary');f=load(d,'focus-summary')
    require(p['frames']==a['frames']==f['audit'] and p['pid']==m['pid'],'counter source')
    result['stages']={};result['witnesses']=p['witnesses'];result['stationary']=f['stationary']
    result['maps']=p['waves'];result['overhead']=f['instrumentationMs'];result['timers']=f['timers']
    for bank,name in [('display','WorldShading'),('grid','WorldLighting')]:
        if not p.get(bank):continue
        counts=a['passes'][name];q=p[bank];n=p['frames'];w=f['work'][bank]
        metrics={key:counts[key]/n for key in ('eval','searches','visitedSlots','shadowRequests','local.dark','partialSecondary','secondaryCenters','secondaryGroupHits','secondaryReads','secondCandidates','read','sharedRead','recompute')}
        metrics.update(nodes=sum(r['nodes'] for r in q['routes'].values())/n,collectorSteps=sum(r['collectorSteps'] for r in q['routes'].values())/n,
                       logicalBytes=w['logicalLoadBytes' if bank=='display' else 'logicalStoreBytes']/n)
        cost=result['world'+name[5:]]['mean'];metrics['stageMs']=cost;metrics['stageNsPerEval']=ratio(cost*1e6,metrics['eval'])
        waves={};width=next(iter(p['waves'].values()))['width']
        for site in ('evalWaves','queryWaves','shadowWaves'):
            if site=='evalWaves' and bank=='grid':continue  # PressureWave(16) is display only
            hist=q[site];slots=sum(hist.values());active=sum(int(k)*num for k,num in hist.items())
            waves[site]=dict(issuedPerFrame=slots/n,activePerFrame=active/n,activeFraction=ratio(active,slots*width),thinFraction=ratio(sum(v for k,v in hist.items() if int(k)<=4),slots))
        result['stages'][bank]=dict(mean=metrics,waves=waves,workBands=q['workBands'],routes=q['routes'],
                firstAccepted=q['shadowFirstAccepted'],evidence={k:v for k,v in w.items() if k.startswith(('route.','proxyError','fail.','cohort.','wave.','retained','childBounds','emptyRoot'))})
    return result

def diff(old,new):
    result={}
    for stage,item in new['stages'].items():
        former=old['stages'][stage];delta={}
        for k,v in item['mean'].items():
            before=former['mean'][k];delta[k]=None if before is None or v is None else v-before
        result[stage]=delta
    saved=-result['display']['eval'];extra=result.get('grid',{}).get('eval',0)
    result['amortization']=dict(displayEvaluationsAvoided=saved,addedGridEvaluations=extra,
        avoidedPerNewGridEval=ratio(saved,extra) if extra>0 else None,
        addedLogicalBytesPerAvoided=ratio(sum(x['logicalBytes'] for x in result.values()),saved) if saved>0 else None)
    return result

def trial_delta(a,b):
    out={}
    for k in ('frameMs','shading','lighting'):
        if a[k] is None and b[k] is None:continue
        require(a[k] and b[k] and a[k]['n']==a['frames'] and b[k]['n']==b['frames'],'missing trial pass')
        out[k]={j:a[k][j]-b[k][j] for j in ('mean','p50','p95','p99')}
    return out

def visual_evidence(folder,token):
    """Consume aligned, original-size display frames and an explicit playback review.

    Never compare an arbitrary same-screen pixel between two camera poses. Compare
    the signed candidate-reference residual along the supplied world-point track.
    A disocclusion/owner change breaks the track, not a zero temporal error.
    """
    import numpy as np
    from PIL import Image
    manifest=load(folder,'playback');require(manifest['build']==token and manifest['scale']==3,'visual identity')
    require(manifest['case']=='baseline' and manifest['reviewer'].strip() and manifest['normalSpeed'] is True,'missing review')
    out={};seen=set()
    for clip in manifest['clips']:
        label=clip['kind'];require(label not in out and label in ('forward','backward','uncover','lightChange'),'motion label')
        track={};deltas=[];center=[];temporal=[];peak=[];seq=None;phase=None
        for frame in clip['frames']:
            n=frame['sequence'];p=frame['phaseMs'];pair=[]
            require((seq is None or (n==seq+1 and p>phase)) and frame['pose'] and len(frame['pose'])==5,'visual gap or pose')
            seq=n;phase=p
            for name in ('reference','candidate'):
                obj=frame[name];file=(folder/obj['path']).resolve()
                require(file.is_relative_to(folder.resolve()) and file not in seen and file.is_file(),'missing or duplicate frame')
                seen.add(file);require(hashlib.sha256(file.read_bytes()).hexdigest()==obj['sha256'],'frame digest')
                require(all(obj[k]==frame[k] for k in ('pose','phaseMs','sceneRevision','sequence')),'unmatched scene or motion')
                with Image.open(file) as image:
                    require(image.size==tuple(manifest['view']) and image.mode in ('RGB','RGBA'),'original RGB extent')
                    pair.append(np.asarray(image,dtype=np.int16)[:,:,:3])
            delta=pair[1]-pair[0];err=np.max(np.abs(delta),axis=2);h,w=err.shape
            deltas.append(float(err.mean()));peak.append(int(err.max()));center.append(int(err[max(0,h//2-16):h//2+16,max(0,w//2-16):w//2+16].max()))
            current={}
            for pt in frame['tracks']:
                x,y=pt['pixel'];key=(pt['surface'],tuple(pt['position']))
                require(key not in current and 0<=x<w and 0<=y<h and len(key[1])==3,'invalid world point')
                if not pt['sameVisibleOwner']:continue
                current[key]=delta[y,x]
                if key in track:temporal.append(int(np.max(np.abs(current[key]-track[key]))))
            track=current
        require(len(deltas)>=3 and temporal and clip['review'].strip(),'insufficient tracked playback')
        out[label]=dict(frames=len(deltas),screenMean=summarize(deltas),crosshairMax=summarize(center),peak=max(peak),
                        worldPointResidualChange=summarize(temporal),review=clip['review'])
    require(len(out)==4,'incomplete motion coverage');return out

def compare(out,dirs,root,scale,visual=None):
    from world_study import paired_points,pipeline_metrics
    def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
    receipt=load(root,'ledger-build');token=sha(root/'ledger-build.json');require(receipt['staticReport']==sha(root/'dxil.json'),'changed DXIL report')
    available={'IR'};data={};trials=defaultdict(list);targets={};base=None;hw={};provenance={}
    visual_data=None
    if visual:
        require(scale==3,'motion evidence requires the coarse case');visual_data=visual_evidence(visual,token);available.add('VISUAL')
    historical=None
    require(len(set(d.resolve() for d in dirs))==len(dirs),'duplicate input')
    for d in dirs:
        m=load(d,'meta');key=identity(m);runtime=key.pop('runtime_files');require(m['scale'] in (1,3),'scale')
        if base is None:base=key
        require(key==base,'scene/settings/cache mismatch')
        power=list(rows(d.parent/(d.name+'.power.csv')))
        start,end=[int(re.search(r'ms=(\d+)',m[k])[1])/1000 for k in ('start','end')]
        require(power and float(power[0]['unix'])<=start<end<=float(power[-1]['unix']) and all(r['AC']=='1' for r in power) and
                all(0<float(y['unix'])-float(x['unix'])<=12 for x,y in zip(power,power[1:])),'AC coverage')
        require(d.name not in provenance,'duplicate run name');provenance[d.name]=dict(pid=m['pid'],exit=m['gameExit'],vm=m['vm'])
        old=not m.get('ledgerVersion') or m.get('ledgerHardware')=='old';case=m.get('ledgerCase','control');expected=receipt['expected'].copy()
        if m.get('ledgerVersion'):require(m['ledgerVersion']==1 and m['ledgerBuild']==token,'receipt mismatch')
        if old:
            if historical is None:historical=load(Path(__file__).resolve().parents[1]/'build/v5/x3detailAuditFocusAC71','meta')['runtime_files']
            expected=historical
        else:
            if case!='control':
                require(case in receipt['trials'] and m.get('costTrial')=='A','invalid experimental runtime')
                for name,h in receipt['trials'][case].items():expected['bin/AdapterShaders/app/ProcessingPasses/'+name]=h
        require(runtime==expected,'unexpected binary variation')
        if m.get('hardwareRun'):
            require(m['scale']==scale and m['hardwareExportChecked'] and m['hardwareRun']=='Graphics','unattributed trace')
            marks=load(d,'shader-markers');require(marks['pid']==m['pid'],'hardware PID')
            metrics=pipeline_metrics(d,marks,True);label='OLD' if old else m.get('ledgerHardware','');require(label not in hw,'duplicate hardware')
            require(marks.get('mode',0)=={'O':15,'J':10}.get(label,0),'wrong hardware pipeline');hw[label]=metrics
            continue
        if m.get('costTrial'):
            require(not old and m['scale']==scale and m['trialComplete'] and not m['wall_fps_valid'],'wrong trial')
            t=load(d,'trial');require(t['mode']==m['costTrial'] and t['diagnosticOnly'],'bad cost trial')
            trials[case if case!='control' else t['mode']].append((d.name,m['vm'],t));continue
        require(m['wall_fps_valid'] and m['pressureComplete'] and (old or m['ledgerComplete']),'unverified focus')
        if m['auditSolo']:
            require(not old and m['scale']==scale and 'solo' not in targets,'bad solo');targets['solo']=d;continue
        tag=('old' if old else 'new')+str(m['scale']);require(tag not in targets,'duplicate focus');targets[tag]=d
        data[tag]=audit_row(d,m);data[tag]['vm']=m['vm']
        if not old:
            data[tag]['ledger']=load(d,'ledger-summary');require(data[tag]['ledger']['pid']==m['pid'],'ledger process mismatch')
    delta={};experiments=[]
    for n in (1,3):
        left,right='old'+str(n),'new'+str(n)
        if right in data and n==1:available.add('NATIVE')
        if right in data and n==scale==3:available.add('F')
        if left in data and right in data:
            require(data[left]['vm']==data[right]['vm'],'different VM options');delta[n]=diff(data[left],data[right])
            if n==scale:available.add('OLD')
    for name,items in trials.items():
        if name in ('A','N','O','W'):continue
        ref={'J':'O','C':'N','V':'W'}.get(name,'A');controls=trials[ref] if ref in trials else []
        require(len(controls)==len(items),'missing paired control '+name)
        for (d0,vm,a),(d1,vm2,b) in zip(controls,items):
            require(vm==vm2,'trial VM mismatch')
            if name in ('P','unsplit','rewalk','Z'):require(all(t['eligible']==t['frames'] for t in (a,b)),'ineligible Wave mode')
            experiments.append(dict(case=name,control=d0,trial=d1,delta=trial_delta(a,b),replayFallback=b.get('replayFallback')));available.add(name)
    if 'scan_only' in trials and 'no_search' in trials:
        for (d0,vm,a),(d1,vm2,b) in zip(trials['scan_only'],trials['no_search']):
            require(vm==vm2,'search VM mismatch');experiments.append(dict(case='searchCost',control=d0,trial=d1,delta=trial_delta(a,b)))
    paired=None
    if 'solo' in targets and 'F' in available:
        paired=paired_points(targets['new'+str(scale)],targets['solo'])
        if paired['results'].get('display',{}).get('pairs'):available.add('SOLO')
    for label,metrics in hw.items():
        if label in ('J','O'):continue
        for group,keys in dict(REG='registersPerThread',SPILL='spillBytes localLoadBytes localStoreBytes',OCC='occupancyPct residentWarps',
                LIMIT='registerLimitedWarps registerAllocationUnit smRegisters warpCapacity',ICACHE='nativeCodeBytes instructionCacheMissPct',
                HW='instructionsExecuted activeThreadsPerWarp memoryStallPct rtStallPct issueStallPct').items():
            stages=['WorldShading']+(['WorldLighting'] if scale!=1 else [])
            if all(any(set(keys.split())<=set(vals) and name.startswith(k+'.') and (not label or name in hw.get('',{})) for name,vals in metrics.items()) for k in stages):available.add(label+group)
    if 'J' in hw and 'O' in hw and any(k.startswith('WorldShading.') and k in hw['O'] and all('registersPerThread' in hw[t][k] for t in ('O','J')) for k in hw['J']):available.add('SUBHW')
    out.mkdir(parents=True,exist_ok=True);write_questions(out,available)
    write(out/'ledger30.json',dict(scope='New minus old for work. Control minus experiment for ms. No additive savings or visual verdict.',
          runs=provenance,focus=data,beforeAfter=delta,trials=experiments,hardware=hw,visual=visual_data,pairedPoints=paired,staticReport=str(root/'dxil.json'),questions=questions(available)))

def decode_batch(d):
    """Separate accounting PSOs. Never join their timing to a retail run."""
    header=re.compile(r'WORLD_BATCH seq=(\d+) pixels=(\d+) cells=(\d+) tile=(\d+) flags=(\d+) words=([0-9,]+)$')
    names='primary secondary primaryDone secondaryDone published direct miss complex missDone complexDone eval evalSlots finite finiteSlots proven generation'.split()
    frames=[];previous=None;costs={}
    if (d/'native.csv').is_file():
        for r in rows(d/'native.csv'):
            if r['status']!='complete' or r['name'] not in ('WorldLighting','WorldShading'):continue
            seq=int(r['sequence']);stages=costs.setdefault(seq,{})
            require(r['name'] not in stages,'duplicate batch stage')
            stages[r['name']]=r
    with (d/'game.log').open('r',encoding='utf8',errors='replace') as src:
        for line in src:
            if 'WORLD_BATCH seq=' not in line:continue
            m=header.search(line.rstrip());require(m is not None,'incomplete batch row')
            seq,pixels,cells,tile,flags=map(int,m.groups()[:5]);v=list(map(int,m[6].split(',')))
            require(len(v)==16 and v[15]==(seq&0xffffffff) and all(i<2**32 for i in v),'bad counter generation')
            require(previous is None or seq>previous,'duplicate or stale batch');previous=seq
            require(0<=cells<=pixels and pixels>0 and tile in (0,16,32),'bad dimensions')
            require(v[0]==v[2]<=cells and v[4]<=v[1]==v[3]<=cells,'producer tickets not conserved')
            require(v[6:8]==v[8:10],'consumer tickets not conserved')
            require(sum(v[5:8])==(pixels if tile or not cells else 0),'display coverage mismatch')
            require(v[10]<=v[11] and v[14]<=v[12]<=v[13],'invalid wave counts')
            frames.append(dict(seq=seq,pixels=pixels,cells=cells,tile=tile,flags=flags,**dict(zip(names,v)),
                evalActive=ratio(v[10],v[11]),finiteActive=ratio(v[12],v[13]),instrumentedStages=costs.get(seq,{})))
    require(frames,'no retired schedule counters')
    write(d/'batch-summary.json',dict(frames=frames,scope='Retired samples only; no inference about the readback tail. B measures grid only. Active slots are not SM occupancy.'))

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('action',choices=['decode','compare','plan','batch']);p.add_argument('directory',type=Path)
    p.add_argument('runs',type=Path,nargs='*');p.add_argument('--scale',type=int,choices=[1,3],default=3)
    p.add_argument('--package',type=Path,default=Path(__file__).resolve().parents[2]/'APIs/RTRendererAPI/build/v5-ledger30')
    p.add_argument('--visual',type=Path)
    args=p.parse_args()
    if args.action=='decode':decode(args.directory)
    elif args.action=='batch':decode_batch(args.directory)
    elif args.action=='plan':args.directory.mkdir(parents=True,exist_ok=True);write_questions(args.directory,set())
    else:compare(args.directory,args.runs,args.package,args.scale,args.visual)
