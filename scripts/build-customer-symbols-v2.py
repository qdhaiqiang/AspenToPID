#!/usr/bin/env python3
"""Compile customer DXF geometry into self-contained, editable SVG primitives.

This is a development-time tool: the application does not open a customer file.
DXF copies and original DWG hashes are recorded separately; hash recording does
not itself prove that the conversion preserved every object or CAD behavior.
"""
import argparse, collections, hashlib, json, math, random
from pathlib import Path
import ezdxf
from ezdxf.addons.drawing import Frontend, RenderContext
from ezdxf.addons.drawing.config import Configuration, ColorPolicy, BackgroundPolicy, TextPolicy
from ezdxf.addons.drawing.recorder import Recorder, DataRecord, PointsRecord, PathRecord, FilledPathsRecord, SolidLinesRecord
from ezdxf.addons.drawing.text import simplified_text_chunks
from ezdxf import bbox as dxf_bbox
from ezdxf.math import BoundingBox2d, Matrix44, Vec2, Vec3
from ezdxf.path import Command

class NativeTextRecord(DataRecord):
 def __init__(self,text,tag,default,transform,cap,width):
  super().__init__();self.text=text;self.tag=tag;self.default=default;self.matrix=transform;self.cap=cap;self.width=width
 def bbox(self):
  if self.tag:return BoundingBox2d()
  points=[self.matrix.transform(Vec3(x,y,0)) for x,y in [(0,-self.cap*.3),(self.width,-self.cap*.3),(0,self.cap),(self.width,self.cap)]]
  return BoundingBox2d((p.x,p.y) for p in points)
 def transform_inplace(self,m): self.matrix @= m

class CaptureFrontend(Frontend):
 def __init__(self,*args,**kwargs):
  super().__init__(*args,**kwargs);self.skipped=[];self.recorder=args[1]
 def skip_entity(self,entity,reason): self.skipped.append({'type':entity.dxftype(),'reason':str(reason)})
 def draw_text_entity_2d(self,entity,properties):
  face=self.get_font_face(properties)
  for text,transform,cap in simplified_text_chunks(entity,self.text_engine,font_face=face):
   if not text:continue
   tag=entity.dxf.tag if entity.dxftype() in ('ATTDEF','ATTRIB') else None
   default=entity.dxf.text if tag is not None else None
   width=self.text_engine.get_text_line_width(text,face,cap)
   rec=NativeTextRecord(text,tag,default,transform,cap,width)
   bp=self.pipeline.get_backend_properties(properties)
   self.recorder.store(rec,bp)


def num(x):
 if not math.isfinite(x):raise ValueError('non-finite geometry')
 return round(x,4)
def matrix_for_text(m):
 p=m.transform((0,0,0));x=m.transform((1,0,0));y=m.transform((0,-1,0))
 return [num(x.x-p.x),num(x.y-p.y),num(y.x-p.x),num(y.y-p.y),num(p.x),num(p.y)]
def fmt(value):
 value=num(value)
 return f'{value:.4f}'.rstrip('0').rstrip('.') or '0'
def xy(point): return f'{fmt(point.x)} {fmt(point.y)}'
def pathstr(path,close=False):
 if not len(path):return ''
 out=['M '+xy(path.start)]
 for cmd in path.commands():
  if cmd.type==Command.MOVE_TO:out.append('M '+xy(cmd.end))
  elif cmd.type==Command.LINE_TO:out.append('L '+xy(cmd.end))
  elif cmd.type==Command.CURVE3_TO:out.append('Q '+xy(cmd.ctrl)+' '+xy(cmd.end))
  elif cmd.type==Command.CURVE4_TO:out.append('C '+xy(cmd.ctrl1)+' '+xy(cmd.ctrl2)+' '+xy(cmd.end))
  else:raise ValueError('unsupported path command '+str(cmd.type))
 if close:out.append('Z')
 return ' '.join(out)
def polystr(points,close=False):
 if len(points)<2:return ''
 return 'M '+xy(points[0])+' '+' '.join('L '+xy(p) for p in points[1:])+(' Z' if close else '')

def capture(doc,block,clip=None):
 ctx=RenderContext(doc);ctx.set_current_layout(doc.modelspace());ctx.current_layout_properties.set_colors('#ffffff')
 rec=Recorder();front=CaptureFrontend(ctx,rec,config=Configuration(color_policy=ColorPolicy.COLOR,background_policy=BackgroundPolicy.WHITE,text_policy=TextPolicy.FILLING))
 # ezdxf jitters patterned hatch lines to avoid numerical edge cases. Fix
 # its random input per symbol so regenerated geometry and IDs stay stable.
 random_state=random.getstate();random.seed(0)
 try:front.draw_entities(block)
 finally:random.setstate(random_state)
 if front.skipped:raise ValueError('unsupported elements '+str(front.skipped))
 player=rec.player().copy()
 if clip:
  x1,y1,x2,y2=clip
  player.crop_rect((x1,y1),(x2,y2),distance=max(x2-x1,y2-y1)/5000)
 bbox=player.bbox()
 if not bbox.has_data:raise ValueError('no drawable geometry')
 low,high=bbox.extmin,bbox.extmax
 scale=min(128/max(high.x-low.x,1e-6),58/max(high.y-low.y,1e-6));cx=(low.x+high.x)/2;cy=(low.y+high.y)/2
 if not math.isfinite(scale):raise ValueError('invalid extent')
 m=Matrix44.translate(-cx,-cy,0) @ Matrix44.scale(scale,-scale,1) @ Matrix44.translate(72,37,0)
 player.transform(m);elements=[]
 for record,properties in player.recordings():
  color=properties.color[:7].lower();paper=color=='#ffffff';fill='paper' if paper else 'ink'
  if isinstance(record,NativeTextRecord):
   elements.append({'kind':'text','text':'' if record.tag else record.text,'font_size':num(record.cap/0.72),'transform':matrix_for_text(record.matrix),'source_color':color,**({'field':record.tag,'default':record.default} if record.tag else {})})
  elif isinstance(record,PointsRecord):
   vertices=record.points.vertices()
   if len(vertices)<2:continue
   filled=len(vertices)>2
   d=polystr(vertices,close=filled)
   elements.append({'kind':'path','d':d,'fill':fill if filled else 'none','stroke':'none' if filled else 'ink','source_color':color})
  elif isinstance(record,SolidLinesRecord):
   v=record.lines.vertices(); d=' '.join(polystr(v[i:i+2]) for i in range(0,len(v),2))
   elements.append({'kind':'path','d':d,'fill':'none','stroke':'ink','source_color':color})
  elif isinstance(record,PathRecord):
   elements.append({'kind':'path','d':pathstr(record.path),'fill':'none','stroke':'ink','source_color':color})
  elif isinstance(record,FilledPathsRecord):
   elements.append({'kind':'path','d':' '.join(pathstr(p,close=True) for p in record.paths),'fill':fill,'stroke':'none','source_color':color})
  else: raise ValueError('unsupported recording '+type(record).__name__)
 elements=[e for e in elements if e.get('kind')=='text' or e.get('d')]
 if not elements:raise ValueError('no usable geometry')
 return {'schema_version':'customer-vector-v1','width':144,'height':74,'elements':elements}

def main():
 p=argparse.ArgumentParser();p.add_argument('files',nargs=2,type=Path);p.add_argument('--output',type=Path,required=True);p.add_argument('--dwg',nargs=2,type=Path,help='Original DWG files, used only to record their hashes');p.add_argument('--regions',type=Path,help='Verified groups of unblocked entities');a=p.parse_args()
 entries=[];omitted=[];docs={};hashes={}
 for file,path in enumerate(a.files,1):
  doc=ezdxf.readfile(path);counts=collections.Counter(e.dxf.name for e in doc.modelspace().query('INSERT'));sha=hashlib.sha256(path.read_bytes()).hexdigest()
  docs[file]=doc;hashes[file]=sha
  for name in sorted(counts):
   if name.startswith('*'):continue
   source={'file':file,'dxf_sha256':sha,'block':name,'instances':counts[name],**({'dwg_sha256':hashlib.sha256(a.dwg[file-1].read_bytes()).hexdigest()} if a.dwg else {})}
   try:
    block=doc.blocks.get(name)
    if not block:raise ValueError('empty or missing block')
    geometry=capture(doc,block)
    entries.append({'name':name,'file':file,'sources':[source],'geometry':geometry})
   except Exception as e:omitted.append({'name':name,'file':file,'reason':str(e),'source':source})
 if a.regions:
  manifest=json.loads(a.regions.read_text(encoding='utf-8'))
  if manifest.get('schema_version')!='customer-regions-v1':raise ValueError('unknown region manifest')
  for region in manifest['regions']:
   file=region['file'];doc=docs[file]
   if hashes[file]!=region['dxf_sha256']:raise ValueError('region coordinates do not match input DXF hash')
   entities=[]
   for handle in region['handles']:
    entity=doc.entitydb.get(handle)
    if entity is None or entity.get_layout()!=doc.modelspace():raise ValueError('missing modelspace entity '+handle)
    entities.append(entity)
   source={'file':file,'dxf_sha256':hashes[file],'kind':'unblocked-region','bbox':region['bbox'],'handles':region['handles'],**({'dwg_sha256':hashlib.sha256(a.dwg[file-1].read_bytes()).hexdigest()} if a.dwg else {})}
   try:
    geometry=capture(doc,entities,region['bbox'])
    entries.append({'name':region['name'],'file':file,'category':region['category'],'sources':[source],'geometry':geometry})
   except Exception as e:omitted.append({'name':region['name'],'file':file,'reason':str(e),'source':source})
 # Combine exact-name, identical graphics. Keep distinct graphics as separate variants.
 merged=[];bykey={}
 for e in entries:
  key=(e['name'],json.dumps(e['geometry'],sort_keys=True,ensure_ascii=False,separators=(',',':')))
  if key in bykey:bykey[key]['sources'].extend(e['sources'])
  else: bykey[key]=e;merged.append(e)
 for e in merged:
  key=(e['name']+'\0'+json.dumps(e['geometry'],sort_keys=True,ensure_ascii=False,separators=(',',':'))).encode()
  e['id']='customer-'+hashlib.sha256(key).hexdigest()[:20]
 result={'schema_version':'customer-symbols-v2','symbols':merged,'omitted':omitted}
 a.output.write_text('/* Generated by scripts/build-customer-symbols-v2.py; do not edit. */\nmodule.exports = '+json.dumps(result,ensure_ascii=False,indent=2)+';\n',encoding='utf-8')
 print('input blocks',len(entries)+len(omitted),'converted',len(entries),'union variants',len(merged),'omitted',len(omitted));print('omitted details:',[(o['file'],o['name'],o['reason'][:100]) for o in omitted])
if __name__=='__main__':main()
