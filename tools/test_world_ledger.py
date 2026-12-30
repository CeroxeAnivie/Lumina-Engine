import csv, hashlib, json, struct, tempfile, unittest
from unittest.mock import patch
from collections import Counter
from pathlib import Path
import world_ledger as w
import world_study as study

class TestLedger(unittest.TestCase):
    def test_bank_join_and_corruption(self):
        # Two candidates, one fails its material predicate. One accepted
        # two-pixel integral publishes only its representative.
        v=[0]*320;v[:5]=[0x4c3301,12,32,2,1];v[5:16]=[2,18,3,2,4,4,64,1,1,400,1]
        v[48:52]=[2,2,1,1];v[44]=1;v[170]=v[201]=2;v[304]=1
        old=Counter(entered=2,eval=1,groupScans=2,secondarySize=4,secondCandidates=2,partialSecondary=1)
        w.check(v,1,12,old)
        for i in (0,1,2,3,4,5,10,15,44,49,50,51,170,201,304):
            c=v.copy();c[i]=0
            with self.subTest(k=i),self.assertRaises(ValueError):w.check(c,1,12,old)
    def test_layer_rejected(self):
        v=[0]*320;v[:5]=[0x4c3301,12,32,2,1];v[48:55]=[1,2,1,0,1,1,1];v[304]=1;v[216:219]=[1,3,1]
        old=Counter(entered=2,eval=1,secondaryReads=2,secondaryCenters=1)
        w.check(v,0,12,old)
        self.assertEqual(w.section(v,0)['rejects']['baselineX']['retained'],1)
        v[52]=0
        with self.assertRaises(ValueError):w.check(v,0,12,old)
    def test_spatial_join(self):
        # Uneven 2/3 split. Second cell has attempts but zero hits.
        a=1<<31;b=1<<15;pixels=[a|b|(2<<16),a|b|(2<<10)|(1<<16),a,a|b|(1<<18),a|(2<<10)]
        v=[0]*320;v[48:54]=[2,3,1,1,1,1]
        run=lambda:w.dense(struct.pack('<5I',*pixels),(5,1),(2,1),v)
        m=run();self.assertEqual((m['unused'],m['multiple'],m['rejectedOnly']),(1,1,1));self.assertEqual(m['retainedBed'][0],1)
        pixels[1]=a|b|(1<<16)
        with self.assertRaises(ValueError):run()
    def test_native_and_overflow(self):
        p=struct.pack('<I',1<<31);self.assertEqual(w.dense(p,(1,1),(1,1),[0]*320)['unused'],0)
        for x in (0,1<<31|17<<10,1<<31|3<<16,1<<31|1<<15):
            with self.assertRaises(ValueError):w.dense(struct.pack('<I',x),(1,1),(1,1),[0]*320)
    def test_grid_and_display_metrics_separate(self):
        with tempfile.TemporaryDirectory() as f:
            d=Path(f);(d/'ngfx').mkdir();(d/'ngfx/r.csv').write_bytes(b'sample');sha=hashlib.sha256(b'sample').hexdigest()
            p=d/'shader-metrics.csv';p.write_text('pid,sequence,revision,variant,stage,metric,value,sourceField,export,sha256\n'+''.join(
                f'1,10,8,0,{name},registersPerThread,{n},registers,r.csv,{sha}\n' for name,n in [('WorldLighting',50),('WorldShading',70)]))
            tags=[[10,8,0]];markers=dict(pid=1,matched=tags,byStage={'WorldShading':tags,'WorldLighting':tags})
            self.assertEqual(study.pipeline_metrics(d,markers,True)['WorldLighting.0']['registersPerThread']['mean'],50)
            self.assertEqual(study.pipeline_metrics(d,markers)['registersPerThread']['mean'],70)
            markers['byStage'].pop('WorldLighting')
            with self.assertRaises(ValueError):study.pipeline_metrics(d,markers,True)
    def test_negative_savings_not_divided(self):
        def row(x,y):return dict(stages={'display':{'mean':dict(eval=x,logicalBytes=12)},'grid':{'mean':dict(eval=y,logicalBytes=13)}})
        self.assertIsNone(w.diff(row(1,2),row(3,2))['amortization']['addedLogicalBytesPerAvoided'])
        self.assertEqual(w.diff(row(6,2),row(2,4))['amortization']['avoidedPerNewGridEval'],2)
    def test_question_gates(self):
        q=w.questions({'F','IR','NATIVE','OLD'});self.assertEqual(len(q),30)
        self.assertIn('OCC',q[8]['missing']);self.assertIn('VISUAL',q[28]['missing']);self.assertFalse(q[0]['missing'])
    def test_delta_and_incomplete_counterfactual(self):
        x=dict(n=10,mean=4,p50=4,p95=5,p99=6);t=dict(frames=10,frameMs=x,lighting=None,shading=x)
        self.assertEqual(w.trial_delta(t,t)['shading']['mean'],0)
        with self.assertRaises(ValueError):w.trial_delta(t,dict(t,frames=11))

    def test_binary_roundtrip_and_grid_corruption(self):
        from world_diagnostics import HEADER,MAGIC
        with tempfile.TemporaryDirectory() as temp:
            d=Path(temp);meta=dict(pid=31,ledgerVersion=1,pressureComplete=True,focusVersion=3,auditVersion=3)
            w.write(d/'meta.json',meta);w.write(d/'focus-summary.json',dict(view=[2,1],grid=[1,1],pid=31,audit=2))
            raw=bytearray(w.DETAIL_BYTES)
            with (d/'audit-counts.csv').open('w',newline='') as f:
                writer=csv.writer(f);writer.writerow(('sequence','revision','pass','key','count'))
                for b,t in enumerate(('WorldShading','WorldLighting')):
                    c=dict.fromkeys('eval visitedSlots shadowRequests local.dark groupScans secondarySize secondCandidates partialSecondary secondaryReads secondaryCenters secondaryGroupHits colorCompared'.split(),0);c['entered']=2-b
                    for s in (12,16):
                        for k,x in c.items():writer.writerow([s,35,t,k,x])
                    v=[0]*320;v[:4]=[0x4c3301,12,32,2-b];w.BANK.pack_into(raw,w.OFFSET+w.BANK.size*b,*v)
            raw.extend(struct.pack('<2I',1<<31,1<<31));side=d/'audit.csv.tiles'
            def update():side.write_bytes(HEADER.pack(MAGIC+(1<<56),12,35,2,1,len(raw))+raw)
            with patch.object(w,'identity',return_value={}):
                update();w.decode(d);self.assertEqual(w.load(d,'ledger-summary')['frames'],1)
                raw[w.OFFSET+2560+36*8]=1;update()
                with self.assertRaisesRegex(ValueError,'producer/consumer'):w.decode(d)

    def test_visual_track_and_disocclusion(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as tmp:
            d=Path(tmp);m=dict(build='s',case='baseline',scale=3,reviewer='test',normalSpeed=True,view=[5,3],clips=[])
            for kind in ('forward','backward','uncover','lightChange'):
                frames=[];m['clips'].append(dict(kind=kind,frames=frames,review='fixture'))
                for i in range(3):
                    state=dict(sequence=i,phaseMs=40*i,pose=[i,0,0,0,0],sceneRevision=1)
                    f=dict(state,tracks=[dict(pixel=[i,1],surface='a',position=[1,2,3],sameVisibleOwner=i!=2)])
                    for key,n in [('reference',0),('candidate',i)]:
                        file=d/f'{kind}{key}{i}.png';Image.new('RGB',(5,3),(n,0,0)).save(file)
                        f[key]=dict(state,path=file.name,sha256=hashlib.sha256(file.read_bytes()).hexdigest())
                    frames.append(f)
            w.write(d/'playback.json',m);res=w.visual_evidence(d,'s');self.assertEqual(res['uncover']['worldPointResidualChange']['n'],1)
            f['candidate']['phaseMs']=0;w.write(d/'playback.json',m)
            with self.assertRaisesRegex(ValueError,'unmatched'):w.visual_evidence(d,'s')

if __name__=='__main__':unittest.main()
