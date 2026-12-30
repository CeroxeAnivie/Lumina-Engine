"""Pure synthetic data tests. No device or capture processes."""
import csv
import io
import json
import hashlib
import struct
import tempfile
import unittest
from pathlib import Path
from collections import Counter
import world_pressure as p
import world_study as s


class Pressure(unittest.TestCase):
    def setUp(self):
        root=tempfile.TemporaryDirectory();self.addCleanup(root.cleanup);self.d=Path(root.name)

    def test_reordering_projects_real_waves_and_partial_tiles(self):
        # A 9-pixel-wide tail tile; first 8x8 was sorted from two mixed waves.
        words=[]
        for y in range(8):
            for x in range(9):
                heavy=(x%2==0 and x<8);before=32*(y//4);after=32*(x%2) if x<8 else before
                words.append(0x80000000|before|(after<<6)|(int(heavy)<<12))
        a=p.dense_map(struct.pack('<72I',*words),(9,8),32)
        self.assertEqual((a['before']['busy'],a['after']['busy'],a['idealPackedWaves']),(2,1,1))
        self.assertEqual(a['after']['nonempty'],4)
        words[-1]=0
        with self.assertRaises(ValueError):p.dense_map(struct.pack('<72I',*words),(9,8),32)

    def test_stream_header_and_alignment(self):
        body=bytes(16384);head=lambda n,r,size:p.HEADER.pack(p.MAGIC,n,r,1,1,size)
        a=head(5,1,16388)+body+bytes(4);b=head(9,2,16384)+body
        decode=lambda data:list(p.streams(io.BytesIO(data),(1,1),{5:1,9:2}))
        self.assertEqual(len(decode(a+b)),2)
        for raw in [a,b,b+b,a+b[:-1],a+b+a,a+head(9,3,16384)+body,a+head(10,2,16384)+body]:
            with self.assertRaises(ValueError):decode(raw)

    def test_query_closure_and_fallback(self):
        v=[0]*1024;v[:6]=[0x505201,11,32,0,1,1]
        v[10]=v[17]=v[157]=v[225]=1
        v[384:393]=[1,5,5,19,1,1,1,0,1];v[433]=v[483]=v[529]=1
        v[656:661]=[1,1,1,1,1];v[665]=1
        old=Counter(eval=1,searches=1,visitedSlots=1,shadowRequests=1,**{'local.dark':1})
        check=lambda x:p.check(x,11,1,False,old,Counter(),True)
        check(v);self.assertEqual(p.section(v)['routes']['fallback']['collectorSteps'],19)
        for index in (1,5,10,17,157,225,384,389,433,483,529,561,665):
            bad=v.copy();bad[index]+=1
            with self.assertRaises(ValueError):check(bad)

    def test_complete_pressure_report(self):
        d=self.d;v=[0]*1024;v[:6]=[0x505201,1,32,0,1,1];v[17]=1
        for k,x in [('meta',dict(focusVersion=3,auditComplete=True,focusComplete=True,pid=7,auditSolo=False)),('focus-summary',dict(view=[1,1],grid=[1,1],audit=2,pid=7))]:
            (d/(k+'.json')).write_text(json.dumps(x))
        (d/'neighborhoods.jsonl').write_text('')
        with (d/'audit.csv.pressure').open('wb') as f:
            for i in [1,5]:
                v[1]=i;raw=p.BANK.pack(*v)+bytes(8192)+(struct.pack('<I',0x80001000) if i==1 else b'')
                f.write(p.HEADER.pack(p.MAGIC,i,10,1,1,len(raw))+raw)
        for name,stage,items in [('audit-counts','WorldShading',dict(eval=1,read=1,searches=0,visitedSlots=0,shadowRequests=0,**{'local.dark':0})),('focus-counters','display',dict(packetLoads=0,payloadLoads=0))]:
            (d/(name+'.csv')).write_text('sequence,revision,pass,key,count\n'+''.join(f'{i},10,{stage},{k},{v}\n' for i in [1,5] for k,v in items.items()))
        p.decode(d);report=p.load(d,'pressure-summary');self.assertIsNone(report['grid']);self.assertEqual(report['display']['integrations'],2)

    def test_shutdown_closes_partial_out_of_window_pressure_record(self):
        # The native recorder may complete an out-of-window readback during
        # teardown and close mid-payload. Never accept this for a wanted frame.
        data=b''
        for i,seq in enumerate(range(4,260,4)):
            dense=i==0;body=bytes(16384+(4 if dense else 0));data+=p.HEADER.pack(p.MAGIC,seq,seq,1,1,len(body))+body
        data+=p.HEADER.pack(p.MAGIC,260,260,1,1,16384)+bytes(100)
        revisions={seq:seq for seq in range(4,260,4)}
        frames=list(p.streams(io.BytesIO(data),(1,1),revisions))
        self.assertEqual(len(frames),64)
        with self.assertRaises(ValueError):list(p.streams(io.BytesIO(data[:-(16384+48+100)]), (1,1),revisions))

    def test_marker_scoped_metrics(self):
        markers={'pid':22,'matched':[[12,3,1]]};d=self.d;(d/'ngfx').mkdir();(d/'ngfx/raw.csv').write_bytes(b'source')
        self.assertEqual(s.pipeline_metrics(d,markers),{})
        sha=hashlib.sha256(b'source').hexdigest();head='pid,sequence,revision,variant,stage,metric,value,sourceField,export,sha256\n'
        line=f'22,12,3,1,WorldShading,occupancyPct,23,SM,raw.csv,{sha}\n'
        path=d/'shader-metrics.csv';path.write_text(head+line);self.assertEqual(s.pipeline_metrics(d,markers)['occupancyPct']['mean'],23)
        for bad in [line+line,line.replace('22,','25,'),line.replace('23,','123,'),line.replace(sha,'deadbeef'),line.replace('raw.csv','../raw.csv')]:
            path.write_text(head+bad)
            with self.assertRaises(ValueError):s.pipeline_metrics(d,markers)

    def test_pairing_and_evidence(self):
        q=s.ledger({'F','B','R'});self.assertEqual(len(q),44);self.assertTrue(q[11]['missing']);self.assertFalse(q[0]['missing']);self.assertIn('SCALE',q[-1]['missing'])
        case=lambda m,x:dict(mode=m,label=m,frames=10,shading={'mean':x},frameMs={'mean':x+3,'p95':x+4})
        self.assertEqual(s.delta(case('W',37),case('V',32))['frameDeltaMs'],5)
        for tag in ['A','U']:
            d=self.d/tag;d.mkdir();m=dict(scale=3,pid=2,gameExit=1,reviewComplete=True,trialComplete=True,costTrial=tag,wall_fps_valid=False,
                timeFrozen=True,ready='scale=3 fg=false',end='invalid=0 moved=0 sections=1:1',expectedSections=1,vtuneExit=0,native='dll',
                runtime_files={'bin/rtrenderer_rtxpt.dll':'dll'},pose=[0],rotation='0',options={},overworldTicks=6000,jar='a',cacheHash='v',renderSettings='s=1')
            (d/'meta.json').write_text(json.dumps(m));(d/'trial.json').write_text(json.dumps(dict(case(tag,40 if tag=='A' else 39),diagnosticOnly=True)))
            (self.d/(tag+'.power.csv')).write_text('unix,AC\n1,1\n2,1\n')
        run=lambda:s.study([self.d/'A',self.d/'U'],self.d/'report');run()
        self.assertEqual(p.load(self.d/'report','study')['trials'][0]['frameDeltaMs'],1)
        m['pose']=[1];(self.d/'U/meta.json').write_text(json.dumps(m))
        with self.assertRaises(ValueError):run()


if __name__=='__main__':unittest.main()
