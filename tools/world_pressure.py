"""Offline pressure ABI, dense wave reconstruction and paired trials. Never launches a target."""
from collections import Counter, defaultdict
from pathlib import Path
import argparse
import csv
import json
import math
import re
import struct
from world_diagnostics import MODES, require, rows, summarize, write

HEADER=struct.Struct('<6Q')
BANK=struct.Struct('<1024Q')
MAGIC=0x3152535345525057
ROUTES=('walk','packet','fallback')
METRICS='queries roots tasks collectorSteps nodes sources shadows improving dark'.split()


def load(d,stem):
    return json.loads((d/(stem+'.json')).read_text('utf8'))


def streams(f,view,revisions):
    seen=set(); dense=set(sorted(revisions)[::64]);last=max(revisions)
    while raw:=f.read(48):
        require(len(raw)==48,'short pressure header')
        magic,seq,rev,w,h,n=HEADER.unpack(raw)
        require(magic==MAGIC and (w,h)==view and n in (16384,16384+4*w*h),'pressure ABI')
        body=f.read(n)
        if seq not in revisions and len(body)!=n:
            require(not f.read(1),'partial pressure record before end of stream')
            break
        require(len(body)==n,'short in-window pressure body')
        require(seq not in seen and (seq-min(revisions))%4==0,'pressure duplication or stride');seen.add(seq)
        if seq>last:continue
        require(revisions.get(seq)==rev and (seq in dense)==(n>16384),'pressure revision or dense schedule')
        yield seq,rev,BANK.unpack_from(body),BANK.unpack_from(body,8192),body[16384:]
    require(set(revisions)<=seen,'missing pressure frames')


def histogram(v,base):
    return {i:v[base+i] for i in range(1,65) if v[base+i]}


def check(v,seq,pixels,solo,old,focus,display):
    require(v[0]==0x505201 and v[1]==seq&0xffffffff and v[2] in (4,8,16,32,64) and v[3]==int(solo),'pressure sentinel or control mismatch')
    require(v[4]==pixels and v[5]==old['eval'] and v[10]==old['searches'],'dispatch totals')
    require(sum(v[496:560])==old['shadowRequests'] and sum(v[528:560])==old['local.dark'],'blocker count')
    for base,total in [(16,old['eval'] if display else 0),(156,v[10]),(224,old['shadowRequests'])]:
        h=histogram(v,base);require(sum(k*n for k,n in h.items())==total and max(h,default=0)<=v[2],'invalid lane distribution')
    for j in range(3):
        i=352+16*j
        require(v[i]==sum(v[400+16*j:416+16*j])==sum(v[448+16*j:464+16*j]),'regional histograms')
    for k,total in [(0,v[10]),(5,old['visitedSlots']),(6,old['shadowRequests']),(8,old['local.dark'])]:
        require(sum(v[352+k:400:16])==total,'regional attribution')
    require(v[370]==sum(v[560:564]) and not sum(v[562:564]),'broadcast a non-leaf or lost a task')
    require(not solo or not (v[368]+v[384]),'solo audit accepted a candidate packet')
    for base in range(624,1008,32):
        require(v[base]==sum(v[base+8:base+24]),'query cost bands')
    require(sum(v[624:1008:32])==v[10] and sum(v[627:1008:32])==old['shadowRequests'],'query cost coverage')
    if display:
        require(v[6]==focus['packetLoads'] and v[7]==focus['payloadLoads'],'packet traffic mismatch')
        require(v[6]==sum(v[290:295]) and v[7]==sum(v[295:298]) and v[295]==sum(v[304:312]),'packet sites')
        for i in range(3):
            require(sum(v[312+12*i:324+12*i])==sum(v[576+16*i:592+16*i]),'material flux mismatch')
        require(v[8]<=v[6] and v[9]<=v[7] and sum(v[576:592])<=old['read'],'packet peers or flux samples')


def dense_map(data,view,width):
    import numpy as np
    w,h=view;a=np.frombuffer(data,dtype='<u4').reshape(h,w)
    require(bool(np.all(a>>31)),'unwritten pressure map')
    def tiled(values):
        return np.pad(values,((0,-h%8),(0,-w%8))).reshape((h+7)//8,8,(w+7)//8,8).transpose(0,2,1,3).reshape(-1,64)
    valid=tiled(a)!=0;work=tiled((a>>12)&15);heavy=work>0
    ids=np.arange(valid.shape[0],dtype=np.int64)[:,None]*64
    result={'recomputedPixels':int(heavy.sum()),'multiIntegrationPixels':int((work>1).sum()),
            'idealPackedWaves':math.ceil(int(heavy.sum())/width),'width':width,
            'note':'One captured frame. Counts pixels with any integration, not layers. Before is the original physical group projected onto the same work, not a no-sort timing.'}
    for label,shift in [('before',0),('after',6)]:
        groups=ids+tiled((a>>shift)&63)
        size=np.bincount(groups[valid],minlength=valid.size);counts=np.bincount(groups[heavy],minlength=valid.size)
        require(max(size)<=width and np.all(counts<=size),'invalid physical wave assignment')
        used=counts[size>0];busy=int((used>0).sum());thin=int(((used>0)&(used<=4)).sum())
        result[label]=dict(nonempty=len(used),busy=busy,thin1to4=thin,thinFraction=thin/busy if busy else None,
                           fractionBusy=busy/len(used),inactiveSlots=busy*width-int(heavy.sum()),
                           histogram=np.bincount(used,minlength=width+1).tolist())
    for label,shift in [('headers',16),('payloads',21),('textureCalls',26)]:
        # Per-pixel counts saturate; the exact totals are in the side bank.
        x=(a>>shift)&31
        result[label]={'all':np.bincount(x.ravel(),minlength=32).tolist(),'recomputed':np.bincount(tiled(x)[heavy],minlength=32).tolist(),'lastBin':'31+'}
    return result


def section(v):
    routes={r:dict(zip(METRICS,v[352+i*16:361+i*16])) for i,r in enumerate(ROUTES)}
    for i,r in enumerate(ROUTES):
        routes[r].update(log2Nodes=v[400+16*i:416+16*i],log2Roots=v[448+16*i:464+16*i])
    bands={('0' if i==0 else '1024+' if i==11 else f'{1<<(i-1)}-{(1<<i)-1}'):
           dict(zip('queries nodes candidates shadows dark improving primary'.split(),v[k:k+7]),shadowCounts15plus=v[k+8:k+24])
           for i,k in enumerate(range(624,1008,32)) if v[k]}
    flux={}
    for i in range(16):
        if not v[576+i]:continue
        name=('layered.' if i&8 else 'plain.')+('recomputed.' if i&4 else 'reused.')+('skip','verify','owner','partial')[i&3]
        flux[name]=dict(samples=v[576+i],ticks=v[592+i],ticksPerSample=v[592+i]/v[576+i],positive=v[608+i])
    ticks=sum(v[89:153]);thin=sum(v[89:93]);hist=histogram(v,16)
    by_material={}
    for i in range(12):
        if v[312+i]:
            k=('opaque','masked','layered')[i//4]+'.'+('skip','verify','owner','partial')[i%4]
            by_material[k]=dict(samples=v[312+i],ticks=v[324+i],ticksPerSample=v[324+i]/v[312+i],positive=v[336+i])
    return dict(entered=v[4],integrations=v[5],queries=v[10],textureHelperCalls=v[11],
                evalWaves=hist,evalWaveTicks=histogram(v,88),queryWaves=histogram(v,156),shadowWaves=histogram(v,224),
                evalThinTickFraction=thin/ticks if ticks else None,
                packets=dict(headers=v[6],payloads=v[7],distinctHeadersPerWaveSum=v[8],distinctPayloadsPerWaveSum=v[9],
                             sites=dict(zip('primaryHeader secondaryHeader maskHeader neighborHeader diagonalHeader selectedValues maskValues neighborValues'.split(),v[290:298])),
                             selectedSignalMask=v[304:312]),sampledFluxByMaterial=by_material,
                routes=routes,workBands=bands,unsupportedBroadcasts=v[560],supportedBroadcasts=v[561],
                shadowFirstAccepted={k:v[496+i*16:512+i*16] for i,k in enumerate(('staticSourceOther','dynamicSourceOther','staticSourceDark','dynamicSourceDark'))},
                sampledFlux=flux)


def witnesses(d,view,grid):
    regions=defaultdict(Counter);cells=defaultdict(list);blockers=Counter();types=Counter();counts=Counter()
    dark=defaultdict(Counter);materials=defaultdict(Counter)
    path=d/'pressure-points.jsonl'
    with path.open('w',encoding='utf8') as out,(d/'neighborhoods.jsonl').open(encoding='utf8') as stream:
        for line in stream:
            x=json.loads(line);detail=x['detail'];s=x['seq'];px,py=x['pixel'];bank=x['bank']
            if bank==0 and x['layers']:
                traits=x['raw'][5][3]
                material='masked' if traits&34 else 'opaque' if traits&8 else 'other'
                label='layered' if x['layers']>1 else material+'.single'
                materials[label]['samples']+=1;materials[label]['fluxPixels']+=int(bool(x['raw'][15][2]))
                materials[label]['textureCalls']+=x['raw'][12][3];materials[label]['integrations']+=detail[0][0]
            if not x['singleContext'] or detail[0][1]!=1:continue
            start,n,_,flags=detail[2];counts['singleQuery']+=1
            if not flags&2:counts['noRegion']+=1;continue
            k=(bank,s,start,n);region=regions[k];region['queries']+=1
            region['nodes']+=x['nodeCount'];region['sources']+=x['sourceCount'];region['rays']+=x['segments']
            if not x['complete']:counts['truncated']+=1;continue
            counts['complete']+=1
            point=dict(seq=s,bank=bank,pixel=x['pixel'],surface=x['raw'][1:11],region=[start,n],route=x['route'],
                       slots=x['slots'],nodes=x['nodeCount'],segments=x['segments'],rgb=x['raw'][13],reason=detail[0][2])
            out.write(json.dumps(point,separators=(',',':'))+'\n')
            area=grid if bank else view
            cell=((2*px+1)*grid[0]//(2*area[0]),(2*py+1)*grid[1]//(2*area[1]))
            cells[bank,s,cell].append((tuple(x['owner']),set(x['slots'])))
            for slot,visibility in zip(x['slots'],x['visibilityRGB10']):
                if visibility is None:continue
                dark[bank,s,start,n,slot]['tested']+=1
                dark[bank,s,start,n,slot]['dark']+=int(not any(visibility))
            for ev in x['events']:
                if ev['kind']!=1:continue
                counts['localSegments']+=1;types[ev['status']]+=1
                if ev['status']:
                    blockers[bank,s,ev['source'],*ev['blocker']]+=1
    for group in cells.values():
        if len({i for i,j in group})<=1:continue
        sets=[j for i,j in group];counts['crossOwnerCells']+=1;counts['crossOwnerVisits']+=sum(map(len,sets))
        counts['crossOwnerUnion']+=len(set.union(*sets));counts['crossOwnerIntersection']+=len(set.intersection(*sets))
    top=sorted(regions.items(),key=lambda kv:-kv[1]['nodes'])[:30]
    observed=[(k,v['tested']) for k,v in dark.items() if v['tested']>=2 and v['tested']==v['dark']]
    return dict(samples=counts,materialSamples=materials,observedDarkGroups=len(observed),observedDarkTop=sorted(observed,key=lambda x:-x[1])[:30],
                blockerEvents=types,uniqueBlockerKeys=len(blockers),repeatedEvents=sum(blockers.values())-len(blockers),
                frequentBlockers=blockers.most_common(30),hotRegions=top,
                scope='Blocker keys include bank, frame, source and exact primitive. First recorded event, not proof of an opaque volume or future visibility. Truncated lists excluded from set comparisons.')


def decode(d):
    m=load(d,'meta');f=load(d,'focus-summary');view=tuple(f['view']);grid=tuple(f['grid']);nb=1+int(view!=grid)
    require(m['focusVersion']==3 and m['auditComplete'] and m['focusComplete'] and f['pid']==m['pid'],'incomplete focus run')
    old=defaultdict(dict);focus=defaultdict(dict);rev={};maps={};totals=[[0]*1024 for _ in range(nb)]
    if 'internalStart' in m and 'internalEnd' in m:
        first=int(__import__('re').search(r'seq=(\d+)',m['internalStart'])[1]);last=int(__import__('re').search(r'seq=(\d+)',m['internalEnd'])[1])
        expected=set(range(first,last+1,4))
    else:expected=None
    for r in rows(d/'audit-counts.csv'):
        s=int(r['sequence']);b=int(r['pass']=='WorldLighting');rv=int(r['revision'])
        if expected is not None and s not in expected:continue
        require(rev.setdefault(s,rv)==rv,'revision')
        old[s,b][r['key']]=int(r['count'])
    for r in rows(d/'focus-counters.csv'):
        s=int(r['sequence']);
        if expected is not None and s not in expected:continue
        require(rev[s]==int(r['revision']),'wrong focus revision');focus[s,int(r['pass']=='grid')][r['key']]=int(r['count'])
    require(len(rev)==f['audit']>1,'audit count')
    with (d/'audit.csv.pressure').open('rb') as raw,(d/'pressure-frames.jsonl').open('w',encoding='utf8') as out:
        for s,rv,x,y,dense in streams(raw,view,rev):
            if nb==1:require(not any(y),'full-resolution grid bank written')
            for b,v in enumerate((x,y)[:nb]):
                check(v,s,math.prod(grid if b else view),m['auditSolo'],old[s,b],focus[s,b],not b)
                out.write(json.dumps(dict(sequence=s,revision=rv,bank=b,**section(v)))+'\n')
                totals[b]=[a+c for a,c in zip(totals[b],v)]
            if dense:
                maps[s]=dense_map(dense,view,x[2]);require(maps[s]['recomputedPixels']<=x[5],'pixel work')
    result=dict(pid=m['pid'],frames=len(rev),solo=m['auditSolo'],waves=maps,display=section(totals[0]),grid=section(totals[1]) if nb==2 else None,
                witnesses=witnesses(d,view,grid),notes=['Totals across instrumented frames. Wave ticks overlap and include audit overhead; not dispatch durations.',
                'Root and task totals are per receiving lane; collector steps count actual workers. Band 0 is zero; last band saturates.',
                'Blocker bins 0=unknown/no accepted event, 1..5=traversal status, +8=moving caster. Other includes partial visibility.',
                'A repeated address is not a cache miss. No visibility result authorizes shared shadows.'])
    write(d/'pressure-summary.json',result)
    print('Pressure coverage:',len(rev),'frames;',len(maps),'paired wave maps')


if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('action',choices=['decode']);ap.add_argument('directory',type=Path)
    decode(ap.parse_args().directory)
