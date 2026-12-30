"""Synthetic ABI and attribution tests only. No game or native libraries."""
import csv
import io
import struct
import tempfile
import unittest
from pathlib import Path

import world_focus as w
import world_diagnostics as diag


class FocusTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.d=Path(self.tmp.name)
        self.v=[0]*1024
        self.v[:4]=[1,0x464f4301,9,1]
        self.v[9]=self.v[65]=self.v[257]=self.v[449]=self.v[802]=1
        self.legacy=dict(entered=1,finished=1,read=1,center=1,sharedRead=0,recompute=0,colorCompared=0)

    def data(self):
        return w.HEADER.pack(w.MAGIC,9,21,1,1,16384)+w.BANK.pack(*self.v)+bytes(8192)

    def decode(self,data):
        return list(w.unpack_banks(io.BytesIO(data),[(1,1)],{9:21}))

    def test_sentinel_and_unaligned_or_missing_data(self):
        b=self.data();self.assertEqual(self.decode(b)[0][:2],(9,0))
        for data in [b'',b[:19],b[:-1],b+b,b[:8]+bytes(8)+b[16:],b[:16]+bytes(8)+b[24:],b[:56]+bytes(8)+b[64:]]:
            with self.assertRaises(ValueError):self.decode(data)

    def test_matrix_not_just_sum(self):
        v=self.v;w.check_bank(v,0,self.legacy)
        v[65]=0;v[66]=1
        with self.assertRaisesRegex(ValueError,'material/distance'):w.check_bank(v,0,self.legacy)

    def test_voxel_paths_verify_four_directions_and_step_count(self):
        v=self.v;v[978]=v[981]=1;v[983]=4;v[968]=v[971]=4
        w.check_bank(v,0,self.legacy);v[968]=3
        with self.assertRaisesRegex(ValueError,'voxel steps'):w.check_bank(v,0,self.legacy)

    def test_distinct_bank_schemas(self):
        for b in [0,1]:
            keys=w.labels(b);self.assertEqual(len(keys),len(set(keys.values())))
            self.assertLess(max(keys),1024)
        self.assertEqual(w.labels(1)[41],'logicalStoreBytes')
        self.assertEqual(w.labels(0)[41],'logicalLoadBytes')
        self.v[40]=self.v[43]=1;w.check_bank(self.v,1,self.legacy)

    def test_split_packets_sparse_flux_and_paired_roots(self):
        v=self.v;legacy=dict(self.legacy,waveAttempts=1,waveAccepted=1,waveLeaves=5,opaqueFluxTests=1)
        v[40]=3;v[41]=112;v[43]=v[46]=v[47]=v[49]=1
        v[1005]=v[1008]=v[1009]=v[1012]=1
        v[1013]=v[1014]=2;v[1015]=27;v[1016]=5
        w.check_bank(v,0,legacy,2)
        for index in (41,44,48,50,1008,1013,1016):
            bad=v.copy();bad[index]+=1
            with self.assertRaises(ValueError):w.check_bank(bad,0,legacy,2)
        self.assertNotIn(43,w.labels(0,1))
        self.assertEqual(w.labels(1,2)[49],'fluxPresent')

    def test_clock_isolated_and_loss_detected(self):
        path=self.d/'clock.csv'
        with path.open('w',newline='') as f:
            out=csv.writer(f);out.writerow(['sequence','stage','parent','total_ticks','calls'])
            for seq in (5,9,13):
                for name in ('WorldTotal','WorldClockPair','WorldRead','WorldCompose','WorldResponse','WorldFill'):
                    out.writerow([seq,name,'Root',100 if seq==13 else 3,1])
            f.write('# complete=3 skipped=0 pending=0 outputDropped=0\n')
        self.assertEqual(w.clock_summary(self.d,[5,9],False)['WorldRead']['ticks'],6)
        with self.assertRaises(ValueError):w.clock_summary(self.d,[5,10],False)
        path.write_text(path.read_text().replace('pending=0','pending=1'))
        with self.assertRaisesRegex(ValueError,'incomplete'):w.clock_summary(self.d,[5,9],False)

    def test_one_of_two_regions_falls_back(self):
        v=self.v;legacy=dict(self.legacy,waveAttempts=1,waveAccepted=1,waveLeaves=4,opaqueFluxTests=0)
        v[1005]=v[1008]=v[1009]=v[1017]=1
        v[1013]=2;v[1016]=4;v[1021]=12
        w.check_bank(v,0,legacy,3)
        v[1014]=2
        with self.assertRaisesRegex(ValueError,'split wave'):w.check_bank(v,0,legacy,3)

    def test_joined_primary_can_have_independent_secondary(self):
        h,g='WorldShading','WorldLighting'
        counts={(s,k):0 for s in (h,g) for k in ('waveAttempts','waveAccepted','waveFallback','waveLeaves')}
        counts.update({(h,'directional.'+k):0 for k in ('emit','emissionRejected','empty','emptyReceiverRejected','resolve','reconstruct')})
        counts.update({(h,k):v for k,v in zip(('secondaryReads','secondaryCenters','primaryGroupHits','secondaryGroupHits','crossEdgeHits','sharedRead'),(2,1,1,1,1,2))})
        counts.update({(g,k):1 for k in ('groupScans','joinedCells','secondCandidates','partialPrimary','partialSecondary','joinedWithSecondary')})
        self.assertEqual(diag.packet_work({1:counts},(1,1),(3,3),True)['frames'],1)
        for overlap in (0,2):
            counts[g,'joinedWithSecondary']=overlap
            with self.assertRaisesRegex(ValueError,'component'):diag.packet_work({1:counts},(1,1),(3,3),True)

    def test_stationary_excludes_truncated_lists_and_rejects_drift(self):
        (self.d/'audit-counts.csv').write_text('sequence,revision\n'+''.join(f'{s},1\n' for s in range(9,74,4)))
        p=self.d/'audit.csv.tiles'
        def emit(drift):
            with p.open('wb') as f:
                for s in (9,41,73):
                    buf=bytearray(w.DETAIL_BYTES+(4 if s==9 else 0));i=64*1024
                    struct.pack_into('<4I',buf,i,int(drift and s==73),0,s,0x41554432)
                    struct.pack_into('<8I',buf,i+176,49 if s==73 else 1,1,1,1,0,1,1,0)
                    struct.pack_into('<4I',buf,2048*1024+64*256,1,1,0,0x33444e45)
                    f.write(w.HEADER.pack(0x3352545241554449,s,1,1,1,len(buf)));f.write(buf)
        emit(False);stats=w.stationary(self.d,(1,1))['observations']
        self.assertEqual((stats['allWitnessesEqual'],stats['excluded']),(1,1))
        emit(True)
        with self.assertRaisesRegex(ValueError,'stationary pixel moved'):w.stationary(self.d,(1,1))

    def test_startup_parent_and_status(self):
        (self.d/'game.log').write_text('RTR_PSO B 5 3 9 100 800 cache.key begin\nRTR_PSO E 5 3 9 5100 5000 cache.key hit\nWORLD_INIT us=30 phase=prepare-targets seq=1 rev=4\n')
        v=w.startup(self.d);self.assertEqual(v['events'][0]['status'],'hit');self.assertEqual(v['events'][0]['elapsedMs'],.005)
        self.assertEqual(v['world'][0]['revision'],4)

    def test_fence_matches_index_and_handle_not_previous_frame(self):
        folder=self.d/'tails';folder.mkdir()
        with (folder/'timeline.csv').open('w',newline='') as f:
            fields='frame sequence stage start_ns end_ns queue_start_ns units detail gl_status gl_start gl_end'.split()
            out=csv.writer(f);out.writerow(fields)
            out.writerow([1,7,'mc.fencePublished',1,2,0,70,'sync=14','off',0,0]);out.writerow([2,8,'mc.fencePublished',3,4,0,71,'sync=15','off',0,0])
            out.writerow([3,9,'mc.fenceWait',55,100,0,70,'sync=14 timeout=1','off',0,0])
            for k in ('ready','compose','completion','commit'):out.writerow([3,9,'handoff.'+k,40,44,0,-1,'slot=1','complete',100,200])
            for k in ('worldInputs','submitWorld','delivery'):out.writerow([0,9,'owner.'+k,10,20,5,-1,'','off',0,0])
        (self.d/'native.csv').write_text('sequence,name,status,duration_ms\n9,WorldShading,complete,40\n')
        result=w.timeline(self.d,[dict(frame=3,sequence=9,ms=45)])
        self.assertEqual(result['unmatchedWaits'],0)
        self.assertEqual(list(w.rows(self.d/'focus-handoff.csv'))[0]['longestWaitOwner'],'7')


if __name__=='__main__':unittest.main()
