"""Black-box smoke of the actual minified APK on CI's clean synthetic emulator."""
import os
import runpy
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

adb, apk, output = sys.argv[1:]
out = pathlib.Path(output)
package = 'game.papiano.midieditor.perf'
activity = 'game.papiano.midieditor.MainActivity'
device_xml = '/data/local/tmp/minidaw-ui.xml'

def command(*args, binary=False, timeout=20):
    return subprocess.run([adb, *args], check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout, text=not binary).stdout

def bounds(label, prefix=False, wait=25):
    deadline = time.monotonic() + wait
    while time.monotonic() < deadline:
        try:
            # A failed dump can otherwise leave the preceding route's XML behind.
            command('shell', 'rm', '-f', device_xml)
            command('shell', 'uiautomator', 'dump', device_xml, timeout=9)
            xml = command('shell', 'cat', device_xml)
            root = ET.fromstring(xml)
            # A fresh Android image may still display its system immersive tutorial.
            # Acknowledge only this exact OS-owned prompt, never an app dialog.
            nodes = list(root.iter('node'))
            fullscreen_tip = any(n.get('package') == 'android' and
                                 n.get('text') == 'Viewing full screen' for n in nodes)
            if fullscreen_tip:
                button = next((n for n in nodes if n.get('package') == 'android' and
                               n.get('text') == 'Got it' and n.get('clickable') == 'true'), None)
                if button is not None:
                    bounds = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', button.get('bounds', ''))
                    if bounds is not None:
                        l,t,r,b = map(int,bounds.groups())
                        if l<r and t<b:
                            command('shell','input','tap',str((l+r)//2),str((t+b)//2))
                            print('Acknowledged OS fullscreen tutorial')
                            time.sleep(.35)
                            continue
            # CI9 archived the exact external Android Pixel Launcher ANR before
            # the app's first gesture and again on launch. Close ONLY this known
            # unrelated process dialog, capture its evidence and continue waiting
            # for the actual MiniDAW node. An app ANR is a failure, not dismissed.
            android_titles = [n.get('text','') for n in nodes if n.get('package')=='android'
                              and n.get('resource-id')=='android:id/alertTitle']
            for title in android_titles:
                if "isn't responding" in title and title != "Pixel Launcher isn't responding":
                    raise AssertionError(f"Unexpected Android ANR: {title}")
            if "Pixel Launcher isn't responding" in android_titles:
                button = next((n for n in nodes if n.get('package')=='android'
                               and n.get('resource-id')=='android:id/aerr_close'
                               and n.get('text')=='Close app' and n.get('clickable')=='true'),None)
                if button is None:
                    raise AssertionError("Exact Pixel Launcher ANR title found but Close app unavailable")
                bounds = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]',button.get('bounds',''))
                if bounds is None:
                    raise AssertionError("Invalid launcher ANR close button bounds")
                l,t,r,b=map(int,bounds.groups())
                if l>=r or t>=b:
                    raise AssertionError("Unavailable launcher ANR close button")
                file_tag=f"external-pixel-launcher-anr-{time.monotonic_ns()}"
                evidence(file_tag)
                (out / f'{file_tag}.xml').write_text(xml)
                command('shell','input','tap',str((l+r)//2),str((t+b)//2))
                print('Closed exact external Pixel Launcher ANR; waiting for real MiniDAW node')
                time.sleep(.35)
                continue
            for item in nodes:
                if item.get('package') != package:
                    continue
                for attr in ('content-desc', 'text'):
                    value = item.get(attr, '')
                    if value == label or prefix and value.startswith(label):
                        a = re.fullmatch(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', item.get('bounds', ''))
                        if a is not None:
                            l, t, r, b = map(int, a.groups())
                            if l < r and t < b:
                                return l, t, r, b
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ET.ParseError):
            pass  # e.g. transient system animation or orientation; bounded retry
        time.sleep(.25)
    raise AssertionError(f'{label!r} not visible and actionable in the minified package')

def node(label, prefix=False, wait=25):
    l, t, r, b = bounds(label, prefix, wait)
    return (l+r)//2, (t+b)//2

def tap(label):
    x, y = node(label)
    command('shell', 'input', 'tap', str(x), str(y))

def evidence(label):
    (out / f'{label}.png').write_bytes(command('exec-out', 'screencap', '-p', binary=True))

if not os.environ.get('GITHUB_ACTIONS') or os.environ.get('ANDROID_SERIAL') != 'emulator-5554':
    sys.exit('This smoke creates a synthetic project only on the disposable CI emulator.')
try:
    command('install', '-r', apk, timeout=70)
    command('shell', 'am', 'start', '-W', '-n', package + '/' + activity)
    node('New project')
    node('Import MIDI', prefix=True)
    tap('New project')
    tap('Create')
    node('MIDI arrangement.', prefix=True)
    # A new 4/4 project displays 8 bars. Set the mark on bar 3, add directly,
    # then enter by touching the middle of that one-bar clip (not the track label).
    l, t, r, b = bounds('Timeline ruler.', prefix=True)
    grid_x = l + (r-l)//4 + 1  # inside the bar 3 downbeat cell despite pixel rounding
    command('shell','input','tap',str(grid_x),str((t+b)//2))
    tap('Add clip to Piano')
    node('MIDI arrangement.', prefix=True)  # direct insertion must leave us on the arrangement
    l, t, r, b = bounds('MIDI arrangement.', prefix=True)
    _, y = node('Track 1:', prefix=True)
    arrangement_width = r-l
    clip_midpoint_offset = arrangement_width*5//16
    x = l + clip_midpoint_offset  # middle of bar 3, not its resize handles
    evidence('performance-apk-direct-grid-clip')
    # Choose the clip physically. Edit appears only over a real clip, not empty grid.
    # Connected suites separately inject true double-taps with a single timed gesture.
    command('shell','input','tap',str(x),str(y))
    tap('Edit')
    node('Piano roll.', prefix=True)
    command('shell', 'dumpsys', 'gfxinfo', package, 'reset')
    # Use the physical pitch-rail bottom grip, not a semantics click/test backdoor.
    vx, vy = node('Swipe up to show velocity lane')
    _, roll_top, _, roll_bottom = bounds('Piano roll.', prefix=True)
    command('shell','input','swipe',str(vx),str(vy),str(vx),str(vy-(roll_bottom-roll_top)//2),'280')
    node('Velocity lane.', prefix=True)
    tap('Velocity options')
    tap('Expand velocity')
    node('Velocity lane.', prefix=True)
    node('Piano roll.', prefix=True)
    evidence('performance-apk-expanded-velocity')
    node('Play project')
    tap('Velocity options')
    tap('Restore velocity height')
    (out / 'performance-apk-gfxinfo.txt').write_text(command('shell', 'dumpsys', 'gfxinfo', package))
    # After all original performance samples, make the saved project identifiable by a
    # real piano-roll note in bar 3; the independent file oracle rejects an empty/default MIDI.
    pl,pt,pr,pb=bounds('Piano roll.',prefix=True)
    # Before opening the clip we measured the actual eight-bar ruler. The roll
    # inherits its pixels/tick, but not its left rail. This project's viewport
    # starts at project tick zero; bar 3 occupies [1/4,3/8) of the measured width.
    _,_,gutter_right,_=bounds('Velocity options')
    x_start=gutter_right+arrangement_width/4
    x_end=gutter_right+arrangement_width*3/8
    insert_x=gutter_right+clip_midpoint_offset
    assert pl<gutter_right<x_start<insert_x<x_end<pr, (pl,pr,gutter_right,x_start,insert_x,x_end)
    print(f'Physical one-note touch: roll {pl}..{pr}, measured bar 3 {x_start:.1f}..{x_end:.1f}, tap {insert_x}')
    command('shell','input','tap',str(insert_x),str((pt+pb)//2))
    evidence('performance-apk-bar3-note-tap')
    # No app Back button remains. Use real Android Back exactly once per
    # level, proving each selected route before another input. Do not retry
    # Back blindly: that could hide a gesture/navigation regression or exit
    # the app if the initial route was not the expected one.
    node('Piano roll.', prefix=True)
    command('shell', 'input', 'keyevent', 'KEYCODE_BACK')
    node('MIDI arrangement.', prefix=True)
    node('Track 1:', prefix=True)
    command('shell', 'input', 'keyevent', 'KEYCODE_BACK')
    node('New project')
    node('Untitled', prefix=True)
    print('Minified performance APK: launcher → create → arrangement → track → roll → expanded/restored velocity → system Back → home OK')
    picker = runpy.run_path(str(pathlib.Path(__file__).with_name('smoke-picker-export.py')))
    picker['run'](command,bounds,node,tap,evidence,out,package,device_xml)
except BaseException:
    try:
        evidence('performance-apk-failure')
        (out / 'performance-last-ui.xml').write_text(command('shell', 'cat', device_xml))
    finally:
        raise
