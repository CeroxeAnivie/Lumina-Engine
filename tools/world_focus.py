"""Offline v5 evidence decoder. Never launches a game, profiler or graphics command."""
import csv
import json
import math
import re
import struct
import sys
from collections import Counter, defaultdict
from pathlib import Path

from world_diagnostics import rows, require, write, summarize, records, DETAIL_BYTES

HEADER = struct.Struct('<6Q')
BANK = struct.Struct('<1024Q')
MAGIC = 0x31444f4d53554346
REASONS = ('reserved center support interpolated partialLayer behindLayers fullResolution stale notOpaque '
           'instance geometry outsideSubset localMaterial primitive noPublishedSupport maskBridge '
           'maskLightDisagreement invalidProjection radius normal baselineX baselineY').split()
MATERIAL = 'transmission relief porosity solidMask pointEdge other'.split()
DISTANCE = 'lt8 8to16 16to32 32to72 72to92 ge92'.split()
BUCKET = 'zero lt0.0001 lt0.001 lt0.004 lt0.01 lt0.1 ge0.1 nonfinite'.split()


def ratio(a, b):
    return a / b if b else None


def labels(bank,version=2):
    names = {}
    def put(start, keys):
        for i, name in enumerate(keys, start):
            require(i not in names and i < 1024, f'counter overlap {i}')
            names[i] = name
    def bins(start, label, keys):
        put(start, [f'{label}.{k}' for k in keys])
    put(0, ['entered', 'schema', 'sequence', 'finished'])
    if bank:
        put(40, 'packetStores logicalStoreBytes empty currentOnly shareable'.split())
        put(46, ['invalidSpan'])
        for i in range(2):
            bins(64+32*i, f'packet{i}.component', range(17))
            bins(128+16*i, f'packet{i}.same_subset_share_mask', range(16))
        bins(160, 'mask.specular_partial_missing', range(8))
        bins(176, 'signal.direct_indirect_specular_share', range(16))
    else:
        bins(8, 'route', REASONS)
        put(40, ['packetLoads','logicalLoadBytes','extraPacketLoads'])
        for i, key in enumerate(DISTANCE): bins(64+32*i, 'distance.'+key, REASONS)
        for i, key in enumerate(MATERIAL): bins(256+32*i, 'material.'+key, REASONS)
        for i, key in enumerate(('heavy','cheap','notClassified')):
            bins(448+4*i, 'prediction.'+key, ['evaluate',*REASONS[1:4]])
        bins(460, 'flags.extra_subset_base_edge', range(16))
        bins(476, 'neighbor.disconnected_subset_owner_signal', range(16))
        bins(544, 'fail.support_projection_radius_normal_baseX_baseY', range(64))
        for i, k in enumerate(['normalGap','baselineGap','radiusExcess']): bins(608+8*i, 'lane.'+k, BUCKET)
        put(800,'fillActive fieldSamples colorCalls lab finish'.split())
        for i, k in enumerate(['near','incident','fillDelta','edgeDelta','emission','flux']): bins(816+8*i, 'lane.'+k, BUCKET)
        bins(864, 'sameOwner', REASONS)
        bins(896, 'bothValid.direct_indirect_specular', range(8))
        for i, k in enumerate(['direct','indirect','specular','composed']): bins(904+8*i, 'proxyError.'+k, BUCKET)
        bins(936, 'proxyErrorLT004', REASONS)
        put(968, ('lane.stepSameBrick lane.stepCrossBrick lane.closedBorder lane.empty lane.terminated lane.filter '
                  'lane.emitter lane.diffuse lane.nearUnavailable lane.nearFar lane.nearEligible lane.nearBorder '
                  'lane.nearOccupied lane.nearTraced').split())
        bins(982, 'lane.voxelSteps', range(10))
    for offset, key in [(512,'evaluate'),(517,'center'),(522,'support'),(527,'interpolate'),(640,'node'),(650,'source'),(665,'shadow'),(1000,'region')]:
        bins(offset, 'wave.'+key, ['waves','active','capacity','uniformID','singleLane'])
    bins(645,'lane.node.support_branch',range(4))
    bins(655,'lane.source.dynamic_needStatic',range(4))
    put(660,['lane.drop.'+k for k in 'linearBound range hemisphere coverageOnly finalBound'.split()])
    for start, name in [(672,'potential'),(688,'visible'),(784,'improving')]: bins(start,'lane.'+name, BUCKET)
    bins(680,'lane.shadow.win_coverage_filter',range(8))
    bins(696,'lane.shadow.visible_win_dynamic',range(8))
    for start,key,n in [(704,'nodes',32),(736,'sources',16),(752,'shadows',16)]:
        bins(start,'lane.perQuery.'+key,[*range(n-1),str(n-1)+'+'])
    put(768,'lane.nodes lane.sources lane.shadows lane.queries wave.nodeMaxTimesWidth wave.nodes'.split())
    bins(774,'lane.result.positive_improves_dynamic',range(8))
    put(792,['lane.pruned','lane.kept','lane.parentLoads'])
    bins(992,'lane.query.region_primary_receiver',range(8))
    if version>=2:
        if bank:
            put(47,'detailSlot detailEligible fluxPresent fluxLayeredCenter fluxCurrentOwner'.split())
        else:
            put(43,'payloadLoads fluxSkipped fluxVerify fluxOwner fluxCenters fluxOpticalFirst fluxOpaqueFirst fluxMismatch'.split())
        bins(1005,'cohort.rounds',range(1,5))
        bins(1009,'cohort.accepted',range(1,5))
        put(1013,'cohort.paired cohort.pairedAccepted cohort.acceptedRoots cohort.acceptedLeaves'.split())
        put(1017,'cohort.splitAccepted retainedBounce retainedDirect childBoundsRejected emptyRootReuses'.split())
    return names


def unpack_banks(stream, dimensions, revisions):
    seen=set()
    while raw:=stream.read(HEADER.size):
        require(len(raw)==HEADER.size,'short focus header')
        magic,seq,rev,w,h,size=HEADER.unpack(raw)
        require(magic==MAGIC and (w,h)==dimensions[0] and size==2*BANK.size,'wrong focus layout')
        require(seq not in seen, 'duplicate focus frame'); seen.add(seq)
        for bank in range(2):
            data=stream.read(BANK.size);require(len(data)==BANK.size,'short focus bank')
            if seq not in revisions or bank>=len(dimensions): continue
            require(revisions[seq]==rev,'native revision mismatch')
            v=BANK.unpack(data)
            require(v[0]==v[3]==math.prod(dimensions[bank]) and v[1]==0x464f4301 and v[2]==seq&0xffffffff,'sentinel or extent')
            yield seq,bank,v
    require(set(revisions)<=seen,'missing focus frames')


def check_bank(v,bank,legacy,version=1):
    require(v[0]==legacy['entered']==legacy['finished'],'legacy mismatch')
    require(sum(v[704:736])==sum(v[736:752])==sum(v[752:768])==v[771]==sum(v[992:1000]),'query bins')
    require(v[773]<=v[772] and v[770]==sum(v[672:680])==sum(v[688:696]),'tree or shadow counters')
    if version>=2:
        # A split wave contributes one accepted cohort, not two. The legacy
        # wave success counter now includes all waves with at least one commit.
        require(2*v[1017]+v[1014]<=v[1013] and v[1017]<=legacy['waveAccepted'],'split wave closure')
        require(v[1016]<=12*sum(v[1009:1013]),'overfull regional packet')
        require(all(v[k+4]<=v[k] for k in range(1005,1009)) and v[1014]<=v[1013] and
                sum(v[1005:1009])==legacy['waveAttempts']+v[1013]//2 and v[1013]%2==0 and
                sum(v[1009:1013])==legacy['waveAccepted']+v[1014]//2 and v[1014]%2==0 and
                v[1016]==legacy['waveLeaves'], 'regional cohort closure')
        if bank:
            require(v[48]<=v[47] and v[50]+v[51]<=v[49]<=v[0], 'grid flux or detail counts')
        else:
            require(v[43]<=v[40] and v[41] in (16*v[40]+48*v[43],16*v[40]+64*v[43]), 'packet byte accounting')
            require(sum(v[44:47])==legacy['opaqueFluxTests'] and v[48]+v[49]<=v[47] and not v[50], 'flux ownership mismatch')
    if bank:
        require(sum(v[42:45])==v[40] and v[40]>=v[0], 'grid packet closure')
        return
    total=legacy['read']
    require(sum(v[9:30])==total and sum(v[12:30])==legacy['recompute'] and v[9]==legacy['center'] and v[10]+v[11]==legacy['sharedRead'],'route closure')
    for r in range(1,len(REASONS)):
        require(sum(v[64+32*i+r] for i in range(6))==sum(v[256+32*i+r] for i in range(6))==v[8+r], 'material/distance closure')
    require(sum(v[448:460])==v[802]==total and v[803]+v[804]<=total,'compose or prediction mismatch')
    require(sum(v[928:936])==legacy['colorCompared'] and sum(v[936:958])==sum(v[928:932]),'proxy delta mismatch')
    require(sum(v[968:970])==sum(v[970:976])==sum(i*v[982+i] for i in range(10)),'voxel steps')
    require(v[978]==sum(v[979:982]) and v[981]*4==sum(v[982:992]),'near path closure')


def decode_focus(d, dims, seqs, version=1):
    legacy=defaultdict(dict); revisions={}
    for row in rows(d/'audit-counts.csv'):
        s=int(row['sequence']); bank=int(row['pass']=='WorldLighting');rev=int(row['revision'])
        require(revisions.setdefault(s,rev)==rev, 'pass revision mismatch')
        legacy[s,bank][row['key']]=int(row['count'])
    require(set(seqs)==set(revisions),'audit frame range')
    totals=[Counter() for _ in dims]; schema=[labels(i,version) for i in range(len(dims))]
    flux_centers={}
    with (d/'audit.csv.focus').open('rb') as stream,(d/'focus-counters.csv').open('w',newline='',encoding='utf8') as f:
        out=csv.writer(f);out.writerow(['sequence','revision','pass','key','count'])
        for s,b,v in unpack_banks(stream,dims,revisions):
            check_bank(v,b,legacy[s,b],version); require(all(not n or k in schema[b] for k,n in enumerate(v)),'unknown focus counter')
            if version>=2:
                n=v[49] if b else v[47]
                require(flux_centers.setdefault(s,n)==n,'resolved flux missing at display centers')
            for k,name in schema[b].items():
                if k in (1,2):continue
                out.writerow([s,revisions[s],('display','grid')[b],name,v[k]])
                totals[b][name]+=v[k]
    for v in totals:
        for key in ['node','shadow','region','source','evaluate']:
            p='wave.'+key+'.';v[p+'activeFraction']=ratio(v[p+'active'],v[p+'capacity']);v[p+'uniformFraction']=ratio(v[p+'uniformID'],v[p+'waves'])
        for k in ['nodes','sources','shadows']:v['lane.'+k+'PerQuery']=ratio(v['lane.'+k],v['lane.queries'])
        v['wave.nodeWorkBalance']=ratio(v['wave.nodes'],v['wave.nodeMaxTimesWidth'])
    return dict(zip(['display','grid'],totals))


def clock_summary(d, seqs, grid):
    by=defaultdict(dict)
    with (d/'clock.csv').open() as f:
        footer=[line for line in f if line.startswith('# complete=')]
    require(len(footer)==1 and re.fullmatch(r'# complete=\d+ skipped=0 pending=0 outputDropped=0\s*',footer[0]),'incomplete clocks')
    for r in rows(d/'clock.csv'):
        s=int(r['sequence']);k=r['stage']
        if s not in seqs:continue
        require(k not in by[s] and int(r['calls'])>0,'duplicate or empty stage')
        by[s][k]=(int(r['total_ticks']),int(r['calls']),r['parent'])
    require(set(by)==set(seqs) and len(by)>=2,'clock stride or count')
    for frame in by.values():
        for prefix in (['','Grid.'] if grid else ['']):
            require(frame[prefix+'WorldClockPair'][1]==frame[prefix+'WorldTotal'][1], 'timing coverage')
        require(frame['WorldRead'][1]==frame['WorldCompose'][1]==frame['WorldResponse'][1]==frame['WorldFill'][1], 'clock-only compose coverage')
        require(frame.get('WorldEvaluate',(0,0))[1]==frame.get('WorldReadRejected',(0,0))[1],'unmatched evaluation')
    stages={}
    for key in sorted(set().union(*(v.keys() for v in by.values()))):
        values=[v[key] for v in by.values() if key in v];ticks=sum(a for a,b,p in values);calls=sum(b for a,b,p in values)
        root=('Grid.' if key.startswith('Grid.') else '')+'WorldTotal'
        stages[key]=dict(parent=values[0][2],observedFrames=len(values),calls=calls,ticks=ticks,ticksPerCall=ratio(ticks,calls),
                         relativeToLaneTotal=ratio(ticks,sum(v[root][0] for v in by.values())),perObservedFrame=summarize([a for a,b,p in values]))
    return stages


def timeline(d,formal):
    published={};waits=[];per=defaultdict(dict);frame_seq={int(r['frame']):int(r['sequence']) for r in formal}
    seqs=set(frame_seq.values())
    for r in rows(d/'tails/timeline.csv'):
        key=r['stage'];s=int(r['sequence']);f=int(r['frame']);a,b=int(r['start_ns']),int(r['end_ns'])
        if key=='mc.fencePublished':published[r['units'],r['detail'].split()[0]]=(f,s,b)
        if f in frame_seq and key=='mc.fenceWait':
            owner=published.get((r['units'],r['detail'].split()[0]));ms=(b-a)/1e6
            waits.append([frame_seq[f],f,*(owner[:2] if owner else (None,None)),r['units'],r['detail'],ms,(a-owner[2])/1e6 if owner else None]);continue
        if s not in seqs or not key.startswith(('owner.','handoff.')):continue
        require(key not in per[s], f'duplicate {key} {s}')
        per[s][key]=(b-a)/1e6
        if key.startswith('handoff.'):
            require(frame_seq.get(f)==s and r['gl_status']=='complete','missing GL handoff interval')
            per[s]['gl.'+key]=(int(r['gl_end'])-int(r['gl_start']))/1e6
        if key=='handoff.ready':per[s]['lease']=r['detail']
        if key=='owner.worldInputs':
            require(0<int(r['queue_start_ns'])<=a,'invalid owner queue')
            per[s]['owner.queue']=(a-int(r['queue_start_ns']))/1e6
    require(set(per)==seqs and waits,'missing handoff or fence data')
    with (d/'focus-fences.csv').open('w',encoding='utf8',newline='') as f:
        out=csv.writer(f);out.writerow(['sequence','frame','publishedFrame','publishedSeq','index','sync','CPUms','ageMs']);out.writerows(waits)
    for s in seqs:
        require(all(k in per[s] for k in ('owner.submitWorld','owner.queue','owner.delivery','handoff.ready','handoff.compose','handoff.commit','handoff.completion')), 'missing owner or GL record')
    for r in rows(d/'native.csv'):
        s=int(r['sequence'])
        if s in seqs and r['name'] in ('WorldShading','WorldLighting','WorldVisibility'):
            require(r['status']=='complete','missing native interval');per[s]['gpu.'+r['name']]=float(r['duration_ms'])
    for r in formal:
        s=int(r['sequence']);per[s]['frameMs']=float(r['ms']); spans=[w for w in waits if w[0]==s]
        per[s]['cpu.fenceMs']=sum(w[6] for w in spans) if spans else None
        per[s]['longestWaitOwner']=max(spans,key=lambda w:w[6])[3] if spans else None
    keys=sorted(set().union(*(p.keys() for p in per.values())))
    with (d/'focus-handoff.csv').open('w',encoding='utf8',newline='') as f:
        out=csv.writer(f);out.writerow(['sequence',*keys]);out.writerows([s,*[per[s].get(k) for k in keys]] for s in sorted(seqs))
    return dict(unmatchedWaits=sum(w[2] is None for w in waits),waits=len(waits),
                stages={k:summarize([p[k] for p in per.values() if p.get(k) is not None]) for k in keys if k not in ('lease','longestWaitOwner')})


def startup(d):
    pending={};complete=[];phases=[]
    for line in (d/'game.log').read_bytes().decode('ascii','replace').splitlines():
        if match:=re.search(r'RTR_PSO ([BE]) (\d+) (\d+) (\d+) (\d+) (\d+) (\S+) (\S+)',line):
            kind,i,parent,tid,t,n,name,status=match.groups()
            if kind=='B':pending[i]=(parent,tid,int(t),int(n),name)
            elif i in pending:
                begin=pending.pop(i);require(begin[:2]==(parent,tid) and begin[-1]==name and int(t)>=begin[2],'PSO nesting')
                complete.append(dict(id=i,parent=parent,thread=tid,name=name,bytes=begin[3],beginNs=begin[2],elapsedMs=int(n)/1e6,status=status))
        if match:=re.search(r'WORLD_INIT us=(\d+) phase=(\S+) seq=(\d+) rev=(\d+)',line):
            t,phase,s,r=match.groups();phases.append(dict(us=int(t),phase=phase,sequence=int(s),revision=int(r)))
    require(complete and phases,'missing PSO or startup logs')
    return dict(events=complete,unclosed=pending,world=phases)


def stationary(d,view):
    # The v3 witness is per pixel, not per layer. Never call a truncated list,
    # a changed owner or an unrecorded traversal a reuse opportunity.
    revisions={int(r['sequence']):int(r['revision']) for r in rows(d/'audit-counts.csv')}
    seqs={s:(revisions[s],DETAIL_BYTES+(4*math.prod(view) if i%64==0 else 0))
          for i,s in enumerate(sorted(revisions)) if i%8==0}
    last={};stats=Counter();positions={}
    with (d/'audit.csv.tiles').open('rb') as stream:
        for s,rev,data in records(stream,seqs,view,3):
            for zone in [1,7,8,14]:
                for lane in range(64):
                    k=zone*64+lane;off=k*1024
                    x,y,seq,magic=struct.unpack_from('<4I',data,off)
                    if not magic:continue
                    require(magic==0x41554432 and seq==s&0xffffffff and positions.setdefault(k,(x,y))==(x,y),'stationary pixel moved')
                    nn,nl,nr,_=struct.unpack_from('<4I',data,off+176)
                    _,route,layers,_=struct.unpack_from('<4I',data,off+192)
                    integ,local,_,end=struct.unpack_from('<4I',data,2048*1024+k*256)
                    require(end==0x33444e45,'incomplete stationary record')
                    stats['samples']+=1
                    if layers!=1 or integ!=1 or local!=1 or route!=1 or nn>48 or nl>12 or nr>6:
                        stats['excluded']+=1;last.pop(k,None);continue
                    surface=data[off+16:off+176];nodes=data[off+256:off+256+4*nn]
                    sources=data[off+448:off+448+16*nl];slots=tuple(item[0] for item in struct.iter_unpack('<I12x',sources))
                    rays=data[off+640:off+640+64*nr];color=data[off+208:off+224]
                    if k in last:
                        t,r,prev,tree,ids,lights,paths,output=last[k]
                        require(t<s,'unordered stationary frames');stats['pairs']+=1
                        stats['changedRevision']+=r!=rev
                        if surface==prev:
                            stats['sameSampledSurface']+=1
                            stats['sameNodeOrder']+=tree==nodes;stats['sameSourceIDs']+=ids==slots
                            stats['sameSourceContributions']+=lights==sources;stats['sameRays']+=paths==rays
                            stats['sameColor']+=output==color
                            stats['allWitnessesEqual']+=tree==nodes and sources==lights and paths==rays and output==color
                    last[k]=(s,rev,surface,nodes,slots,sources,rays,color)
    require(positions,'no stationary witnesses')
    return dict(observations=stats,coordinates=len(positions),intervals=len(seqs),
                scope='Repeated single-context fallback pixels only; exact recorded bits, not proof of unchanged hidden casters or reusable lighting.')


def analyze(d):
    meta=json.loads((d/'meta.json').read_text('utf8'));require(meta['focusVersion'] in (1,2,3) and meta['reviewComplete'] and meta['vtuneExit']==0,'wrong run')
    seq=lambda key:int(re.search(r'seq=(\d+)',meta[key])[1])
    require(all('invalid=0 moved=0' in meta[k] for k in ('end','clockEnd','internalEnd')),'invalid pose or lost presentation')
    require(seq('end')<seq('clockStart')<seq('clockEnd')<seq('internalStart')<seq('internalEnd'),'overlapping windows')
    dims=lambda key:[tuple(map(int,x)) for x in re.findall(r'(\d+)x(\d+)',meta[key])]
    grid,view=dims('clockStart');require([grid,view]==dims('internalStart'),'extent changed')
    formal=list(rows(d/'tails/frames.csv'));require(len(formal)==int(re.search(r'n=(\d+)',meta['end'])[1]) and all(not r['missing'] for r in formal),'formal frame gaps')
    audit=range(seq('internalStart'),seq('internalEnd')+1,4);clock=range(seq('clockStart'),seq('clockEnd')+1,4)
    result=dict(pid=meta['pid'],grid=grid,view=view,formal=len(formal),clock=len(clock),audit=len(audit),
                semantics='Separate windows. Lane ticks overlap; counters are work, not wall time. Fixed sample lanes are not random pixels. Logical bytes are not DRAM traffic. No cross-clock subtraction.',
                hardwareCounters=None,causalSavingsMs=None)
    result['work']=decode_focus(d,[view,grid] if grid!=view else [view],audit,meta['focusVersion'])
    result['stationary']=stationary(d,view)
    result['timers']=clock_summary(d,clock,grid!=view)
    result['handoff']=timeline(d,formal)
    write(d/'focus-startup.json',startup(d))
    windows=defaultdict(list)
    for r in rows(d/'native.csv'):
        if r['name'] not in ('WorldLighting','WorldShading'):continue
        s=int(r['sequence']);name=None
        if seq('clockStart')<=s<=seq('clockEnd'):name='clock' if s in clock else 'clockControl'
        if seq('internalStart')<=s<=seq('internalEnd'):name='audit' if s in audit else 'auditControl'
        if name:
            require(r['status']=='complete','incomplete probe cost');windows[name+'.'+r['name']].append(float(r['duration_ms']))
    for name,seqs in [('clock',clock),('audit',audit)]:
        require(len(windows[name+'.WorldShading'])==len(seqs),'missing native probe')
    result['instrumentationMs']={k:summarize(v) for k,v in windows.items()}
    write(d/'focus-summary.json',result)
    print('Verified formal / clock / audit:',len(formal),len(clock),len(audit))


if __name__=='__main__':
    analyze(Path(sys.argv[1]))
