"""Offline world audit v2. Never starts a game, recorder or profiler.

`tiles DIR` decodes the audit, `trial DIR` validates a single isolated trial,
`compare DIR...` compares trial windows. C/N both record lists anew every
frame; J/O both omit complex receivers. Neither pair represents gameplay FPS.
"""
import argparse
from collections import Counter, defaultdict
from contextlib import closing
import csv
import json
import math
from pathlib import Path
import re
import sqlite3
import statistics
import struct

HEADER = struct.Struct('<6Q')
PATCH_BYTES = 2048 * 1024
MAGIC = 0x3252545241554449
MODES = dict(A='instrument-free trial control', B='omit display fallback',
             C='same-frame sparse list replay', D='omit sparse visibility',
             E='omit direct sun/moon visibility', F='omit diffuse bounce',
             G='omit directional flux', H='omit world receiver integration',
             I='visibility and minimal outputs', J='opaque-only executable',
             K='omit tile ordering', L='force generic inventory',
             N='same-frame list recording control', O='opaque subset control')


def require(ok, why):
    if not ok:
        raise ValueError(why)


def rows(path):
    with path.open(encoding='utf-8-sig') as f:
        yield from csv.DictReader(line for line in f if not line.startswith('#'))


def write(path, obj):
    path.write_text(json.dumps(obj, indent=2, ensure_ascii=False, allow_nan=False), 'utf8')


def summarize(xs):
    if not xs:
        return None
    values = sorted(xs)
    return dict(n=len(xs), mean=statistics.mean(xs), p50=statistics.median(xs),
                p95=values[math.ceil(.95*len(xs))-1], p99=values[math.ceil(.99*len(xs))-1])


def hardware(d, m):
    """Validate a separately supplied Nsight Systems export. No target injection.

    Device throughput is not a process metric. Never use it as evidence for a
    specific shader or invent register spills from register allocation ratios.
    """
    db = d/'hw.sqlite'
    if not db.is_file():
        return None
    result = {'scope':'device only', 'valid':False, 'processAttribution':None,
              'registersPerThread':None, 'spills':None, 'warpStalls':None}
    try:
        start, end = [int(re.search(r'ms=(\d+)',m[k])[1])*1000000 for k in ('start','end')]
        require(m.get('reviewComplete') and 'invalid=0 moved=0' in m['end'], 'game window incomplete')
        with closing(sqlite3.connect(db.resolve().as_uri()+'?mode=ro',uri=True)) as c:
            base = c.execute('select * from TARGET_INFO_SESSION_START_TIME').fetchone()[0]
            labels = {(r[0],r[3]):r[4] for r in c.execute('select * from TARGET_INFO_GPU_METRICS')}
            values = {}
            for kind,metric,n,lo,hi,avg,peak in c.execute('select typeId,metricId,count(value),min(timestamp),max(timestamp),avg(value),max(value) from GPU_METRICS group by typeId,metricId'):
                require((kind,metric) in labels and n>1 and start<=base+lo<base+hi<=end, 'hardware samples outside gameplay')
                name=labels[kind,metric]
                require(name not in values,'ambiguous multi-device recording')
                values[name]=dict(n=n,mean=avg,peak=peak,startNs=base+lo,endNs=base+hi)
            require(any(key.startswith('SM Throughput') and value['mean']>0 for key,value in values.items()),'no SM activity')
            require(any('Compute in Flight' in key and value['peak']>0 for key,value in values.items()),'no compute activity')
            # Compare against host frame intervals, not uncalibrated D3D timestamps.
            frames=sorted(rows(d/'tails/frames.csv'),key=lambda r:int(r['index']))
            first=int(frames[0]['start_ns'])
            lo=max(v['startNs'] for v in values.values());hi=min(v['endNs'] for v in values.values())
            overlap=[int(r['sequence']) for r in frames if start+int(r['start_ns'])-first>=lo+2000000 and start+int(r['end_ns'])-first<=hi-2000000]
            require(len(overlap)>=3,'no continuous frame overlap')
            result.update(valid=True,metrics=values,overlapFrames=len(overlap),approximateSequenceRange=[min(overlap),max(overlap)])
    except (ValueError,TypeError,IndexError,KeyError,sqlite3.Error,OSError) as err:
        result['error']=str(err)
    write(d/'hardware-health.json',result)
    return result


def timings(d, m):
    require(m['reviewComplete'] and m['vtuneExit'] == 0 and not m['paced'] and
            'invalid=0 moved=0' in m['end'] and 'fg=false' in m['ready'] and
            f"{m['pid']} RESUME" in m['vtuneStatus'], 'invalid window or target')
    frames = list(rows(d/'tails/frames.csv'))
    seq = {int(r['sequence']): int(r['frame']) for r in frames}
    require(len(seq) == len(frames) == int(re.search(r'n=(\d+)', m['end'])[1]), 'frame count')
    by_frame = {f: Counter() for f in seq.values()}
    revisions = {}
    for r in rows(d/'native.csv'):
        s = int(r['sequence'])
        if s in seq:
            require(r['status'] == 'complete', 'missing GPU timestamp')
            by_frame[seq[s]]['GPU.'+r['name']] += float(r['duration_ms'])
            if r['name'] == 'WorldShading':
                require(s not in revisions, 'duplicate shading')
                revisions[s] = int(r['revision'])
    require(set(revisions) == set(seq), 'missing world frame')
    for r in rows(d/'tails/timeline.csv'):
        f = int(r['frame'])
        if f not in by_frame:
            continue
        if r['start_ns'] and r['end_ns']:
            by_frame[f]['CPU.'+r['stage']] += (int(r['end_ns'])-int(r['start_ns']))/1e6
        if r['gl_status'] == 'complete':
            by_frame[f]['GL.'+r['stage']] += (int(r['gl_end'])-int(r['gl_start']))/1e6
        if r['units'] and int(r['units']) >= 0:
            by_frame[f]['units.'+r['stage']] += int(r['units'])
    for r in frames:
        by_frame[int(r['frame'])]['frameMs'] = float(r['ms'])
    keys = sorted(set().union(*(r.keys() for r in by_frame.values())))
    with (d/'aligned-cost.csv').open('w', encoding='utf-8-sig', newline='') as f:
        out = csv.writer(f)
        out.writerow(['sequence','revision','frame',*keys])
        for s, frame in sorted(seq.items()):
            out.writerow([s,revisions[s],frame,*[by_frame[frame].get(k) for k in keys]])
    stats = {k:summarize([r[k] for r in by_frame.values() if k in r]) for k in keys}
    write(d/'window-cost.json', dict(stats=stats, hardware=hardware(d,m), absoluteGPUTime=None,
                                    note='Durations only. Nested scopes overlap. Missing stages are not zeros.'))
    return revisions, stats


def trial(d, m):
    mode = m['costTrial']
    require(mode in MODES and m['diagnosticOnly'] and not m.get('internal'), 'trial configuration')
    rev, stats = timings(d,m)
    raw = (d/'game.log').read_bytes().decode('utf8','replace')
    meta = re.findall(r'WORLD_COST seq=(\d+) rev=(\d+) mode=(.) eligible=(\d) single=(\d) grid=(\d+x\d+) view=(\d+x\d+)',raw)
    actual = {int(s):(int(r),key,int(elig),int(single),grid,view) for s,r,key,elig,single,grid,view in meta}
    for s,r in rev.items():
        rr,key,elig,single,grid,view = actual[s]
        require((rr,key,single)==(r,mode,0 if mode=='L' else elig), f'trial selection {s}')
        require(view in m['ready'] and (grid==view)==(m['scale']==1), 'grid mismatch')
    if mode=='G':
        require('GPU.DirectionalOpticalFlux' not in stats, 'directional flux still present')
    fallback = None
    if mode in ('C','N'):
        checks = {int(s):(int(a),int(b)) for s,a,b in re.findall(r'WORLD_LIST_CHECK seq=(\d+) mismatch=(\d+) overflow=(\d+)',raw)}
        require(all(s in checks and not checks[s][0] for s in rev), 'unverified or divergent replay')
        require(stats['GPU.WorldRecordDisplayLists']['n']==len(rev),'missing replay prepass')
        fallback = sum(checks[s][1] for s in rev) if mode=='C' else None
    write(d/'trial.json',dict(mode=mode, label=MODES[mode], diagnosticOnly=True,
          replayFallback=fallback, eligible=sum(actual[s][2] for s in rev), frames=len(rev),
          frameMs=stats['frameMs'], shading=stats['GPU.WorldShading'], lighting=stats.get('GPU.WorldLighting')))


def compare(dirs):
    trials = defaultdict(list)
    for d in dirs:
        t=json.loads((d/'trial.json').read_text('utf8'))
        m=json.loads((d/'meta.json').read_text('utf8'))
        require(m.get('trialComplete') and m['diagnosticOnly'], 'incomplete trial')
        key=(m['ready'],m['scale'],m['jar'],m['native'],tuple(sorted(m['runtime_files'].items())),t['mode'])
        trials[key].append((d.name,t))
    out=[]
    for key,values in trials.items():
        mode=key[-1]
        if mode in 'ANO':
            continue
        control={'C':'N','J':'O'}.get(mode,'A')
        refs=trials.get((*key[:-1],control),[])
        require(len(refs)==len(values), 'unpaired '+mode+'/'+control)
        for (ref,a),(sample,b) in zip(refs,values):
            if mode=='L':
                require(a['eligible']==a['frames'] and b['eligible']==b['frames'], 'not single-group eligible')
            out.append(dict(control=ref,trial=sample,case=MODES[mode],scale=key[1],
                 frameDeltaMs=a['frameMs']['mean']-b['frameMs']['mean'],
                 shadingDeltaMs=a['shading']['p50']-b['shading']['p50'],
                 includesListRecording=mode=='C',subsetOnly=mode=='J',diagnosticOnly=True))
    require(out,'no pairs')
    write(dirs[0].parent/'isolated-deltas.json',out)


def records(stream, seqs, extent):
    seen=set()
    while True:
        h=stream.read(HEADER.size)
        if not h:
            break
        require(len(h)==HEADER.size,'short header')
        magic,s,r,w,h,size=HEADER.unpack(h)
        require(magic==MAGIC and (w,h)==extent and size in (PATCH_BYTES,PATCH_BYTES+4*w*h),'invalid sidecar header')
        data=stream.read(size)
        require(len(data)==size,'truncated sidecar')
        # The game still presents during JFR shutdown. Validate the extra blocks
        # but never merge them into the independently closed audit window.
        if s>max(seqs) and (s-min(seqs))%32==0:
            continue
        require(s in seqs and s not in seen and seqs[s]==(r,size),'unexpected sidecar entry')
        seen.add(s)
        yield s,r,data
    require(seen==set(seqs),'missing sidecar entries')


def route_image(d,s,data,view,np):
    from PIL import Image
    w,h=view
    code=np.frombuffer(data,dtype='<u4',offset=PATCH_BYTES).reshape(h,w)
    require(np.all(code>>31==1),'unwritten map pixel')
    route=code&7
    reason=(code>>3)&127
    require(np.max(route)<=4, 'unknown route')
    rgb=np.array([[18,20,28],[217,74,57],[42,125,217],[55,175,108],[138,216,106]],np.uint8)[route]
    for k,c in {61:[196,84,201],66:[244,183,46],68:[226,119,54],71:[167,55,41],73:[251,70,117]}.items():
        rgb[(route==1)&(reason==k)]=c
    Image.fromarray(rgb).save(d/f'routes-{s}.png')
    Image.fromarray(((code>>24)&1).astype('uint8')*255).save(d/f'flux-{s}.png')
    return np.bincount(route.ravel(),minlength=5).tolist()


def analyze_patch(a, bank, grid, view, s, out, totals, np):
    # Preserve exact IDs, pre-transform triangle corners, alpha witnesses, actual
    # node/slot order and nearest recorded accepted traversal event (not sorted t).
    n=0
    width,height=grid if bank else view
    for zone in range(16):
        patches=defaultdict(list)
        pixels={}
        for lane,r in enumerate(a[bank,zone]):
            if not r[0,3]:
                continue
            x,y,seq,magic=map(int,r[0]);f=r.view('<f4')
            require(magic==0x41554432 and seq==(s&0xffffffff) and r[15,3]==0x454e4432,'tile sentinel')
            require(x<width and y<height and (x%8+8*(y%8))==lane,'tile coordinate')
            n+=1
            nn,nl,nr,pos=map(int,r[11]);reason,route,layers,textures=map(int,r[12]);single=layers==1 if not bank else bool(r[1].any() or r[2].any())
            nodes=list(map(int,r[16:28].reshape(-1)[:nn]));slots=list(map(int,r[28:28+min(nl,12),0]))
            complete=nn<=48 and nl<=12 and nr<=6
            totals['patchPixels']+=1;totals['incompleteLists']+=int(not complete)
            totals['textureHelperCalls']+=textures;totals['packetRequests']+=int(r[15,0]);totals['positiveBins.'+str(min(pos,5))]+=1
            owner=tuple(map(int,r[1,:3]));events=[]
            for j in range(min(nr,6)):
                off=40+4*j
                events.append(dict(kind=int(r[off+2,0]),source=int(r[off+2,1]),status=int(r[off+2,2]),
                                blocker=list(map(int,r[off+3,:3])),distance=float(f[off+3,3]),origin=f[off].tolist(),direction=f[off+1].tolist()))
            contrib=f[28:28+min(nl,12),1:]
            win=[]
            if len(contrib) and complete and single:
                win=[slots[i] if contrib[i,k]>0 else None for k,i in enumerate(contrib.argmax(axis=0))]
            row=dict(seq=s,bank=bank,zone=zone,pixel=[x,y],owner=owner,reason=reason,route=route,layers=layers,
                     complete=complete,nodeCount=nn,sourceCount=nl,segments=nr,nodes=nodes,slots=slots,contrib=contrib.tolist(),
                     peakRGBSlot=win,events=events,raw=r[:16].tolist())
            out.write(json.dumps(row,separators=(',',':'),allow_nan=False)+'\n')
            if not single:
                continue
            pixels[x,y]=r
            if not complete or not nodes:
                continue
            for label,index in [('2x2',(x//2,y//2)),('4x4',(x//4,y//4)),('8x8',zone),('wave',int(r[14,0])),
                                ('cell',((2*x+1)*grid[0]//(2*width),(2*y+1)*grid[1]//(2*height))),('owner',owner)]:
                patches[label,index].append((set(nodes),set(slots),{(e['kind'],e['source'],*e['blocker']) for e in events if e['status']},set(k for k in win if k is not None)))
        for (x,y),r in pixels.items():
            for p in [(x+1,y),(x,y+1)]:
                if p not in pixels:
                    continue
                u=pixels[p];totals['adjacent']+=1
                if not np.array_equal(r[1,:2],u[1,:2]) or r[1,2]==u[1,2]:
                    continue
                totals['primitiveSplit']+=1
                corners=lambda t:{tuple(i) for i in t[3:6,:3]}
                if len(corners(r)&corners(u))<2:
                    continue
                totals['sharedEdge']+=1
                rf,uf=r.view('<f4'),u.view('<f4')
                if (r[1,3]==u[1,3] and r[2,3]==u[2,3] and np.dot(rf[7,:3],uf[7,:3])>.99999 and
                    np.dot(rf[8,:3],uf[8,:3])>.99999 and np.max(np.abs(rf[9,:2]-uf[9,:2]))<.008 and
                    r[5,3]&8 and u[5,3]&8 and rf[6,3]==uf[6,3]==1 and rf[7,3]==uf[7,3]==0):
                    totals['compatibleEdgeCandidate']+=1
        for (label,_),group in patches.items():
            if len(group)<2:
                continue
            for feature,sets in zip(('nodes','slots','blockers','rgbMax'),zip(*group)):
                prefix=label+'.'+feature+'.'
                totals[prefix+'groups']+=1;totals[prefix+'visits']+=sum(map(len,sets))
                totals[prefix+'union']+=len(set.union(*sets));totals[prefix+'intersection']+=len(set.intersection(*sets))
    require(n>0,'missing patch bank')


def packet_work(counts, grid, view):
    """Check closure per frame, before combining counts across scene revisions."""
    if not any(('WorldShading','waveAttempts') in c for c in counts.values()):
        return None  # Original v2 captures lack these counters; do not report zeros.
    totals=Counter()
    for seq,c in counts.items():
        def value(stage,key):
            require((stage,key) in c and c[stage,key]>=0, f'{seq}: missing or invalid {stage}.{key}')
            totals[stage+'.'+key]+=c[stage,key]
            return c[stage,key]
        display='WorldShading'
        for stage in ([display] if grid==view else [display,'WorldLighting']):
            attempts,accepted,fallback,leaves=[value(stage,k) for k in
                ('waveAttempts','waveAccepted','waveFallback','waveLeaves')]
            require(accepted+fallback==attempts and leaves<=12*accepted, f'{seq}: incomplete candidate search')
        emit,culled,empty,skipped,resolve,reconstruct=[value(display,'directional.'+k) for k in
            ('emit','emissionRejected','empty','emptyReceiverRejected','resolve','reconstruct')]
        require(culled<=emit and skipped<=empty<=resolve and skipped+reconstruct==resolve,
                f'{seq}: directional work does not close')
        reads,centres,primary,secondary,edges=[value(display,k) for k in
            ('secondaryReads','secondaryCenters','primaryGroupHits','secondaryGroupHits','crossEdgeHits')]
        require(edges<=primary and centres+secondary<=reads and primary+secondary<=c[display,'sharedRead'],
                f'{seq}: invalid component consumption')
        if grid==view:
            require(reads==primary==secondary==0, f'{seq}: unexpected full-resolution bank access')
        else:
            scanned,joined,candidates,main,extra=[value('WorldLighting',k) for k in
                ('groupScans','joinedCells','secondCandidates','partialPrimary','partialSecondary')]
            require(main<=scanned<=math.prod(grid) and joined+candidates<=scanned and
                    centres<=extra<=candidates and primary<=15*main and secondary<=15*extra,
                    f'{seq}: invalid connected component counts')
    return dict(frames=len(counts),meanPerFrame={k:v/len(counts) for k,v in sorted(totals.items())},
                note='Wave counts refer to lists, not pixels. Work avoided is not elapsed time saved.')


def tiles(d,m):
    import numpy as np
    require(m['auditVersion']==2 and not m.get('costTrial'),'expected isolated audit v2')
    timings(d,m)
    summary=json.loads((d/'audit-summary.json').read_text());view=tuple(summary['view']);grid=tuple(summary['grid'])
    counts=defaultdict(dict);revisions={}
    for r in rows(d/'audit-counts.csv'):
        s=int(r['sequence']);revisions[s]=int(r['revision']);counts[s][r['pass'],r['key']]=int(r['count'])
    seqs={s:(revisions[s],PATCH_BYTES+(4*math.prod(view) if i%64==0 else 0)) for i,s in enumerate(sorted(revisions)) if i%8==0}
    require(seqs and len(revisions)==summary['frames'],'missing counts')
    work=packet_work(counts,grid,view)
    totals=[Counter(),Counter()];maps={}
    for s,c in counts.items():
        if grid!=view:
            require(sum(c['WorldLighting','distinctOwners.'+str(i)] for i in range(17))+c['WorldLighting','oversizedCell']==math.prod(grid),'cell histogram')
        require(c['WorldShading','nonzeroFlux']==sum(c['WorldShading',k] for k in ('fluxZero','fluxLT001','fluxLT01','fluxGE01')),'flux bins')
    with (d/'audit.csv.tiles').open('rb') as f,(d/'neighborhoods.jsonl').open('w',encoding='utf8') as out:
        for s,rev,data in records(f,seqs,view):
            a=np.frombuffer(data,dtype='<u4',count=PATCH_BYTES//4).reshape(2,16,64,64,4)
            for bank in range(1+int(grid!=view)):
                analyze_patch(a,bank,grid,view,s,out,totals[bank],np)
            if len(data)>PATCH_BYTES:
                maps[s]=route_image(d,s,data,view,np)
    require(maps,'no full route map')
    write(d/'neighborhood-summary.json',dict(display=totals[0],grid=totals[1] if grid!=view else None,maps=maps,packetWork=work,
          legend='dark background, red recompute, purple layers, yellow instance, orange primitive, brown unsupported, pink radius, blue center, green support',
          limits='Sampled neighborhoods; sets exclude truncated and multi-layer rows. A shared edge, overlap or RGB maximum alone does not prove safe reuse. Route maps record last layer; counters cover all.'))


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action',choices=('trial','tiles','compare','hardware'));parser.add_argument('dirs',nargs='+',type=Path)
    args=parser.parse_args()
    if args.action=='compare':
        compare(args.dirs)
    else:
        for folder in args.dirs:
            meta=json.loads((folder/'meta.json').read_text('utf8'))
            if args.action=='hardware':
                check=hardware(folder,meta)
                require(check and check['valid'],check.get('error') if check else 'no hardware export')
            else:
                (trial if args.action=='trial' else tiles)(folder,meta)
