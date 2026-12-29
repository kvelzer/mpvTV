# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""synthetic CC0-1.0 PGS rectangle fixture. Format fields corroborated against pinned FFmpeg decoders."""
from pathlib import Path
import struct,json,hashlib,argparse
parser=argparse.ArgumentParser(description=__doc__);parser.add_argument("--output",type=Path,required=True);args=parser.parse_args()
out=args.output;out.mkdir(parents=True,exist_ok=True)
u16=lambda x:struct.pack('>H',x)
u32=lambda x:struct.pack('>I',x)
def segment(pts,kind,payload):return b'PG'+u32(pts*90000)+u32(0)+bytes([kind])+u16(len(payload))+payload
def presentation(pts,show,epoch):
 data=u16(320)+u16(180)+bytes([0x10])+u16(epoch)+bytes([0x80 if show else 0,0,0,1 if show else 0])
 if show:data+=u16(0)+bytes([0,0])+u16(100)+u16(140)
 return segment(pts,0x16,data)
# Plain 120x20 white bitmap with a transparent center strip, no copied font/artwork.
rle=b''
for y in range(20):
 for x in range(120):rle+=bytes([1 if y<4 or y>=16 or x<4 or x>=116 else 2])
 rle+=b'\0\0'
palette=bytes([0,0,1,235,128,128,255,2,16,128,128,0])
object_data=u16(0)+bytes([0,0xc0])+(len(rle)+4).to_bytes(3,'big')+u16(120)+u16(20)+rle
window=bytes([1,0])+u16(100)+u16(140)+u16(120)+u16(20)
result=presentation(1,True,1)+segment(1,0x17,window)+segment(1,0x14,palette)+segment(1,0x15,object_data)+segment(1,0x80,b'')
result+=presentation(4,False,2)+segment(4,0x80,b'')
(out/'rectangle.sup').write_bytes(result)
(out/'pgs-provenance.json').write_text(json.dumps({'license':'CC0-1.0','authored_geometry':[320,180,100,140,120,20],'visible_interval_seconds':[1,4],'sha256':hashlib.sha256(result).hexdigest(),'generator_sha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),'format_reference':['.tools/engine-src/ffmpeg/libavformat/supdec.c','.tools/engine-src/ffmpeg/libavcodec/pgssubdec.c']},indent=2)+'\n')
print('Authored',len(result),'PGS bytes')
