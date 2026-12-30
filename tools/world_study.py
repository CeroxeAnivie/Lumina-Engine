"""Offline evidence ledger. Reads completed runs only. No rendering, capture or profiling."""
import argparse
from collections import Counter, defaultdict
import csv
import hashlib
import json
import math
from pathlib import Path
import re
from world_diagnostics import require, rows, summarize, write, timings
from world_pressure import load

# The first token is the minimum evidence set, not an assertion that a proxy
# proves the counterfactual. Missing cases remain visible even on partial runs.
QUESTIONS='''
F|有重算像素的 Wave 占比|waves.before/after.fractionBusy
F|只有 1～4 个像素重算的 Wave|waves.thin1to4 与 evalWaves（像素和调用分开）
F HW|窄 Wave 时间分布|evalThinTickFraction 是审计代理；不可相加成派发耗时
F K|重排聚集效果|同帧原始与目标分组，A/K 单独测时
F R|紧凑执行能少发多少组|idealPackedWaves 是下界；R 还包含分层和光学工作
R|分类、搬运、同步和回退净成本|queue 与完整帧差；子阶段不重复加总
U|仅移除高清通量消费|A/U，保留生产
F|无通量路径是否仍耗时|sampledFlux.skip 与 verify、owner
HW U|通量附近等待类型|硬件停顿及 A/U，不从内部时钟猜测
V|把同一归属检查提前|W/V；同时核对 A/W，不当作强制指令顺序
F|分层及材质差异|sampledFluxByMaterial 与 sampledFlux 按材质和重算分组
REG|每线程寄存器|registersPerThread
SPILL|溢出与本地访存|spillBytes、localBytes
OCC|实际驻留|residentWarps、occupancyPct
J|同一不透明子集的轻量版本|O/J；不是单独寄存器因果证据
ICACHE J|指令缓存压力|instructionCacheMissPct 与 O/J
B J R|轻路径收益上限|A/B、O/J、A/R 分开列
F SOLO P|固定接收点独立遍历对比|pairedPoints 和 A/P
F SOLO|额外访问候选|pairedPoints.extraSlots 与 unsupportedBroadcasts
F|候选失败重复工作|routes.fallback.collectorSteps 与 nodes
F SOLO|排序与阴影变化|pairedPoints.orderChanged、segments；不证明剪枝因果
F|少量热点的工作占比|workBands、hotRegions
F|区域查找后还需遍历的原因|routes 分解 roots/tasks/nodes
F C|候选列表成本上界|N/C 同帧回放；不是预构建净收益
F|跨帧灯光关系稳定性|stationary 只描述相同见证，不授权静态复用
F|区域重复关系|crossOwnerVisits/Union、neighborhood-summary
C P Z Y|消除遍历的成本空间|N/C、A/P、A/Z、A/Y；不可相加
F|重复遮挡者|frequentBlockers、repeatedEvents
F|整片区域全暗候选|observedDarkGroups 只代表有限见证
F|实心几何证据|shadowFirstAccepted 状态 1 和 accepted 记录，不能证明闭合体积
F|动态与复杂遮挡|光源动态位、遮挡状态和受光层分别统计
F D|提前证明遮挡的成本上限|A/D 仅给移除可见性的上界，未实现证明器不能报告净收益
F|光照包重复访问|packets 与同一 Wave 唯一地址
DRAM|实际缓存穿透|l2HitPct、dramReadBytes；设备总量不能代替着色器归属
F|哪些字段可以省读|包头/载荷/额外包和信号有效位；不推算物理字节
F X|邻域验证的必要成本|A/X 及邻域拒绝原因
F X|生产端预先提供支持的空间|A/X 是去插值对照，不是可发布结果
HW F|材质、树与包访问等待|源位置关联和读取计数，缺硬件不排名
SCALE|四档正式帧|scaleTable.frameMs
SCALE|随格数缩放的工作|scaleTable.work、gridCells
SCALE|固定高清成本|scaleTable 与各档 WorldShading
SCALE|随降档增加的工作|重算、读包和邻域验证
SCALE S B|成本下限|S 保留材质输出，B 略去重算；两者都是反事实
SCALE S I|更低成本下的帧率空间|I 是最小输出实验，不是未来 FPS 预测
'''.strip().splitlines()
assert len(QUESTIONS)==44


def ledger(available):
    result=[]
    for i,item in enumerate(QUESTIONS,1):
        deps,question,measure=item.split('|');missing=sorted(set(deps.split())-set(available))
        result.append(dict(id=i,question=question,measure=measure,missing=missing,
                           status='缺证据' if missing else '已取得对照或观测，按口径解释'))
    return result


def identity(m):
    require(m['timeFrozen'] and m['reviewComplete'] and m['vtuneExit']==0 and m['native']==m['runtime_files']['bin/rtrenderer_rtxpt.dll'],'unverified target')
    require(m['scale'] in (1,2,3,4) and f"scale={m['scale']} fg=false" in m['ready'] and 'invalid=0 moved=0' in m['end'],'invalid run')
    require(f"sections={m['expectedSections']}:{m['expectedSections']}" in m['end'],'section drift')
    cfg=sorted(line for line in m['renderSettings'].splitlines() if line and not line.startswith(('#','shadowScale=')))
    return dict(settings=cfg,ready=re.sub('scale=[1-4] ','',m['ready']),**{k:m[k] for k in
        ('pose','rotation','expectedSections','options','overworldTicks','jar','runtime_files','cacheHash')})


def hardware(d):
    m=load(d,'meta');identity(m);rev,stats=timings(d,m)
    require(m['diagnosticOnly'] and not m['wall_fps_valid'],'hardware data must be isolated')
    require(int(re.search(r'ms=(\d+)',m['start'])[1])<=m['hardwareStartMs']<int(re.search(r'ms=(\d+)',m['end'])[1]),'outside capture')
    if m['hardwareRun']=='Systems':
        require(load(d,'hardware-health')['valid'],'invalid device window');return
    files=[p for p in (d/'ngfx').rglob('*') if p.is_file() and p.stat().st_size]
    require(files,'no hardware trace export')
    # A tool launching successfully is not evidence that it followed this PID.
    target=m.get('ledgerHardware','');mode={'O':15,'J':10,'old':0,'':0}[target]
    by_stage=defaultdict(set)
    for p in files:
        if p.suffix.lower() not in ('.csv','.json','.txt','.tsv'):continue
        with p.open(encoding='utf8',errors='replace') as stream:
            for line in stream:
                for stage,s,r,variant,trial in re.findall(r'RTR/(WorldShading|WorldLighting)/(\d+)/(\d+)/([01])/(\d+)\b',line):
                    if int(trial)==mode and rev.get(int(s))==int(r):by_stage[stage].add((int(s),int(r),int(variant)))
    markers=by_stage['WorldShading']
    write(d/'shader-markers.json',dict(pid=m['pid'],mode=mode,matched=sorted(markers),byStage={k:sorted(v) for k,v in by_stage.items()},files=[str(p.relative_to(d)) for p in files],
        note='No matching export marker = no attributable hardware metrics. Raw tool reports require independent validation.'))
    require(markers,'no in-window WorldShading marker; inspect trace separately')


def pipeline_metrics(d,markers,per_stage=False):
    # Optional normalized hardware CSV. Require a reference to the original
    # profiler export for each measurement; a blank is never treated as zero.
    path=d/'shader-metrics.csv'
    if not path.exists():return {}
    allowed={'registersPerThread','spillBytes','localBytes','residentWarps','occupancyPct','instructionCacheMissPct',
             'dramReadBytes','l2HitPct','memoryStallPct','rtStallPct','barrierStallPct','issueStallPct'}
    allowed.update(['instructionsExecuted','nativeCodeBytes','activeThreadsPerWarp','localLoadBytes','localStoreBytes',
                    'registerLimitedWarps','warpCapacity','registerAllocationUnit','smRegisters','eligibleWarps','issueActivePct','l1HitPct'])
    known={stage:{tuple(k) for k in matches} for stage,matches in markers.get('byStage',{'WorldShading':markers['matched']}).items()}
    seen=set();values=defaultdict(list);files={}
    for r in rows(path):
        tag=tuple(int(r[k]) for k in ('sequence','revision','variant'));key=r['metric']
        stage=r['stage'];require(stage in ('WorldShading','WorldLighting') and tag in known.get(stage,set()) and int(r['pid'])==markers['pid'] and key in allowed,'uncorrelated hardware metric')
        require((stage,tag,key) not in seen,'duplicate hardware metric');seen.add((stage,tag,key))
        raw=(d/'ngfx'/r['export']).resolve();require(raw.is_relative_to((d/'ngfx').resolve()) and raw.is_file(),'missing original hardware export')
        if raw not in files:
            with raw.open('rb') as f:files[raw]=hashlib.file_digest(f,'sha256').hexdigest()
        require(files[raw]==r['sha256'] and r['sourceField'].strip(),'hardware provenance')
        value=float(r['value']);require(math.isfinite(value) and value>=0 and (not key.endswith('Pct') or value<=100),'invalid hardware measurement')
        if per_stage:values[(stage,tag[2],key)].append(value)
        elif stage=='WorldShading':values[key].append(value)
    if per_stage:
        result={}
        for (stage,variant,key),series in values.items():result.setdefault(f'{stage}.{variant}',{})[key]=summarize(series)
        return result
    return {k:summarize(v) for k,v in values.items()}


def paired_points(a,b):
    def points(d):
        result=defaultdict(list)
        with (d/'pressure-points.jsonl').open(encoding='utf8') as f:
            for line in f:
                x=json.loads(line)
                k=json.dumps([x['bank'],x['pixel'],x['surface'],x['region'],x['route']])
                result[k].append(x)
        return result
    left,right=points(a),points(b);out=defaultdict(Counter)
    for k in left.keys()&right.keys():
        for x,y in zip(sorted(left[k],key=lambda p:p['seq']),sorted(right[k],key=lambda p:p['seq'])):
            c=out['grid' if x['bank'] else 'display'];c['pairs']+=1
            c['packetNodes']+=x['nodes'];c['soloNodes']+=y['nodes'];c['packetSegments']+=x['segments'];c['soloSegments']+=y['segments']
            c['extraSlots']+=sum((Counter(x['slots'])-Counter(y['slots'])).values());c['omittedSlots']+=sum((Counter(y['slots'])-Counter(x['slots'])).values())
            c['orderChanged']+=x['slots']!=y['slots'] and Counter(x['slots'])==Counter(y['slots'])
            c['differentRecordedRGB']+=x['rgb']!=y['rgb']
    return dict(results=out,scope='Complete single-context same pixel, surface bits, region and route; two separate runs, not identical hidden scene state.')


def delta(control,case):
    require(control['frames']>0 and case['frames']>0,'empty trial')
    return dict(control=control['mode'],mode=case['mode'],label=case['label'],
                frameDeltaMs=control['frameMs']['mean']-case['frameMs']['mean'],
                shadingDeltaMs=control['shading']['mean']-case['shading']['mean'],
                p95DeltaMs=control['frameMs']['p95']-case['frameMs']['p95'],
                trialFrameMs=case['frameMs'],trialShadingMs=case['shading'],queue=case.get('queue'),replayFallback=case.get('replayFallback'))


def scale_row(d,m):
    f=load(d,'focus-summary');a=load(d,'audit-summary');w=load(d,'window-cost')['stats'];n=f['audit'];g=f['grid'];v=f['view']
    require(g==[math.ceil(x/m['scale']) for x in v] and a['frames']==n and w['GPU.WorldShading']['n']==f['formal'],'extent or stage mismatch')
    h=a['passes']['WorldShading'];grid=a['passes'].get('WorldLighting');require(bool(grid)==(g!=v),'wrong grid dispatch')
    work={k:sum(x[k] for x in a['passes'].values())/n for k in ['eval','searches','visitedSlots','shadowRequests']}
    work.update(recompute=h['recompute']/n,sharedRead=h['sharedRead']/n,reads=h['read']/n,
                logicalLoadBytes=f['work']['display']['logicalLoadBytes']/n,packetHeaders=f['work']['display']['packetLoads']/n)
    return dict(frameMs=w['frameMs'],FPS=1000/w['frameMs']['mean'],gridCells=math.prod(g),work=work,
                worldShading=w['GPU.WorldShading'],worldLighting=w.get('GPU.WorldLighting'),grid=g,
                gridRelativeWork=work['eval']/math.prod(g),displayPixels=math.prod(v))


def study(dirs,output,scale=3):
    controls=defaultdict(list);available=set();base=None;scales={};solo=None;paired=None;devices=[];files={}
    require(len(set(p.resolve() for p in dirs))==len(dirs),'duplicate run')
    for d in dirs:
        m=load(d,'meta');identity_now=identity(m)
        if base is None:base=identity_now
        require(identity_now==base,'different scene, cache, settings or executable')
        power=list(rows(d.parent/(d.name+'.power.csv')))
        require(len(power)>1 and all(x['AC']=='1' for x in power) and all(0<float(b['unix'])-float(a['unix'])<=12 for a,b in zip(power,power[1:])),'power or suspension')
        files[d.name]=dict(pid=m['pid'],gameExit=m['gameExit'],scale=m['scale'])
        if m.get('costTrial'):
            require(m['scale']==scale and m['trialComplete'] and not m['wall_fps_valid'],'unmatched trial')
            t=load(d,'trial');require(t['mode']==m['costTrial'] and t['diagnosticOnly'],'mode mismatch');controls[t['mode']].append((d,t))
        elif m.get('hardwareRun'):
            require(m['scale']==scale and m.get('hardwareExportChecked'),'unchecked hardware')
            if m['hardwareRun']=='Graphics':
                markers=load(d,'shader-markers');require(markers['pid']==m['pid'],'trace target changed')
                metrics=pipeline_metrics(d,markers);devices.append(dict(markers=markers,normalized=metrics))
                for group,keys in {'REG':['registersPerThread'],'SPILL':['spillBytes','localBytes'],'OCC':['occupancyPct','residentWarps'],
                                   'ICACHE':['instructionCacheMissPct'],'DRAM':['dramReadBytes','l2HitPct'],
                                   'HW':['memoryStallPct','rtStallPct','barrierStallPct','issueStallPct']}.items():
                    if all(k in metrics for k in keys):available.add(group)
            else:devices.append(load(d,'hardware-health'))
        else:
            require(m['pressureComplete'] and m['focusVersion']==3 and m['wall_fps_valid'],'incomplete pressure window')
            if m['auditSolo']:
                require(m['scale']==scale and solo is None,'duplicate solo');solo=d
            else:
                require(m['scale'] not in scales,'duplicate scale');scales[m['scale']]=scale_row(d,m)
                if m['scale']==scale:paired=d;available.add('F')
    if len(scales)==4:available.add('SCALE')
    observations=None
    if paired and solo:
        observations=paired_points(paired,solo)
        if observations['results'].get('display',{}).get('pairs'):available.add('SOLO')
    trials=[]
    for mode,values in list(controls.items()):
        if mode in 'ANO':continue
        ref={'J':'O','C':'N','V':'W'}.get(mode,'A');refs=controls[ref]
        if not refs:continue
        require(len(refs)==len(values),'unpaired repeats '+mode)
        for (run,a),(test,b) in zip(refs,values):
            if mode in 'LPZ':require(a['frames']==a['eligible'] and b['frames']==b['eligible'],'wrong light group')
            trials.append(dict(baseline=run.name,experiment=test.name,**delta(a,b)));available.add(mode)
    # Never promote a device-wide or raw export to shader-specific proof.
    output.mkdir(parents=True,exist_ok=True)
    write(output/'study.json',dict(runs=files,scaleTable=scales,pairedPoints=observations,hardwareExports=devices,
          questions=ledger(available),trials=trials,unpaired=sorted(set(controls)-available-set('ANO')),
          scope='Control minus case. Deltas overlap and are not additive. Synthetic omissions are not playable FPS. HW requires source-correlated per-pipeline review.'))
    with (output/'questions.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f);w.writerow(['编号','研究问题','取证口径','状态','缺少的对照或硬件数据'])
        for q in ledger(available):w.writerow([q['id'],q['question'],q['measure'],q['status'],','.join(q['missing'])])
    print('Matched scales',sorted(scales),'paired comparisons',len(trials))


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('action',choices=['hardware','study']);p.add_argument('dirs',nargs='+',type=Path)
    p.add_argument('--out',type=Path);p.add_argument('--scale',type=int,default=3);args=p.parse_args()
    if args.action=='hardware':
        require(len(args.dirs)==1,'one hardware export at a time');hardware(args.dirs[0])
    else:
        require(args.out is not None,'provide a separate output directory');study(args.dirs,args.out,args.scale)
