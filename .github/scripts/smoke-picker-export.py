"""Imported by the minified smoke only on its isolated CI emulator (no app test hooks)."""
import hashlib
import io
import wave
import json
import pathlib
import re
import shlex
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

def run(command, bounds, node, tap, evidence, out, package, device_xml):
    """Open actual DocumentsUI; verify normal MIDI and recovered MIDI and WAV after process death."""
    stamp = uuid.uuid4().hex[:14]
    old_pid = command('shell','pidof','-s',package).strip()
    assert old_pid.isdecimal(), 'No MiniDAW PID before picker test'

    def tree():
        # uiautomator may return without writing a new hierarchy when it cannot idle.
        # Remove only this synthetic CI scratch file so a stale tree cannot drive input.
        command('shell','rm','-f',device_xml)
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

    def capture_state(label):
        evidence(label)
        # Refresh the tree rather than saving a stale pre-Save DocumentsUI hierarchy.
        try:
            tree()
            (out / f'{label}.xml').write_text(command('shell','cat',device_xml))
        except (subprocess.CalledProcessError,subprocess.TimeoutExpired,ET.ParseError):
            pass

    def ime_shown(label):
        raw=command('shell','dumpsys','input_method')
        (out/f'export-picker-{label}-ime.txt').write_text(raw)
        flags=set(re.findall(r'\bmInputShown\s*=\s*(true|false)\b',raw))
        if flags=={'true'}:return True
        if flags=={'false'}:return False
        return None

    def await_hidden_ime(label):
        deadline=time.monotonic()+12
        hidden=0
        while time.monotonic()<deadline:
            hidden=hidden+1 if ime_shown(label) is False else 0
            if hidden>=2:return
            time.sleep(.25)
        raise AssertionError('DocumentsUI IME not verified hidden')

    def verify_destination(name):
        os_control(lambda n:name_field(n) and n.get('text')==name,'exact export name retained')
        os_control(lambda n:n.get('text')=='Downloads' and
                   n.get('resource-id','').endswith(':id/breadcrumb_text'), 'Downloads breadcrumb retained')

    def dismiss_filename_ime(name,label):
        # #27: landscape Gboard fullscreen extracted editor completely covered Save
        # although uiautomator exposed its old location. Never tap through the keyboard.
        # Extract-mode Gboard may obscure *all* DocumentsUI semantics, not just Save.
        # Do not require the underlying filename or breadcrumb until the IME is hidden.
        shown=ime_shown(label+'-before-dismiss')
        capture_state('export-picker-'+label+'-before-ime-dismiss')
        assert shown is not None,'Current IME visibility unknown; refusing to press Back'
        # Screenshot/tree capture can take time. Use the actual state immediately before Back.
        shown=ime_shown(label+'-at-dismiss')
        assert shown is not None,'Current IME visibility unknown before Back'
        if shown:
            command('shell','input','keyevent','4')
        await_hidden_ime(label+'-after-dismiss')
        # BACK must dismiss the IME only, not cancel or rename the real document.
        verify_destination(name)
        capture_state('export-picker-'+label+'-after-ime-dismiss')

    def foreground_picker(label):
        activity_dump=command('shell','dumpsys','activity','activities')
        resumed=[line.strip() for line in activity_dump.splitlines()
                 if 'topResumedActivity=' in line or 'mResumedActivity:' in line]
        (out/f'export-picker-{label}-foreground.txt').write_text('\n'.join(resumed)+'\n')
        assert any('.documentsui/' in line for line in resumed), 'Expected foreground system document picker: '+str(resumed)
        return resumed

    def matching_download_names(stem):
        # Diagnostics only: the test must never accept a renamed .rtx or wrong file.
        # Read names from the disposable emulator, retain only fixture-owned matches.
        try:
            return [n for n in command('shell','ls','-1','/sdcard/Download').splitlines()
                    if n.startswith(stem)]
        except (subprocess.CalledProcessError,subprocess.TimeoutExpired):
            return []

    def media_metadata(stem, label):
        # Some providers restrict shell visibility; record that explicitly instead of
        # using MediaStore rows as a substitute for the required file on disk.
        where=shlex.quote("_display_name LIKE '"+stem+"%'")
        query=('content query --uri content://media/external/downloads '
               '--projection _display_name:mime_type:_data:_size --where '+where)
        try:
            value=command('shell',query)
        except (subprocess.CalledProcessError,subprocess.TimeoutExpired) as exc:
            value='Metadata unavailable: '+str(exc)
        (out/f'picker-{label}-media.txt').write_text(value+'\n')
        return value

    def save(label, kill_process, ext="mid", untouched_default=False):
        prior_pid=pid()
        assert prior_pid.isdecimal()
        stem='Untitled' if untouched_default else f'MiniDAW-Picker-{stamp}-{label}'
        name=f'{stem}.{ext}'
        assert not matching_download_names(stem), 'Unexpected existing synthetic export destination'
        tap('Project menu')
        command('shell','input','tap',*(str(x) for x in node('Export WAV' if ext=='wav' else 'Export MIDI',prefix=True)))
        field=os_control(name_field,'editable filename')
        if untouched_default:
            assert field.get('text')==name, ('Invalid original suggested title',field.get('text'),name)
            capture_state('untouched-project-native-suggested-filename')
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
        os_control(lambda n:n.get('text')=='Downloads' and
                   n.get('resource-id','').endswith(':id/breadcrumb_text'), 'Downloads breadcrumb')
        # The exported document name is fixture-owned; never replace an existing user file.
        if untouched_default:
            assert field.get('text')==name, ('Suggested filename changed navigating to Downloads',field.get('text'))
        else:
            click(field)
            command('shell','input','keycombination','KEYCODE_CTRL_LEFT','KEYCODE_A')
            command('shell','input','text',name)
        save_button=lambda n:(n.get('text','').strip().upper()=='SAVE' or
                              n.get('content-desc','').strip().upper()=='SAVE' or
                              n.get('resource-id','').endswith(':id/button_save'))
        dismiss_filename_ime(name,label)
        os_control(save_button,'unobscured Save button')
        resumed=foreground_picker(label+'-before-save')
        assert pid()==prior_pid, 'Baseline process unexpectedly changed before Save'
        if kill_process:
            # PID must actually disappear with DocumentsUI still the foreground surface.
            # am kill (not force-stop) keeps the task, ActivityResult and destination permission.
            evidence('export-picker-before-process-death')
            (out/'export-picker-foreground.txt').write_text('\n'.join(resumed)+'\n')
            command('shell','am','kill','--user','current',package)
            await_pid(lambda p:not p, 'Background app process did not die')
            verify_destination(name)
            await_hidden_ime(label+'-after-death')
            foreground_picker(label+'-after-death')
        capture_state(f'export-picker-{label}-destination')
        verify_destination(name)
        save=os_control(save_button,'fresh Save after intervention')
        assert ime_shown(label+'-immediately-before-save') is False,'Keyboard returned before Save'
        if kill_process:
            assert not pid(),'App process restarted before actual system Save'
        click(save)
        # Wait for the launcher result surface, then the complete written SMF.
        # A still-visible OS picker or unexpected process replacement is not success.
        try:
            new_pid=await_pid(lambda p:p.isdecimal() and
                              ((p!=prior_pid) if kill_process else (p==prior_pid)),
                              'Result did not launch expected process')
            if kill_process:
                node('New project')
            else:
                node('MIDI arrangement.', prefix=True)
        except AssertionError:
            capture_state(f'export-picker-{label}-result-failure')
            media_metadata(stem,label)
            (out/f'picker-{label}-filenames.json').write_text(json.dumps({
                'required': name,'observed':matching_download_names(stem)},indent=2)+'\n')
            raise
        capture_state(f'export-picker-{label}-returned')
        path=f'/sdcard/Download/{name}'
        end=time.monotonic()+35
        while time.monotonic()<end:
            try:
                data=command('exec-out','cat',path,binary=True)
                if ext=='wav' and len(data)>=48 and data[:4]==b'RIFF' and data[8:12]==b'WAVE' and int.from_bytes(data[4:8],'little')+8==len(data):
                    with wave.open(io.BytesIO(data),'rb') as audio:
                        assert (audio.getnchannels(),audio.getsampwidth(),audio.getframerate())==(2,2,48000)
                        frames=audio.getnframes()
                        pcm=audio.readframes(frames)
                        assert len(pcm)==frames*4 and any(pcm), 'WAV did not preserve the edited note'
                    break
                if ext=='mid' and len(data)>=22 and data[:4]==b'MThd' and int.from_bytes(data[4:8],'big')==6:
                    tracks=int.from_bytes(data[10:12],'big');pos=14
                    for _ in range(tracks):
                        if data[pos:pos+4]!=b'MTrk' or pos+8>len(data): break
                        pos+=8+int.from_bytes(data[pos+4:pos+8],'big')
                    else:
                        if tracks and pos==len(data):break
            except subprocess.CalledProcessError: pass
            time.sleep(.25)
        else:
            capture_state(f'export-picker-{label}-incomplete')
            observed=matching_download_names(stem)
            media_metadata(stem,label)
            (out/f'picker-{label}-filenames.json').write_text(json.dumps({
                'required': name,'observed':observed},indent=2)+'\n')
            raise AssertionError(f'No complete {ext} at exact Downloads path: {name}; matching names: {observed}')
        observed=matching_download_names(stem)
        metadata=media_metadata(stem,label)
        if ext=="mid":
            # Native local Downloads provider must classify every MIDI output,
            # untouched, renamed, recovered and reimported, not merely save bytes.
            deadline=time.monotonic()+10
            while time.monotonic()<deadline and f'_display_name={name}, mime_type=audio/midi,' not in metadata:
                time.sleep(.25)
                metadata=media_metadata(stem,label)
            assert f'_display_name={name}, mime_type=audio/midi,' in metadata,metadata
        assert observed==[name], f'Unexpected destination filenames: {observed}; wanted {name}'
        (out/f'picker-{label}-filenames.json').write_text(json.dumps({
            'required':name,'observed':observed,'bytes':len(data)},indent=2)+'\n')
        dest=out/f'picker-{label}.{ext}'
        dest.write_bytes(data)
        return dest,new_pid

    # Existing R8 smoke already returned to the home screen and saved one synthetic note.
    command('shell','input','tap',*(str(x) for x in node('Untitled',prefix=True)))
    node('MIDI arrangement.', prefix=True)
    untouched,_=save('untouched-default',False,untouched_default=True)
    node('MIDI arrangement.', prefix=True)
    reference,_=save('normal',False)
    assert untouched.read_bytes()==reference.read_bytes(), 'Untouched default filename produced different SMF bytes than manually renamed output'
    node('MIDI arrangement.', prefix=True)
    recovered,new_pid=save('recovered',True)
    node('New project')   # cold model starts at Home, must nevertheless handle restored result
    evidence('export-after-real-process-restart')
    assert reference.read_bytes()==recovered.read_bytes(), 'Process death changed exported SMF bytes'
    # Independent JDK reader, not the app's encoder/decoder.
    oracle=pathlib.Path(__file__).with_name('VerifyPickerMidi.java')
    parsed=subprocess.run(['java',str(oracle),str(untouched),str(reference),str(recovered)],check=True,capture_output=True,text=True)
    result={'old_pid':int(old_pid),'new_pid':int(new_pid),'bytes':recovered.stat().st_size,
            'sha256':hashlib.sha256(recovered.read_bytes()).hexdigest(),'independent_decode':parsed.stdout.strip()}
    (out/'export-picker-process-result.json').write_text(json.dumps(result,indent=2)+'\n')
    print('Actual CreateDocument result survived background process death:',result,flush=True)

    command('shell','input','tap',*(str(x) for x in node('Untitled',prefix=True)))
    node('MIDI arrangement.', prefix=True)
    wav,restored_pid=save('wav-recovered',True,'wav')
    node('New project')
    print('Actual CreateDocument WAV survived background process death:',wav.stat().st_size,'bytes; restored PID',restored_pid,flush=True)

    # Actual minified app importer must accept the untouched .mid through the
    # real file-type-filtered OpenDocument picker, without any filesystem rename.
    command('shell','input','tap',*(str(x) for x in node('Import MIDI',prefix=True)))
    click(os_control(lambda n:n.get('content-desc','').lower() in
        ('show roots','open navigation drawer','show navigation drawer'),'import navigation drawer'))
    download_hits=[n for n in os_nodes() if n.get('text')=='Downloads' and center(n)]
    if len(download_hits)==1:click(download_hits[0])
    else:click(os_control(lambda n:n.get('text')=='Downloads' and
        (n.get('resource-id','').endswith(':id/title') or n.get('resource-id','').endswith(':id/root_title')),'import Downloads'))
    item=os_control(lambda n:n.get('text') in ('Untitled.mid','Untitled') and
        n.get('resource-id','').endswith(':id/title'),'exact untouched exported file')
    capture_state('untouched-default-import-picker')
    click(item)
    node('MIDI arrangement.',prefix=True)
    node('Track 1: Piano')
    evidence('untouched-default-reimported-arrangement')
    roundtrip,_=save('untouched-import-roundtrip',False)
    parsed=subprocess.run(['java',str(oracle),str(untouched),str(roundtrip)],check=True,capture_output=True,text=True)
    records=parsed.stdout.strip().splitlines()
    assert len(records)==2 and records[0]==records[1], ('Reimported note properties differ',records)
    (out/'untouched-default-roundtrip.json').write_text(json.dumps({
        'name':'Untitled.mid','same_default_vs_renamed_smf':True,'native_midi_mime':True,
        'actual_filtered_open_document_reimport': True,'independent_decode':records},indent=2)+'\n')
