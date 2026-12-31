"""Host-only parser/measurement contract: no emulator numbers are synthesized for reports."""
import runpy
import unittest
from pathlib import Path
m=runpy.run_path(str(Path(__file__).resolve().parents[1]/'benchmark-current.py'))
package,activity=m['PKG'],m['ACT']
window=f'{package}/{activity}/android.view.ViewRootImpl@abc (visibility=0)'
cols='Flags,IntendedVsync,FrameDeadline,FrameCompleted,DisplayPresentTime,'
def row(v,elapsed=12_000_000,flags=0):
    return f'{flags},{v},{v+16_000_000},{v+elapsed},{v+elapsed+1},'
class Contract(unittest.TestCase):
    def test_window_and_deadlines(self):
        raw='\n'.join([window,'---PROFILEDATA---',cols,row(100_000_000),row(200_000_000),
            row(200_000_000),row(280_000_000,19_000_000),row(250_000_000,flags=1),
            row(400_000_000),'---PROFILEDATA---','Window: other/activity',cols,row(299_000_000)])
        x=m['window_frames'](raw,200_000_000,320_000_000)
        self.assertEqual((2,2,1),(x['n'],x['deadline_n'],x['deadline_misses']))
        self.assertEqual(19,x['frame_p95_ms'])
        self.assertIsNone(x['observed_present_fps'])
    def test_missing_and_never_mislabel_fps(self):
        self.assertIsNone(m['window_frames']('',0,1)['first_complete_after_input_ms'])
        raw='\n'.join([window,cols]+[row(2_000_000_000+i*50_000_000) for i in range(12)])
        x=m['window_frames'](raw,2_000_000_000,3_000_000_000)
        self.assertEqual(20,x['observed_present_fps'])
        raw=raw.replace('DisplayPresentTime','NoActualPresent')
        self.assertIsNone(m['window_frames'](raw,2_000_000_000,3_000_000_000)['observed_present_fps'])
    def test_repeat_consistency_gate(self):
        fn=m['classify'];a=[[9,10,11],[10,10,12]];b=[[13,14,16],[14,15,17]]
        self.assertIn('slower',fn(a,b,True)[2]);self.assertIn('faster',fn(b,a,True)[2])
        self.assertIn('inconclusive',fn(a,a,True)[2]);self.assertIn('inconclusive',fn(a,b,False)[2])
        b[0][0]=9
        self.assertIn('inconclusive',fn(a,b,True)[2])
    def test_hidden_surface(self):
        raw='\n'.join([window.replace('visibility=0','visibility=8'),cols,row(100_000_000)])
        self.assertEqual(0,m['window_frames'](raw,0,200_000_000)['n'])
if __name__=='__main__':unittest.main()
