"""Matched #80/candidate on one disposable emulator only. Not a phone FPS oracle."""
import hashlib
import io
import json
import math
import os
from pathlib import Path
import re
import runpy
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from PIL import Image, ImageChops

here = Path(__file__).resolve().parent
old = runpy.run_path(str(here / "benchmark-optimized.py"))
Base, PKG, ACT, XML = (old[k] for k in ("Bench", "PKG", "ACTIVITY", "XML"))
RUNS = ("baseline", "candidate", "candidate", "baseline")
FIXTURE = "MiniDAW-noon-16384"
BASE_SHA = "f56dfa470be170e05e6cc06130f67e1451ce563a457d88ff6eb3fdea3541ce39"
GESTURES = ("arrangement-pinch", "roll-pinch", "velocity-pinch", "velocity-stroke", "playback")
PHASES = ("warmup", "1", "2", "3")
LIMIT = 2**63 - 1


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def window_frames(raw, down, up):
    """One visible target window, using device monotonic time only. No UI queries in action."""
    active, columns = False, []
    samples = {}
    for line in raw.splitlines():
        if ("ViewRootImpl@" in line and "(visibility=" in line) or line.strip().startswith("Window:"):
            active = PKG + "/" + ACT in line and ("(visibility=" not in line or "(visibility=0)" in line)
            columns = []
        elif active and line.startswith("Flags,"):
            columns = line.strip().strip(",").split(",")
        elif line.startswith("---PROFILEDATA---"):
            columns = []
        elif active and columns and re.match(r"^\s*\d+,", line):
            try:
                row = dict(zip(columns, map(int, line.strip().strip(",").split(","))))
                v, end = row["IntendedVsync"], row["FrameCompleted"]
                if row["Flags"] == 0 and down <= v <= up and v < end < LIMIT:
                    samples[v] = row
            except (KeyError, ValueError):
                pass
    rows = [samples[v] for v in sorted(samples)]
    deadlines = [r for r in rows if r["IntendedVsync"] < r.get("FrameDeadline", 0) < LIMIT]
    elapsed = sorted((r["FrameCompleted"] - r["IntendedVsync"])/1e6 for r in rows)
    present = sorted({r["DisplayPresentTime"] for r in rows
                      if r["IntendedVsync"] <= r.get("DisplayPresentTime", 0) < LIMIT})
    return {"n": len(rows), "deadline_n": len(deadlines),
            "deadline_misses": sum(r["FrameCompleted"] > r["FrameDeadline"] for r in deadlines),
            "frame_p50_ms": statistics.median(elapsed) if elapsed else None,
            "frame_p95_ms": elapsed[math.ceil(.95*len(elapsed))-1] if elapsed else None,
            # A response proxy, not input-to-photon or exact attribution to a MotionEvent.
            "first_complete_after_input_ms": (min(r["FrameCompleted"] for r in rows)-down)/1e6 if rows else None,
            "complete_present_timestamps": bool(rows) and len(present)==len(rows),
            "observed_present_fps": (len(present)-1)*1e9/(present[-1]-present[0])
                if len(present)==len(rows) and len(present)>=10 and present[-1]-present[0]>=500_000_000 else None,
            "input_window_ms": (up-down)/1e6}


class Bench(Base):
    def dump(self):
        # uiautomator can leave a stale file after a failed wait-for-idle.
        self.cmd("shell", "rm", "-f", XML)
        return super().dump()

    def image(self, tag):
        data=self.cmd("exec-out", "screencap", "-p", binary=True)
        (self.out/(tag+".png")).write_bytes(data)
        return Image.open(io.BytesIO(data)).convert("RGB")

    def arrangement(self):
        return self.find("MIDI arrangement.",prefix=True)

    def track(self, name):
        return self.find(pred=lambda n:re.fullmatch(r"Track \d+: "+name,n.get("content-desc","")) is not None)

    def panes(self):
        r=self.find("Piano roll.",prefix=True)
        v=self.find("Velocity lane.",prefix=True)
        return r,v

    def fresh(self, apk):
        present=self.cmd("shell","pm","list","packages",PKG).splitlines()
        if "package:"+PKG in present:
            assert "Success" in self.cmd("uninstall",PKG,timeout=75)
        assert "Success" in self.cmd("install",apk,timeout=90)
        self.cmd("shell","am","start","-W","-n",PKG+"/"+ACT)
        self.find("New project")
        self.pid=self.cmd("shell","pidof","-s",PKG).strip()
        assert self.pid.isdecimal()
        time.sleep(1)
        self.memory_sample("idle-home")
        self.goto("Import MIDI",prefix=True)
        self.tap(old["center"](self.downloads_picker_file((FIXTURE,FIXTURE+".mid"))))
        self.a=self.arrangement()
        self.metrics=[]
        # Different channels share one synthetic source file. Validate the imported project.
        self.find("Channel 1 settings"); self.find("Channel 2 settings")
        self.track("Control")
        t=self.track("Timing")
        self.row_y=old["center"](t)[1]
        self.gutter=self.a[0]
        for phase in PHASES:self.action(phase,"arrangement-pinch")
        a=self.arrangement()
        self.tap((int(a[0]+(a[2]-a[0])*.15),old["center"](t)[1]))
        self.goto("Edit")
        self.find("Piano roll.",prefix=True)
        x,y=old["center"](self.find("Swipe up to show velocity lane"))
        r=self.find("Piano roll.",prefix=True)
        self.cmd("shell","input","swipe",x,y,x,y-(r[3]-r[1])//2,280)
        self.r,self.v=self.panes()
        self.gutter=self.find("Velocity options")[2]
        assert self.r[0]<=self.gutter<self.r[2] and self.v[1]>=self.r[3]-1
        self.memory_sample("loaded-dense")

    def ink_mask(self,image,rect):
        # Same verified first-track color: allow antialiasing, reject gray labels, background, playhead.
        crop=image.crop((max(self.gutter,rect[0])+3,rect[1]+3,rect[2]-3,rect[3]-3))
        red,green,blue=crop.split()
        a=ImageChops.subtract(red,green).point(lambda v:255 if v>30 else 0)
        b=ImageChops.subtract(blue,green).point(lambda v:255 if v>14 else 0)
        mask=ImageChops.multiply(a,b)
        assert mask.getbbox() is not None, "No first-channel note/velocity ink at settled checkpoint"
        return mask

    def action(self, phase, name):
        tag=phase+"-"+name
        self.assert_pid()
        before = self.image(tag+"-before")
        if name=="playback":
            self.goto("Play project")
            self.find("Pause playback")
            self.cmd("shell","dumpsys","gfxinfo",PKG,"reset")
            # Use one device shell for the two monotonic uptime samples; no host clock conversion.
            times=self.cmd("shell","cat /proc/uptime; sleep 1; cat /proc/uptime").splitlines()
            down,up=[round(float(line.split()[0])*1e9) for line in times]
            geom={"duration_s":1}
        else:
            rect=self.a if name=="arrangement-pinch" else self.r if name=="roll-pinch" else self.v
            grid=rect[2]-self.gutter
            x=int(self.gutter+grid*.44); y=(rect[1]+rect[3])//2
            if name=="arrangement-pinch": y=self.row_y
            if name=="velocity-stroke":
                x=int(self.gutter+grid*.14); end_x=int(self.gutter+grid*.70)
                y=rect[1]+(rect[3]-rect[1])//5
                end_y=rect[3]-(rect[3]-rect[1])//5
                # Alternate up/down so the *same* dense notes are edited on successive repetitions.
                if phase in ("1","3"):y,end_y=end_y,y
                a=b=1;kind="stroke"
            else:
                # One inward, one outward sweep. Reset camera intentionally through its real inverse gesture.
                a,b=int(grid*.08),int(grid*.14)
                if name=="velocity-pinch" or (name=="arrangement-pinch" and phase in ("1","3")):a,b=b,a
                end_x,end_y=x,y;kind="pinch"
            geom=dict(kind=kind,x=x,y=y,x2=end_x,y2=end_y,a=a,b=b)
            argv=["shell","am","instrument","-w","-r"]
            for k,val in geom.items():argv.extend(("-e",k,val))
            self.cmd("shell","dumpsys","gfxinfo",PKG,"reset")
            stream=self.cmd(*argv,"qa.minidaw.input/.Gesture",timeout=35)
            self.text(tag+"-input.txt",stream)
            bounds=re.search(r"INSTRUMENTATION_RESULT: window=(\d+),(\d+)",stream)
            assert "INSTRUMENTATION_CODE: -1" in stream and bounds,stream
            down,up=[int(v)*1_000_000 for v in bounds.groups()]
            assert up>down
        # Leave time for delayed frame completions. Strict sample window excludes this wait.
        time.sleep(.30)
        raw=self.cmd("shell","dumpsys","gfxinfo",PKG,"framestats")
        self.text(tag+"-frames.txt",raw)
        assert re.search(r"Graphics info for pid "+self.pid+r" \["+re.escape(PKG)+r"\]",raw)
        stats=window_frames(raw,down,up)
        stats.update(action=name,phase=phase,geometry=geom,device_start_ns=down,device_end_ns=up)
        if name=="playback":
            stats["first_complete_after_input_ms"]=None  # steady renderer, not a tap
            self.find("Pause playback")
            self.stop()
        else:
            if name=="arrangement-pinch":assert self.arrangement()==self.a
            else:assert self.panes()==(self.r,self.v), "Gesture resized, hid or navigated away from a pane"
            after=self.image(tag+"-after")
            # A velocity-pane pinch must visibly zoom the roll too and vice versa.
            # True gesture-time landmark and no-MIDI-mutation checks run in connected Android tests.
            checks=[self.a] if name=="arrangement-pinch" else [self.v] if name=="velocity-stroke" else [self.r,self.v]
            for rect in checks:
                old_ink,new_ink=self.ink_mask(before,rect),self.ink_mask(after,rect)
                assert ImageChops.difference(old_ink,new_ink).getbbox(), "Gesture had no visible effect: "+tag
        self.assert_pid()
        self.metrics.append(stats)
        save(self.out/"samples.json",self.metrics)
        print(self.label,tag,stats,flush=True)

    def exercise(self,apk):
        self.fresh(apk)
        for phase in PHASES:
            for name in GESTURES[1:]:self.action(phase,name)
            time.sleep(1);self.memory_sample("settled-"+phase)
        # No average of missing graphics records. Small samples remain visible in raw JSON.
        for name in GESTURES:
            samples=[s for s in self.metrics if s["action"]==name and s["phase"]!="warmup"]
            assert all(s["deadline_n"]>=2 for s in samples),f"Inconclusive: insufficient valid deadline samples for {self.label}/{name}"


def classify(base, candidate, comparable):
    """Two fresh installs per build, each with three warm samples. Small-sample sign, not a confidence interval."""
    medians=lambda visits:[statistics.median(v) for v in visits]
    before,after=medians(base),medians(candidate)
    paired=[b-a for a,b in zip(before,after)]
    spread=max(abs(before[1]-before[0]),abs(after[1]-after[0]))
    bflat=[x for xs in base for x in xs]; cflat=[x for xs in candidate for x in xs]
    if not comparable:return paired,spread,"gesture durations differ; inconclusive"
    if min(paired)>spread and min(cflat)>max(bflat):return paired,spread,"candidate slower in both orders and all warm samples"
    if max(paired)<-spread and max(cflat)<min(bflat):return paired,spread,"candidate faster in both orders and all warm samples"
    return paired,spread,"overlapping or mixed repetitions; inconclusive"


def summarize(out):
    records=[]
    for i,v in enumerate(RUNS):
        rows=json.loads((out/f"{i+1}-{v}"/"samples.json").read_text())
        for row in rows:
            if row["phase"]!="warmup":records.append(dict(row,visit=i+1,variant=v))
    summary={}
    for name in GESTURES:
        rows=[r for r in records if r["action"]==name]
        by_visit=[]
        for i,v in enumerate(RUNS):
            samples=[r for r in rows if r["visit"]==i+1]
            assert len(samples)==3
            d=sum(r["deadline_n"] for r in samples)
            assert d>0
            def med(key):
                values=[s[key] for s in samples]
                return statistics.median(values) if all(x is not None for x in values) else None
            by_visit.append(dict(variant=v,visit=i+1,
                valid_frames=sum(r["n"] for r in samples),deadline_frames=d,
                missed=sum(r["deadline_misses"] for r in samples),
                median_gesture_window_ms=med("input_window_ms"),
                median_of_three_p95_ms=med("frame_p95_ms"),
                median_first_complete_proxy_ms=med("first_complete_after_input_ms"),
                presented_fps_if_measurable=med("observed_present_fps")))
        assert all(len({tuple(sorted(s["geometry"].items())) for s in rows if s["phase"]==phase})==1 for phase in PHASES[1:]), "Mismatch in input geometry: "+name
        windows=[r["median_gesture_window_ms"] for r in by_visit]
        similar_input=max(windows)<=min(windows)*1.20
        groups=[[s["frame_p95_ms"] for s in rows if s["visit"]==i] for i in range(1,5)]
        diffs,spread,status=classify([groups[0],groups[3]],[groups[1],groups[2]],similar_input)
        summary[name]=dict(visits=by_visit,input_durations_comparable=similar_input,
            p95_candidate_minus_baseline_per_pair_ms=diffs,largest_within_build_visit_spread_ms=spread,
            interpretation=status)
    save(out/"comparison.json",summary)
    mem={}
    for i,v in enumerate(RUNS):
        rows=json.loads((out/f"{i+1}-{v}"/"memory.json").read_text())
        mem[f"{i+1}-{v}"]={r["tag"]:{k:r[k] for k in ("pss_kib","rss_kib")} for r in rows}
    save(out/"memory-comparison.json",mem)
    regressions=[k for k,v in summary.items() if v["interpretation"].startswith("candidate slower")]
    if regressions:raise AssertionError("Repeat-consistent frame-duration regression on this matched emulator: "+", ".join(regressions))
    print("A/B interpretation:", {k:v["interpretation"] for k,v in summary.items()},flush=True)


def main():
    if os.environ.get("GITHUB_ACTIONS")!="true" or os.environ.get("ANDROID_SERIAL")!="emulator-5554":
        sys.exit("Only on the disposable Actions emulator.")
    adb,base,candidate,dest=sys.argv[1:];out=Path(dest);out.mkdir(parents=True,exist_ok=True)
    ctrl=Bench(adb,out/"harness","setup")
    assert ctrl.cmd("get-state").strip()=="device"
    assert any(ctrl.cmd("shell","getprop",k).strip()=="1" for k in ("ro.kernel.qemu","ro.boot.qemu"))
    assert sha(Path(base).read_bytes())==BASE_SHA
    config={v:sha(Path(p).read_bytes()) for v,p in (("baseline",base),("candidate",candidate))}
    fixture=old["make_fixture"]()
    path=out/(FIXTURE+".mid");path.write_bytes(fixture)
    log=subprocess.run(["java",str(here/"VerifyDenseFixture.java"),str(path)],check=True,capture_output=True,text=True)
    ctrl.text("fixture.txt",log.stdout)
    save(out/"config.json",dict(config,order=RUNS,phases=PHASES,fixture_sha256=sha(fixture),notes=16384,
        fingerprint=ctrl.cmd("shell","getprop","ro.build.fingerprint").strip(),
        resolution=ctrl.cmd("shell","wm","size"),density=ctrl.cmd("shell","wm","density"),
        limitations="Single x86_64 software-rendered emulator; no acoustic latency, physical GPU/FPS guarantee or unseen-frame flicker certification. Memory is settled process PSS/RSS, not peak or leak proof."))
    ctrl.text("display.txt",ctrl.cmd("shell","dumpsys","display"))
    assert "Success" in ctrl.cmd("install","-r",Path(os.environ["RUNNER_TEMP"])/"ui-perf-driver/driver.apk")
    remote="/sdcard/Download/"+path.name
    ctrl.cmd("push",path,remote)
    ctrl.cmd("shell","am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+remote)
    for i,v in enumerate(RUNS):
        b=Bench(adb,out/f"{i+1}-{v}",f"{i+1}-{v}")
        try:b.exercise(base if v=="baseline" else candidate)
        except BaseException:
            try:b.dump();b.record_evidence("failure")
            except Exception:pass
            raise
    summarize(out)

if __name__=="__main__":main()
