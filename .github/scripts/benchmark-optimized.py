"""Matched installed minified APKs; only disposable API35 Actions emulator.
No private app data, test hooks, local Gradle, generated music or downloaded music.
"""
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zipfile

PKG = 'game.papiano.midieditor.perf'
ACTIVITY = 'game.papiano.midieditor.MainActivity'
DOCS = ('com.google.android.documentsui', 'com.android.documentsui')
XML = '/data/local/tmp/minidaw-benchmark.xml'
NAME = 'MiniDAW-noon-16384'
REMOTE = '/sdcard/Download/' + NAME + '.mid'
BANK_NAME = 'MiniDAW-noon-32MiB.sf2'
BANK_REMOTE = '/sdcard/Download/' + BANK_NAME
BASE_SHA = '1015fcc68b670b8069d695b865221ec88288a78d5f9b7d61f981da83be75e5a5'
CANDIDATE_SHA = '8b8d3bf359c44c33b9d8acde94ed22bbf7bbbe33fd3424ac948110420f9200e9'
SF2_ASSET = 'assets/soundfonts/TimGM6mb.sf2'
WAIT = 1.5
REPEATS = 3
SENTINEL = 2**63 - 1

def sha(data):
    return hashlib.sha256(data).hexdigest()

def vlq(value):
    b = [value & 127]
    value >>= 7
    while value:
        b.insert(0, 128 | (value & 127))
        value >>= 7
    return bytes(b)

def make_fixture():
    chunks = []
    for ch, name in enumerate(('Timing', 'Control')):
        initial = [(0, b'\xff\x03' + bytes([len(name)]) + name.encode()),
                   (0, bytes([0xc0+ch, 41*ch])),
                   (0, bytes([0xb0+ch, 7, 91+ch])),
                   (0, bytes([0xb0+ch, 64, 95])),
                   (960, bytes([0xb0+ch, 64, 0]))]
        for i in range(8192):
            t = i//8*48
            k = 48+(i%8)*2+ch
            initial.extend(((t, bytes([0x90+ch,k,64+i%55])),
                            (t+24, bytes([0x80+ch,k,0]))))
        # Python stable sort preserves tie order, matching the existing dense fixture.
        payload = bytearray()
        prev = 0
        for tick, event in sorted(initial, key=lambda e: e[0]):
            payload += vlq(tick-prev)+event
            prev = tick
        payload += b'\x00\xff\x2f\x00'
        chunks.append(b'MTrk'+struct.pack('>I', len(payload))+payload)
    return b'MThd'+struct.pack('>IHHH',6,1,2,480)+b''.join(chunks)

def padded_soundfont(source, size=32*1024*1024):
    """Same rights-cleared bundled PCM, larger valid RIFF sample pool (zero padding).
    Existing sample headers/regions are byte unchanged. No musical material added."""
    assert source[:4]==b'RIFF' and source[8:12]==b'sfbk'
    extra=size-len(source)
    assert extra>=0 and extra%2==0
    def u32(b,p):return struct.unpack_from('<I',b,p)[0]
    assert u32(source,4)+8==len(source)
    p=12
    while p+8<=len(source):
        n=u32(source,p+4)
        assert p+8+n<=len(source)
        if source[p:p+4]==b'LIST' and source[p+8:p+12]==b'sdta':
            q=p+12
            while q+8<=p+8+n:
                k=u32(source,q+4)
                assert q+8+k<=p+8+n
                if source[q:q+4]==b'smpl':
                    assert k%2==0
                    result=bytearray(source[:q+8+k]+b'\0'*extra+source[q+8+k:])
                    for offset in (4,p+4,q+4):
                        struct.pack_into('<I',result,offset,u32(source,offset)+extra)
                    return bytes(result)
                q+=8+k+(k%2)
        p+=8+n+(n%2)
    raise AssertionError('Bundled SF2 has no PCM chunk')

def percentile(ns, p):
    if not ns: return None
    return round(sorted(ns)[math.ceil(len(ns)*p)-1]/1e6, 3)

def summarize_frames(raw):
    """Parse named fields, only visible MainActivity. Exclude nonstandard/invalid rows."""
    stats = re.search(r'Stats since:\s*(\d+)ns', raw)
    reset = int(stats.group(1)) if stats else None
    active = False
    table = None
    valid = {}
    excluded = 0
    seen = 0
    for line in raw.splitlines():
        if ('ViewRootImpl@' in line and '(visibility=' in line) or line.strip().startswith('Window:'):
            active = (PKG+'/'+ACTIVITY in line and ('(visibility=' not in line or '(visibility=0)' in line))
            table = None
        elif active and line.startswith('Flags,'):
            table = [x.strip() for x in line.split(',') if x.strip()]
        elif active and table and re.match(r'^\s*\d+,',line):
            seen += 1
            try:
                row = {k:int(v) for k,v in zip(table,line.strip().split(','))}
                start, end = row['IntendedVsync'], row['FrameCompleted']
                if row['Flags'] or reset is None or not (reset<=start<end<SENTINEL):
                    excluded += 1
                    continue
                if start in valid:
                    excluded += 1
                    continue
                valid[start] = row
            except (KeyError,ValueError):
                excluded += 1
        elif '---PROFILEDATA---' in line:
            table = None
    rows = list(valid.values())
    lengths = [r['FrameCompleted']-r['IntendedVsync'] for r in rows]
    deadline_rows = [r for r in rows if r['IntendedVsync'] < r.get('FrameDeadline',0) < SENTINEL]
    present = sorted({r['DisplayPresentTime'] for r in rows
                      if r['IntendedVsync']<=r.get('DisplayPresentTime',0)<SENTINEL})
    # Actual presentation timestamps only. A render-completion duration is NOT FPS.
    # Rate reflects observed presentation intervals (not a claim for the full gesture).
    rate = None
    if len(rows)>=10 and len(present)==len(rows) and present[-1]-present[0] >= 500_000_000:
        rate = round((len(present)-1)*1e9/(present[-1]-present[0]),2)
    return {'n':len(rows),'seen_rows':seen,'excluded':excluded,'reset_ns':reset,
            'deadline_n':len(deadline_rows),
            'deadline_misses':sum(r['FrameCompleted']>r['FrameDeadline'] for r in deadline_rows),
            'p50_ms':percentile(lengths,.5),'p95_ms':percentile(lengths,.95),
            'max_ms':round(max(lengths)/1e6,3) if lengths else None,
            'present_timestamp_count':len(present),'presented_rate_observed_intervals_fps':rate,
            'small_sample':len(rows)<10,
            'ring_may_truncate':seen>=120}

def surface_presentations(raw,reset,end_ns):
    """SurfaceFlinger's actual-present timestamps, if exposed for a verified layer."""
    lines=raw.splitlines()
    refresh=int(lines[0]) if lines and lines[0].strip().isdigit() else None
    values=set()
    for line in lines[1:]:
        fields=line.split()
        if len(fields)!=3 or not all(x.isdecimal() for x in fields):continue
        desired,actual,ready=map(int,fields)
        if reset is not None and end_ns is not None and reset<=desired<=end_ns<SENTINEL and reset<=actual<=end_ns and 0<ready<SENTINEL:
            values.add(actual)
    times=sorted(values)
    rate=None
    if len(times)>=10 and times[-1]-times[0]>=500_000_000:
        rate=round((len(times)-1)*1e9/(times[-1]-times[0]),2)
    return {'refresh_period_ns':refresh,'valid_actual_present_count':len(times),
            'observed_interval_rate_fps':rate,'ring_may_truncate':len(times)>=120}

def parse_mem(raw):
    pss = re.search(r'TOTAL PSS:\s*(\d+)',raw)
    rss = re.search(r'TOTAL RSS:\s*(\d+)',raw)
    result = {'pss_kib':int(pss.group(1)) if pss else None,
              'rss_kib':int(rss.group(1)) if rss else None}
    for k in ('Java Heap','Native Heap','Graphics','Private Other','System'):
        m = re.search(r'^\s*'+re.escape(k)+r':\s*(\d+)(?:\s+(\d+))?',raw,re.M)
        if m: result[k+' PSS KiB'] = int(m.group(1))
    return result

def ime_visibility(raw):
    # API35 InputMethodManagerService's current server-side visibility computer.
    # If the server's state isn't dumped, fail closed rather than BACK into the dialog.
    values=set(re.findall(r'\bmInputShown\s*=\s*(true|false)\b',raw))
    if values=={'true'}:return True
    if values=={'false'}:return False
    return None

def app_buffer_layer(listing):
    # API35's --list uses RequestedLayerState{<name> parentId=...}, while older
    # versions emit bare names. Exclude hex-prefixed window containers and input sinks.
    bare=re.escape(PKG+'/'+ACTIVITY)+r'#\d+'
    pattern=re.compile(r'(?:RequestedLayerState\{('+bare+r') parentId=\d+[^}]*\}|('+bare+r'))')
    names={m.group(1) or m.group(2) for line in listing.splitlines()
           if (m:=pattern.fullmatch(line.strip()))}
    return next(iter(names)) if len(names)==1 else None

def bounds(n):
    m = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]',n.get('bounds',''))
    if m:
        b = tuple(map(int,m.groups()))
        if b[2]>b[0] and b[3]>b[1]: return b
    return None

def center(b):
    return ((b[0]+b[2])//2,(b[1]+b[3])//2)

class Bench:
    def __init__(self, adb, path, label):
        self.adb,self.out,self.label = adb,path,label
        path.mkdir(parents=True,exist_ok=True)
        self.rows=[]
        self.memory=[]
        self.last_xml=''
        self.pid=None
    def cmd(self,*argv,binary=False,timeout=25):
        return subprocess.run([self.adb,*map(str,argv)],check=True,capture_output=True,
                              text=not binary,timeout=timeout).stdout
    def text(self,file,data):
        (self.out/file).write_text(data)
    def dump(self):
        self.cmd('shell','uiautomator','dump',XML,timeout=10)
        self.last_xml=self.cmd('shell','cat',XML)
        nodes=list(ET.fromstring(self.last_xml).iter('node'))
        if any(n.get('package')=='android' and "isn't responding" in n.get('text','') for n in nodes):
            titles=[n.get('text') for n in nodes if "isn't responding" in n.get('text','')]
            if titles==["Pixel Launcher isn't responding"]:
                b=next((bounds(n) for n in nodes if n.get('package')=='android' and n.get('resource-id')=='android:id/aerr_close' and n.get('text')=='Close app'),None)
                assert b, 'Verified external launcher ANR has no close button'
                self.text(f'external-launcher-anr-{time.monotonic_ns()}.xml',self.last_xml)
                self.tap(center(b))
                return []
            raise AssertionError(f'Unexpected ANR: {titles}')
        return nodes
    def find(self,label=None,*,prefix=False,owners=(PKG,),pred=None,timeout=25):
        deadline=time.monotonic()+timeout
        while time.monotonic()<deadline:
            try:
                nodes=self.dump()
                for n in nodes:
                    if n.get('package') not in owners or not bounds(n) or n.get('enabled')!='true':continue
                    if pred is not None:
                        if pred(n): return bounds(n)
                    elif any(n.get(s)==label or (prefix and n.get(s,'').startswith(label)) for s in ('text','content-desc')):
                        return bounds(n)
            except (subprocess.CalledProcessError,subprocess.TimeoutExpired,ET.ParseError):
                pass
            time.sleep(.15)
        raise AssertionError(f'UI target not found: {label or pred} [{self.label}]')
    def assert_absent(self,label,prefix=False):
        assert not any(n.get('package')==PKG and bounds(n) and
                       any(n.get(k)==label or (prefix and n.get(k,'').startswith(label)) for k in ('text','content-desc'))
                       for n in ET.fromstring(self.last_xml).iter('node')),f'Unexpected control {label}'
    def tap(self,pt):
        self.cmd('shell','input','tap',*pt)
    def goto(self,label=None,**kw):
        self.tap(center(self.find(label,**kw)))
    def dismiss_move_ime(self):
        # #26 actual screenshot showed the IME above Apply, even though the app's XML
        # incorrectly exposed Apply beneath it. The same route must use real input.
        self.find('Move clip')
        self.find(pred=lambda n:n.get('class')=='android.widget.EditText' and n.get('text')=='960')
        raw=self.cmd('shell','dumpsys','input_method')
        shown=ime_visibility(raw)
        self.text('move-before-ime-state.txt',raw)
        self.record_evidence('move-before-ime-dismiss')
        assert shown is not None,'Current IME visibility not verified; refusing to press Back'
        if shown:
            self.cmd('shell','input','keyevent','4')
        deadline=time.monotonic()+12
        hidden=0
        while time.monotonic()<deadline:
            raw=self.cmd('shell','dumpsys','input_method')
            hidden=hidden+1 if ime_visibility(raw) is False else 0
            if hidden>=2:break
            time.sleep(.25)
        self.text('move-after-ime-state.txt',raw)
        assert hidden>=2,'IME did not become persistently hidden'
        # Verify the BACK went to the IME (if it was shown), not the Move dialog.
        self.find('Move clip')
        self.find(pred=lambda n:n.get('class')=='android.widget.EditText' and n.get('text')=='960')
        apply=self.find('Apply')
        self.record_evidence('move-after-ime-dismiss')
        # Re-check immediately before input, and use only the newly resolved location.
        assert ime_visibility(self.cmd('shell','dumpsys','input_method')) is False,'IME returned before Apply'
        self.tap(center(apply))

    def record_evidence(self,tag):
        # OUTSIDE frame window. Capture actual screen and contemporaneous UI hierarchy.
        self.text(tag+'.xml',self.last_xml)
        (self.out/(tag+'.png')).write_bytes(self.cmd('exec-out','screencap','-p',binary=True))
    def assert_pid(self):
        actual=self.cmd('shell','pidof','-s',PKG).strip()
        assert actual==self.pid, f'App PID changed unexpectedly: {self.pid}->{actual}'
    def measure(self,tag,action,verify,geometry,delay=WAIT,surface_layer=None):
        self.assert_pid()
        self.cmd('shell','dumpsys','gfxinfo',PKG,'reset')
        a=time.monotonic()
        action()
        b=time.monotonic()
        time.sleep(delay)
        # Frame observation contains ONLY the physical input and fixed catch-up window:
        # no screenshot, hierarchy dump, accessibility wait or memory sampler.
        c=time.monotonic()
        raw=self.cmd('shell','dumpsys','gfxinfo',PKG,'framestats')
        self.text(tag+'-frames.txt',raw)
        assert re.search(r'Graphics info for pid '+self.pid+r' \['+re.escape(PKG)+r'\]',raw), 'gfxinfo process mismatch'
        entry=summarize_frames(raw)
        if surface_layer is not None:
            try:
                latency=self.cmd('shell','dumpsys SurfaceFlinger --latency '+shlex.quote(surface_layer))
                self.text(tag+'-surface-latency.txt',latency)
                entry['surface_layer']=surface_layer
                upper=re.search(r'\bUptime:\s*(\d+)\b',raw)
                end_ns=int(upper.group(1))*1_000_000 if upper else None
                entry['surface_presentations']=surface_presentations(latency,entry['reset_ns'],end_ns)
            except (subprocess.CalledProcessError,subprocess.TimeoutExpired):
                entry['surface_presentations']={'status':'unavailable'}
        entry.update({'tag':tag,'input_command_wall_ms':round((b-a)*1000,2),
                      'observation_host_wall_ms_before_dump':round((c-a)*1000,2),
                      'fixed_post_input_wait_s':delay,'physical_geometry':geometry})
        verification=verify()  # mandatory state change, outside measured window
        entry['verified_state']=verification
        self.assert_pid()
        self.rows.append(entry)
        self.record_evidence(tag)
        self.text('frames.json',json.dumps(self.rows,indent=2)+'\n')
        print(self.label,tag,entry,flush=True)
    def timed_tap(self,tag,label,verify,**kw):
        b=self.find(label,**kw);pt=center(b)
        self.measure(tag,lambda:self.tap(pt),verify,{'tap':pt,'target_bounds':b})
    def memory_sample(self,tag):
        self.assert_pid()
        raw=self.cmd('shell','dumpsys','meminfo',self.pid)
        self.text(tag+'-meminfo.txt',raw)
        assert self.pid in raw and PKG in raw,'meminfo process mismatch'
        entry=parse_mem(raw)
        assert entry['pss_kib'] is not None and entry['rss_kib'] is not None,'Missing app totals'
        entry.update({'tag':tag,'pid':int(self.pid),'host_monotonic_ns':time.monotonic_ns()})
        self.memory.append(entry)
        self.text('memory.json',json.dumps(self.memory,indent=2)+'\n')
    def storage(self,tag):
        paths=self.cmd('shell','pm','path',PKG)
        self.text(tag+'-pm-path.txt',paths)
        rows={}
        for line in paths.splitlines():
            if line.startswith('package:'):
                file=line[len('package:'):]
                try: rows[file]=int(self.cmd('shell','stat','-c','%s',file).strip())
                except (subprocess.CalledProcessError,ValueError):rows[file]=None
        assert rows, 'Installed code paths absent'
        # Nondebuggable app private storage may be inaccessible to adb shell.
        details={}
        for p in ('/data/user/0/'+PKG,'/data/user/0/'+PKG+'/cache','/data/user/0/'+PKG+'/files'):
            try: details[p]=self.cmd('shell','du','-sk',p).strip()
            except subprocess.CalledProcessError:details[p]='unavailable to shell'
        self.text(tag+'-storage.json',json.dumps({'installed_code_path_bytes':rows,'private_dir_du_kib':details},indent=2)+'\n')
    def downloads_picker_file(self,names):
        self.goto('Show roots',owners=DOCS)
        self.goto(owners=DOCS,pred=lambda n:n.get('text')=='Downloads' and (
            n.get('resource-id','').endswith(':id/title') or n.get('resource-id','').endswith(':id/root_title')))
        self.find(owners=DOCS,pred=lambda n:n.get('text')=='Downloads' and n.get('resource-id','').endswith(':id/breadcrumb_text'))
        # OS file grid: real matching filename/title, not arbitrary screen coordinates.
        return self.find(owners=DOCS,pred=lambda n:n.get('text') in names)
    def import_file(self):
        self.goto('Import MIDI',prefix=True)
        target=self.downloads_picker_file((NAME,NAME+'.mid'))
        def imported():
            self.arrangement()
            self.find('Track 1: Timing')
            self.find('Track 2: Control')
            return 'both named source tracks visible'
        self.measure('import-cold',lambda:self.tap(center(target)),imported,
                     {'tap':center(target),'file_bounds':target},delay=2.)
    def arrangement(self):
        self.find('Back to projects')
        self.find('MIDI arrangement.',prefix=True)
        return 'arrangement'
    def roll(self):
        self.find('Back to arrangement')
        self.find('Piano roll.',prefix=True)
        return 'piano-roll'
    def context(self,frac=0.15):
        a=self.find('MIDI arrangement.',prefix=True)
        row=self.find('Track 1: Timing')
        self.tap((round(a[0]+(a[2]-a[0])*frac),center(row)[1]))
        self.find('Edit')
    def option(self,label):
        self.goto('Velocity options')
        return self.find(label)
    def verify_velocity(self,expanded=None):
        v=self.find('Velocity lane.',prefix=True)
        r=self.find('Piano roll.',prefix=True)
        share=(v[3]-v[1])/((v[3]-v[1])+(r[3]-r[1]))
        if expanded is True: assert share>=.70, (v,r,share)
        if expanded is False: assert share<.70,(v,r,share)
        return {'velocity_bounds':v,'roll_bounds':r,'velocity_height_share':round(share,4)}
    def velocity_hidden(self):
        self.find('Swipe up to show velocity lane')
        self.assert_absent('Velocity lane.',prefix=True)
        return 'velocity hidden'
    def start_play(self,tag):
        def playing():
            self.find('Pause playback')
            return 'playing'
        self.timed_tap(tag,'Play project',playing)
    def steady_play(self,tag):
        self.find('Pause playback')
        def playing():
            self.find('Pause playback')
            return 'still playing'
        layer=None
        try:
            listing=self.cmd('shell','dumpsys','SurfaceFlinger','--list')
            self.text(tag+'-surface-layers.txt',listing)
            # Use an actual app buffer layer, never system bars/ActivityRecord/other task.
            layer=app_buffer_layer(listing)
        except (subprocess.CalledProcessError,subprocess.TimeoutExpired):pass
        self.measure(tag,lambda:None,playing,{'action':'already playing; no input'},delay=2.,surface_layer=layer)
    def stop(self):
        self.goto('Stop and rewind')
        self.find('Play project')
    def bank_status(self,name,tag):
        self.goto('Project actions')
        self.find(pred=lambda n:name in n.get('text','') or name in n.get('content-desc',''),timeout=40)
        self.record_evidence('bank-status-'+tag)
        self.cmd('shell','input','keyevent','4')
        self.find('New project')
    def bank_swap(self):
        # Distinct workload, after all dense MIDI timing/memory samples; no frame
        # measurement during high-frequency process RSS polling.
        self.memory_sample('sf2-before')
        self.goto('Project actions')
        self.goto('SoundFont',prefix=True)
        pt=center(self.downloads_picker_file((BANK_NAME,BANK_NAME.removesuffix('.sf2'))))
        poll=('for i in $(seq 1 64); do cat /proc/uptime; ps -p '+self.pid+
              ' -o PID,RSS; sleep 0.20; done')
        with (self.out/'sf2-rss-samples.txt').open('w') as trace:
            proc=subprocess.Popen([self.adb,'shell',poll],stdout=trace,stderr=subprocess.STDOUT,text=True)
            poll_status='complete'
            try:
                time.sleep(.4)
                self.tap(pt)
                self.find('New project')
                self.bank_status(BANK_NAME,'swapped')
                try:proc.wait(timeout=30)
                except subprocess.TimeoutExpired:poll_status='timed out (partial samples only)'
                if proc.poll() not in (None,0):poll_status='shell sampling unavailable'
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:proc.wait(timeout=5)
                    except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=5)
        values=[int(m.group(1)) for m in re.finditer(r'^\s*'+self.pid+
                r'\s+(\d+)\s*$',(self.out/'sf2-rss-samples.txt').read_text(),re.M) if int(m.group(1))>0]
        self.text('sf2-rss-summary.json',json.dumps({'samples':len(values),
            'max_observed_rss_kib':max(values) if values else None,
            'sampler_status':poll_status,
            'note':'ps samples only; may under-sample transient peak. None if shell cannot observe process RSS.'},indent=2)+'\n')
        time.sleep(2)
        self.memory_sample('sf2-settled')
        self.goto('Project actions');self.goto('Use included SoundFont')
        self.bank_status('General MIDI','restored')
        time.sleep(2)
        self.memory_sample('sf2-restored')
    def exercise(self,apk):
        # Each build fresh install, same physical emulator; no other device touched.
        try:self.cmd('uninstall',PKG,timeout=60)
        except subprocess.CalledProcessError:pass
        self.cmd('install',apk,timeout=80)
        self.text('package.txt',self.cmd('shell','dumpsys','package',PKG))
        self.cmd('shell','am','start','-W','-n',PKG+'/'+ACTIVITY)
        self.find('New project')
        self.pid=self.cmd('shell','pidof','-s',PKG).strip()
        assert self.pid.isdecimal()
        # Verify the same included bank really loaded, not just an empty dashboard.
        self.bank_status('General MIDI','initial')
        self.find('Import MIDI',prefix=True)
        time.sleep(2)
        self.memory_sample('idle-home')
        self.storage('before-import')
        self.import_file()
        self.record_evidence('imported-16384-fixture')
        time.sleep(2)
        self.memory_sample('loaded-arrangement')
        # One cold open after fresh import, then matched identical warm actions.
        for i in range(REPEATS+1):
            self.context()
            self.timed_tap(f'roll-open-{i}','Edit',self.roll)
            self.velocity_hidden()
            vx,vy=center(self.find('Swipe up to show velocity lane'))
            roll=self.find('Piano roll.',prefix=True)
            destination=(vx,vy-(roll[3]-roll[1])//2)
            self.measure(f'velocity-open-{i}',lambda:self.cmd('shell','input','swipe',vx,vy,*destination,280),
                         lambda:self.verify_velocity(False),{'swipe':[(vx,vy),destination],'duration_ms':280,'roll_bounds':roll})
            self.option('Expand velocity')
            self.timed_tap(f'velocity-expand-{i}','Expand velocity',lambda:self.verify_velocity(True))
            self.timed_tap(f'transport-hide-{i}','Hide transport',
                           lambda:(self.find('Show transport'),self.assert_absent('Play project'),self.verify_velocity(True))[-1])
            self.goto('Show transport')
            self.find('Play project')
            self.option('Restore velocity height')
            self.goto('Restore velocity height')
            self.verify_velocity(False)
            self.option('Hide velocity lane')
            self.timed_tap(f'velocity-hide-{i}','Hide velocity lane',self.velocity_hidden)
            if i==0:self.memory_sample('loaded-roll')
            self.timed_tap(f'roll-return-{i}','Back to arrangement',self.arrangement)
            if i>0:
                self.start_play(f'play-start-{i}')
                self.steady_play(f'playing-steady-{i}')
                if i==1:self.memory_sample('playing-arrangement')
                self.stop()
        # Create real nonzero clip projection; verify the arrangement source range
        # via the same physical context dialog both before and after the move.
        self.context()
        self.goto('Move clip')
        self.find(prefix=True,label='Timeline position: 0')
        def clip_range():
            text=next(n.get('text','') for n in ET.fromstring(self.last_xml).iter('node')
                      if n.get('package')==PKG and n.get('text','').startswith('Timeline position:'))
            match=re.fullmatch(r'Timeline position: (\d+)–(\d+) ticks',text)
            assert match,text
            return tuple(map(int,match.groups()))
        initial=clip_range()
        assert initial[0]==0 and initial[1]>=49128,('Dense clip range too short',initial)
        self.record_evidence('initial-dense-clip-range')
        field=self.find(pred=lambda n:n.get('class')=='android.widget.EditText')
        self.tap(center(field))
        self.cmd('shell','input','keycombination','KEYCODE_CTRL_LEFT','KEYCODE_A')
        self.cmd('shell','input','text','960')
        self.find(pred=lambda n:n.get('class')=='android.widget.EditText' and n.get('text')=='960')
        self.dismiss_move_ime()
        self.arrangement()
        # Closing/reopening ensures the exact edited snapshot is deserialized cold.
        self.goto('Back to projects');self.find('New project')
        self.find(NAME,prefix=True)
        time.sleep(1)
        self.memory_sample('after-edit-home')
        self.goto(NAME,prefix=True);self.arrangement()
        self.context(frac=.25);self.goto('Move clip')
        self.find(prefix=True,label='Timeline position: 960')
        moved=clip_range()
        assert moved==(960,initial[1]+960),('Unexpected persisted clip range',initial,moved)
        self.text('moved-clip-range.json',json.dumps({'original':initial,'reopened':moved},indent=2)+'\n')
        self.record_evidence('moved-clip-persisted')
        self.goto('Cancel');self.arrangement()
        self.start_play('changed-clip-reopened-play')
        self.steady_play('changed-clip-steady')
        self.stop()
        self.goto('Back to projects');self.find('New project')
        for i in range(REPEATS):
            self.goto(NAME,prefix=True);self.arrangement()
            self.goto('Back to projects');self.find('New project')
            time.sleep(1)
            self.memory_sample(f'after-home-cycle-{i+1}')
        self.storage('after-project')
        self.assert_pid()
        assert any(r['n']>0 for r in self.rows if r['tag'].startswith('velocity-expand-')), 'No frame samples for any velocity expansion'
        self.bank_swap()

def main():
    if os.environ.get('GITHUB_ACTIONS')!='true' or os.environ.get('ANDROID_SERIAL')!='emulator-5554':
        raise SystemExit('Only permitted on the disposable CI emulator.')
    adb,base,candidate,dest=sys.argv[1:]
    out=Path(dest);out.mkdir(parents=True,exist_ok=True)
    fixture=make_fixture()
    (out/(NAME+'.mid')).write_bytes(fixture)
    config={'fixture_sha256':sha(fixture),'fixture_bytes':len(fixture),'notes':16384,
            'tracks':2,'ppq':480,'order':['baseline20','candidate'],'repeat_count_warm':REPEATS,
            'baseline_commit':'d07aeb6eae6829ea932c2f763589779c543ff26b',
            'baseline_run':51868199278,'baseline_artifact':17880749808,
            'candidate_commit':'9a317bbdcf85c78b6923721a05274b65a7aedbd7',
            'candidate_run':51922948945,'candidate_artifact':17902971015,
            'harness_commit':os.environ.get('GITHUB_SHA'),
            'benchmark_run':os.environ.get('GITHUB_RUN_ID'),
            'limitations':'Fixed order, clean install each build; one CI emulator only; no physical handset, audio onset or pinch/multi-touch benchmark. First sample per action may be cold. A zero frame count is missing evidence, not a claim of speed.'}
    bank_hash=None
    for label,apk in [('baseline20',base),('candidate',candidate)]:
        path=Path(apk);digest=sha(path.read_bytes())
        assert digest==(BASE_SHA if label=='baseline20' else CANDIDATE_SHA),f'Unexpected APK digest for {label}'
        with zipfile.ZipFile(path) as z: bank=z.read(SF2_ASSET)
        bank_sha=sha(bank)
        if bank_hash is None:bank_hash=bank_sha
        assert bank_hash==bank_sha,'Different bundled SF2 assets invalidate matched workload'
        config[label]={'apk_sha256':digest,'apk_bytes':path.stat().st_size,'bundled_bank_sha256':bank_sha,'bundled_bank_bytes':len(bank)}
    padded=padded_soundfont(bank)
    # Keep the large padded bank OUT of the retained evidence artifact; hashes and
    # deterministic generator plus the original bundled bank make it reproducible.
    padded_path=out.parent/BANK_NAME
    padded_path.write_bytes(padded)
    config['separate_soundfont_swap']={'file':BANK_NAME,'bytes':len(padded),'sha256':sha(padded)}
    (out/'configuration.json').write_text(json.dumps(config,indent=2)+'\n')
    # Check note cardinality independently of the app via JDK reader. No Android build.
    source=Path(__file__).with_name('VerifyDenseFixture.java')
    verified=subprocess.run(['java',str(source),str(out/(NAME+'.mid'))],check=True,text=True,capture_output=True)
    (out/'fixture-independent-decode.txt').write_text(verified.stdout)
    def cmd(*args):return subprocess.run([adb,*args],check=True,capture_output=True,text=True,timeout=60).stdout
    assert cmd('get-state').strip()=='device'
    assert any(cmd('shell','getprop',key).strip()=='1' for key in ('ro.kernel.qemu','ro.boot.qemu'))
    (out/'device.txt').write_text(cmd('shell','getprop','ro.build.fingerprint')+
        cmd('shell','wm','size')+cmd('shell','wm','density')+cmd('shell','dumpsys','display'))
    cmd('push',str(out/(NAME+'.mid')),REMOTE)
    cmd('shell','am','broadcast','-a','android.intent.action.MEDIA_SCANNER_SCAN_FILE','-d','file://'+REMOTE)
    cmd('push',str(padded_path),BANK_REMOTE)
    cmd('shell','am','broadcast','-a','android.intent.action.MEDIA_SCANNER_SCAN_FILE','-d','file://'+BANK_REMOTE)
    padded_path.unlink()
    for label,apk in [('baseline20',base),('candidate',candidate)]:
        b=Bench(adb,out/label,label)
        try:b.exercise(apk)
        except BaseException:
            try:b.dump();b.record_evidence('failure')
            except Exception:pass
            raise
    baseline=json.loads((out/'baseline20'/'frames.json').read_text())
    current=json.loads((out/'candidate'/'frames.json').read_text())
    assert [r['tag'] for r in baseline]==[r['tag'] for r in current], 'Different action sets'
    compared=[]
    for old,new in zip(baseline,current):
        compared.append({'tag':old['tag'],'same_pixel_geometry':old['physical_geometry']==new['physical_geometry'],
                         'baseline_geometry':old['physical_geometry'],'candidate_geometry':new['physical_geometry'],
                         'baseline_verified_state':old['verified_state'],'candidate_verified_state':new['verified_state'],
                         'baseline_n':old['n'],'candidate_n':new['n']})
    (out/'matched-geometry.json').write_text(json.dumps(compared,indent=2)+'\n')
    print('Matched minified benchmark complete; exact action states, raw frames, geometry comparison, app PSS/RSS and installed storage archived.',flush=True)

if __name__=='__main__': main()
