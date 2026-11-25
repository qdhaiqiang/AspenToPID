// Generate the structural preview schema from the current 0.1/0.2 schema.
// This is not the formal 0.3 import/save contract; see the accompanying design.
import {readFile,writeFile} from 'node:fs/promises';
const input='schema/aspen-result.schema.json',output='schema/aspen-branch-preview.schema.json';
const schema=JSON.parse(await readFile(input,'utf8'));
schema.$id='https://aspen-to-pid.local/schema/aspen-branch-preview/0.3.0';
schema.title='Explicit branch candidate schema (preview only)';
schema.description='仅描述临时支路候选的字段结构；不能作为正式导入、保存、工艺平衡或工程审核的依据。';
schema.properties.schema_version={const:'0.3.0'};
schema.required.push('junctions');
schema.properties.junctions={type:'array',maxItems:100,items:{$ref:'#/$defs/junction'}};
schema.$defs['unit-endpoint']=schema.$defs.endpoint;
schema.$defs['junction-endpoint']={type:'object',additionalProperties:false,required:['junction_id','port_id'],properties:{junction_id:{$ref:'#/$defs/id'},port_id:{$ref:'#/$defs/id'}}};
schema.$defs.endpoint={oneOf:[{$ref:'#/$defs/unit-endpoint'},{$ref:'#/$defs/junction-endpoint'}]};
schema.$defs['junction-port']={type:'object',additionalProperties:false,required:['id','direction'],properties:{id:{$ref:'#/$defs/id'},direction:{enum:['in','out']}}};
schema.$defs.junction={type:'object',additionalProperties:false,required:['id','name','ports','source'],properties:{
  id:{$ref:'#/$defs/id'},name:{type:'string',minLength:1,maxLength:200,pattern:'\\S'},
  ports:{type:'array',minItems:1,maxItems:40,items:{$ref:'#/$defs/junction-port'}},
  source:{type:'object',additionalProperties:false,required:['origin','source_reference'],properties:{
    origin:{enum:['aspen-export','manual','imported','synthetic','unknown']},
    source_reference:{anyOf:[{type:'null'},{type:'string',minLength:1,maxLength:500,pattern:'\\S'}]}},
    allOf:[{if:{properties:{origin:{not:{const:'unknown'}}},required:['origin']},
            then:{properties:{source_reference:{type:'string',minLength:1,maxLength:500,pattern:'\\S'}}}}]}
}};
schema.$defs.stream.properties.field_provenance.properties.mass_fractions.properties.original_json.maxLength=32767;
const content=JSON.stringify(schema,null,2)+'\n';
if(process.argv.includes('--check')) {
  if(await readFile(output,'utf8')!==content)throw Error('支路预览结构契约与基础契约不同步，请重新生成并审核差异。');
  console.log('支路预览结构契约与生成器一致');
} else {await writeFile(output,content);console.log('已生成仅供预览的支路结构契约');}
