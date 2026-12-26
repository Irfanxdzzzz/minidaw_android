"""Imported by the minified smoke only on its isolated CI emulator (no app test hooks)."""
import hashlib
import json
import pathlib
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

def run(command, bounds, node, tap, evidence, out, package, device_xml):
    """Two CreateDocument exports from the same edited project; only second loses its PID."""
    stamp = uuid.uuid4().hex[:14]
    old_pid = command('shell','pidof','-s',package).strip()
    assert old_pid.isdecimal(), 'No MiniDAW PID before picker test'

    def tree():
        command('shell','uiautomator','dump',device_xml,timeout=10)
        return list(ET.fromstring(command('shell','cat',device_xml)).iter('node'))

    def center(n):
        m = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]',n.get('bounds',''))
        if m:
            l,t,r,b=map(int,m.groups())
            if r>l and b>t: return str((l+r)//2),str((t+b)//2)
        return None

    def os_nodes():
        return [n for n in tree() if n.get('package') in ('com.google.android.documentsui','com.android.documentsui')]

    def os_control(check, caption, timeout=20):
        deadline=time.monotonic()+timeout
        last=[]
        while time.monotonic()<deadline:
            try:
                last=os_nodes()
                hit=next((n for n in last if check(n) and center(n) and n.get('enabled')=='true'),None)
                if hit is not None: return hit
            except (subprocess.CalledProcessError,subprocess.TimeoutExpired,ET.ParseError):
                pass
            time.sleep(.2)
        try:
            (out/'export-picker-last-os-ui.xml').write_text(command('shell','cat',device_xml))
            evidence('export-picker-locator-failure')
        except (OSError, subprocess.SubprocessError): pass
        raise AssertionError(f'DocumentsUI: {caption} unavailable: {[(n.get("resource-id"),n.get("text"),n.get("content-desc")) for n in last][:75]}')

    def click(n): command('shell','input','tap',*center(n))
    def name_field(n): return n.get('class')=='android.widget.EditText'
    def pid():
        try: return command('shell','pidof','-s',package).strip()
        except subprocess.CalledProcessError: return ''
    def await_pid(pred, label):
        for _ in range(80):
            p=pid()
            if pred(p): return p
            time.sleep(.2)
        raise AssertionError(f'{label}; MiniDAW PID={pid()}')

    def save(label, kill_process):
        name=f'MiniDAW-Picker-{stamp}-{label}.mid'
        tap('Project menu')
        command('shell','input','tap',*(str(x) for x in node('Export MIDI',prefix=True)))
        field=os_control(name_field,'editable filename')
        # Resolve the known DocumentsUI Downloads root. Do not touch any unrelated file.
        click(os_control(lambda n: n.get('content-desc','').lower() in
                         ('show roots','open navigation drawer','show navigation drawer'),
                         'navigation drawer'))
        # Roots carry a title TextView; the toolbar's location label is not a root.
        download_hits=[n for n in os_nodes() if n.get('text')=='Downloads' and center(n)]
        # Some module versions expose no resource-id on their lone row title.
        if len(download_hits)==1: click(download_hits[0])
        else:
            click(os_control(lambda n:n.get('text')=='Downloads' and (
                n.get('resource-id','').endswith(':id/title') or n.get('resource-id','').endswith(':id/root_title')),
                'Downloads root row'))
        field=os_control(name_field,'download filename')
        # The exported document name is fixture-owned; never replace an existing user file.
        click(field)
        command('shell','input','keycombination','KEYCODE_CTRL_LEFT','KEYCODE_A')
        command('shell','input','text',name)
        os_control(lambda n:name_field(n) and n.get('text')==name,'verified export name')
        save_button=lambda n:(n.get('text','').strip().upper()=='SAVE' or
                              n.get('content-desc','').strip().upper()=='SAVE' or
                              n.get('resource-id','').endswith(':id/button_save'))
        os_control(save_button,'Save button')
        if kill_process:
            # PID must actually disappear with DocumentsUI still the foreground surface.
            # am kill (not force-stop) keeps the task, ActivityResult and destination permission.
            assert pid()==old_pid, 'Baseline process unexpectedly changed before intervention'
            evidence('export-picker-before-process-death')
            activity_dump=command('shell','dumpsys','activity','activities')
            resumed=[line.strip() for line in activity_dump.splitlines() if 'topResumedActivity=' in line or 'mResumedActivity:' in line]
            (out/'export-picker-foreground.txt').write_text('\n'.join(resumed)+'\n')
            assert any('.documentsui/' in line for line in resumed), 'Expected foreground system document picker: '+str(resumed)
            command('shell','am','kill','--user','current',package)
            await_pid(lambda p:not p, 'Background app process did not die')
            os_control(lambda n:name_field(n) and n.get('text')==name,'picker still alive after background process death')
        click(os_control(save_button,'Save after intervention'))
        # Wait for actual new process and complete written SMF, not just a picker transition.
        new_pid=await_pid(lambda p:p.isdecimal() and (not kill_process or p!=old_pid),'Result did not launch expected process')
        path=f'/sdcard/Download/{name}'
        end=time.monotonic()+35
        while time.monotonic()<end:
            try:
                data=command('exec-out','cat',path,binary=True)
                if len(data)>=22 and data[:4]==b'MThd' and int.from_bytes(data[4:8],'big')==6:
                    tracks=int.from_bytes(data[10:12],'big');pos=14
                    for _ in range(tracks):
                        if data[pos:pos+4]!=b'MTrk' or pos+8>len(data): break
                        pos+=8+int.from_bytes(data[pos+4:pos+8],'big')
                    else:
                        if tracks and pos==len(data):break
            except subprocess.CalledProcessError: pass
            time.sleep(.25)
        else: raise AssertionError(f'No complete MIDI header at chosen Downloads path after result: {name}')
        dest=out/f'picker-{label}.mid'
        dest.write_bytes(data)
        return dest,new_pid

    # Existing R8 smoke already returned to the home screen and saved one synthetic note.
    command('shell','input','tap',*(str(x) for x in node('Untitled',prefix=True)))
    node('Back to projects')
    reference,_=save('normal',False)
    node('Back to projects')
    recovered,new_pid=save('recovered',True)
    node('New project')   # cold model starts at Home, must nevertheless handle restored result
    evidence('export-after-real-process-restart')
    assert reference.read_bytes()==recovered.read_bytes(), 'Process death changed exported SMF bytes'
    # Independent JDK reader, not the app's encoder/decoder.
    oracle=pathlib.Path(__file__).with_name('VerifyPickerMidi.java')
    parsed=subprocess.run(['java',str(oracle),str(reference),str(recovered)],check=True,capture_output=True,text=True)
    result={'old_pid':int(old_pid),'new_pid':int(new_pid),'bytes':recovered.stat().st_size,
            'sha256':hashlib.sha256(recovered.read_bytes()).hexdigest(),'independent_decode':parsed.stdout.strip()}
    (out/'export-picker-process-result.json').write_text(json.dumps(result,indent=2)+'\n')
    print('Actual CreateDocument result survived background process death:',result,flush=True)
