"""Independent FFmpeg decode of the files produced by the Android SoundFont fixture test."""
import array, json, math, pathlib, struct, subprocess, sys
directory=pathlib.Path(sys.argv[1])
fmt=sys.argv[2] if len(sys.argv)>2 else "mp3"
assert fmt in ("mp3","wav")
def decode(name):
    path=directory/(name+"."+fmt)
    result=json.loads(subprocess.check_output(["ffprobe","-v","error","-show_streams","-of","json",str(path)]))["streams"]
    assert len(result)==1
    stream=result[0]
    assert (stream["codec_name"],stream["channels"],int(stream["sample_rate"]),int(stream["bit_rate"]))==(("mp3",2,48000,192000) if fmt=="mp3" else ("pcm_s16le",2,48000,1536000)), stream
    assert (2.5<float(stream["duration"])<=14.59 if name=="tail" else 2.5<=float(stream["duration"])<=2.59),(name,stream["duration"])
    if fmt=="wav":
        file=path.read_bytes()
        assert file[:4]==b"RIFF" and file[8:16]==b"WAVEfmt " and file[36:40]==b"data"
        assert struct.unpack_from("<I",file,4)[0]+8==len(file)
        assert struct.unpack_from("<IHHIIHH",file,16)==(16,1,2,48000,192000,4,16)
        size=struct.unpack_from("<I",file,40)[0]
        assert size==len(file)-44 and size%4==0
        if name=="tail":
            assert 120000<size//4<=696000, "Note at end lost its release tail"
        elif name=="pedal":
            # The held piano voice can still be decaying at 2.5 s.
            assert 120000<=size//4<=124320, "Pedal release outside calibration bounds"
        else:
            assert size//4==120000, "Padded or truncated 2.5 s PCM calibration"
    raw=subprocess.check_output(["ffmpeg","-nostdin","-v","error","-i",str(path),"-ac","1","-f","s16le","-"])
    samples=array.array("h"); samples.frombytes(raw)
    if sys.byteorder!="little": samples.byteswap()
    return samples
def rms(x,start,end):
    data=x[int(start*48000):int(end*48000)]
    return math.sqrt(sum(float(s)*s for s in data)/len(data))
files={n:decode(n) for n in ("dry","pedal","mute","volume","quiet","strings","shift","tail")}
dry=files["dry"]
assert rms(files["tail"],2.51,2.53)>5, "SF2 release was cut off at timeline end"
assert rms(dry,.0,.48)<2 and rms(dry,.55,.7)>90
assert rms(files["shift"],.5,.98)<2 and rms(files["shift"],1.05,1.2)>90 # after the BPM change
assert max(map(abs,files["mute"]))<=1 and max(map(abs,files["volume"]))<=1
assert rms(files["quiet"],.55,.7)<rms(dry,.55,.7)*.6
assert rms(files["pedal"],1.0,1.3)>max(30,3*rms(dry,1.0,1.3))
a=files["strings"][27000:31000]; b=dry[27000:31000]
corr=sum(float(x)*y for x,y in zip(a,b))/(math.sqrt(sum(float(x)*x for x in a)*sum(float(y)*y for y in b)) or 1)
assert abs(corr)<.9,corr
print(f"PASS: 8 actual SF2/{fmt.upper()} fixtures: 48kHz stereo, format/bitrate, duration, tempo, program timbre, CC7, velocity, CC64, mute")
