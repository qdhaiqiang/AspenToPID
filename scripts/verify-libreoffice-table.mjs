// Reopen and save a synthetic exported workbook with an isolated LibreOffice profile.
import {mkdtemp,mkdir,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
const work=await mkdtemp(join(tmpdir(),'aspen-libreoffice-'));
const input=join(work,'input.xlsx'),out=join(work,'out');
try {
 await mkdir(out);
 const browser=execFileSync(process.execPath,['scripts/verify-branch-table-precision.mjs'],{env:{...process.env,ASPEN_KEEP_TEST_XLSX:input},encoding:'utf8',timeout:60000});
 assert.match(browser,/"status":"PASS"/);
 const conversion=execFileSync('/Applications/LibreOffice.app/Contents/MacOS/soffice',
   [`-env:UserInstallation=${pathToFileURL(join(work,'profile')).href}`,'--headless','--convert-to','xlsx','--outdir',out,input],
   {encoding:'utf8',timeout:60000});
 const python=`import sys,zipfile,xml.etree.ElementTree as E,json
z=zipfile.ZipFile(sys.argv[1]);n={'x':'http://schemas.openxmlformats.org/spreadsheetml/2006/main'}
s=[]
if 'xl/sharedStrings.xml' in z.namelist(): s=[''.join(i.itertext()) for i in E.fromstring(z.read('xl/sharedStrings.xml')).findall('x:si',n)]
r=E.fromstring(z.read('xl/worksheets/sheet3.xml'));out={}
for c in r.findall('.//x:c',n):
 if c.get('r') in ('F5','G5','H5','I5','N5','O5'):
  t=c.get('t','n');v=c.find('x:v',n);inline=c.find('x:is',n)
  out[c.get('r')]={'type':t,'value':(''.join(inline.itertext()) if inline is not None else (s[int(v.text)] if t=='s' else (v.text if v is not None else None)))}
print(json.dumps(out,ensure_ascii=False))`;
 const read=path=>JSON.parse(execFileSync('python3',['-c',python,path],{encoding:'utf8'}));
 const original=read(input),saved=read(join(out,'input.xlsx'));
 for(const cell of ['F5','H5','I5','N5','O5']){assert.ok(['s','inlineStr','str'].includes(saved[cell].type),`${cell}: ${JSON.stringify(saved[cell])}`);assert.equal(saved[cell].value,original[cell].value)}
 assert.equal(saved.G5.type,'n');assert.equal(Number(saved.G5.value),Number(original.G5.value));
 assert.ok(saved.I5.value.includes('0.12345678901234566'));assert.ok(saved.N5.value.includes('合成高精度组成'));assert.ok(saved.O5.value.includes('c23'));
 console.log(JSON.stringify({status:'PASS',tool:'LibreOffice 26.2.4.2 headless',cells:'high precision, subnormal and fractions retained as text; ordinary pressure numeric',missingComponents:'retained',conversion:conversion.trim(),limitation:'Microsoft Excel not tested'}));
} finally {await rm(work,{recursive:true,force:true})}
