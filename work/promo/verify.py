"""解码成片并对比动态码。依赖 ffmpeg、ffprobe、Pillow 和 zxing-cpp。"""
import json
from pathlib import Path
import subprocess
import sys
from PIL import Image
import zxingcpp

root = Path(__file__).resolve().parent
movie = Path(sys.argv[1])
meta = json.loads(subprocess.check_output(['ffprobe', '-v', 'error', '-show_streams', '-of', 'json', str(movie)]))
v = next(x for x in meta['streams'] if x['codec_type'] == 'video')
a = next(x for x in meta['streams'] if x['codec_type'] == 'audio')
w, h = v['width'], v['height']
print(movie.name, (w,h), v['codec_name'], v['r_frame_rate'], v['nb_frames'], a['codec_name'], a['channels'], a['duration'])
assert sorted([w,h]) == [1080,1920] and v['r_frame_rate']=='60/1' and int(v['nb_frames'])==2160
assert a['channels']==2 and abs(float(a['duration'])-36)<.05
subprocess.run(['ffmpeg','-v','error','-xerror','-i',str(movie),'-f','null','-'],check=True)
codes = [zxingcpp.read_barcode(Image.open(root/f'public/qr{i}.png')).text for i in range(6)]
valid=set()
for i in range(6):
    second=10.48+i*.65
    pixels=subprocess.check_output(['ffmpeg','-v','error','-ss',str(second),'-i',str(movie),'-frames:v','1','-f','rawvideo','-pix_fmt','gray','-'])
    result=zxingcpp.read_barcode(Image.frombytes('L',(w,h),pixels))
    if result and result.text==codes[i]:
        valid.add(i+1)
print('正确识别原分片',sorted(valid))
assert {1,2,3} <= valid
