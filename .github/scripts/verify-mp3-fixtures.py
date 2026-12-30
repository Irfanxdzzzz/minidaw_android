"""Independent FFmpeg decode of the files produced by the Android SoundFont/MP3 fixture test."""
import array, json, math, pathlib, subprocess, sys
directory=pathlib.Path(sys.argv[1])
def decode(name):
    path=directory/(name+".mp3")
    result=json.loads(subprocess.check_output(["ffprobe","-v","error","-show_streams","-of","json",str(path)]))["streams"]
    assert len(result)==1
    stream=result[0]
    assert (stream["codec_name"],stream["channels"],int(stream["sample_rate"]),int(stream["bit_rate"]))==("mp3",2,48000,192000), stream
    assert 2.5<=float(stream["duration"])<=2.59,(name,stream["duration"])
    raw=subprocess.check_output(["ffmpeg","-nostdin","-v","error","-i",str(path),"-ac","1","-f","s16le","-"])
    samples=array.array("h"); samples.frombytes(raw)
    if sys.byteorder!="little": samples.byteswap()
    return samples
def rms(x,start,end):
    data=x[int(start*48000):int(end*48000)]
    return math.sqrt(sum(float(s)*s for s in data)/len(data))
files={n:decode(n) for n in ("dry","pedal","mute","volume","quiet","strings","shift")}
dry=files["dry"]
assert rms(dry,.0,.48)<2 and rms(dry,.55,.7)>90
assert rms(files["shift"],.5,.98)<2 and rms(files["shift"],1.05,1.2)>90 # after the BPM change
assert max(map(abs,files["mute"]))<=1 and max(map(abs,files["volume"]))<=1
assert rms(files["quiet"],.55,.7)<rms(dry,.55,.7)*.6
assert rms(files["pedal"],1.0,1.3)>max(30,3*rms(dry,1.0,1.3))
a=files["strings"][27000:31000]; b=dry[27000:31000]
corr=sum(float(x)*y for x,y in zip(a,b))/(math.sqrt(sum(float(x)*x for x in a)*sum(float(y)*y for y in b)) or 1)
assert abs(corr)<.9,corr
print("PASS: 7 actual SF2/MP3 fixtures: 48kHz stereo/192kbps, duration, tempo, program timbre, CC7, velocity, CC64, mute")
