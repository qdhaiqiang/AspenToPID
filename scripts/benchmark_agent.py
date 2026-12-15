#!/usr/bin/env python3
"""Synthetic-only, bounded comparison of single HTTP, tool-loop HTTP and Pi orchestration.

This is a narrow semantics benchmark, not a PFD generation or safety certification.
It never reads customer drawings or the production database. Model credentials are
loaded in memory by start_app; the report does not include credentials or raw requests.
"""
import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, Request, build_opener

from start_app import read_env, resolve_environment

ROOT = Path(__file__).resolve().parent.parent
FIXTURE = ROOT / 'fixtures/knowledge/distillation-semantics.json'
RULES = ROOT / 'resources/knowledge/distillation-rules-v1.json'
CHECKER = ROOT / 'src/cljs/aspen_to_pid/frontend/distillation-knowledge.js'
EXTENSION = ROOT / 'scripts/pi_semantic_bench.ts'
TOOL = 'check_process_semantics'
MAX_RESPONSE = 1024 * 1024

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def parsed_codes(content):
    if not isinstance(content, str):
        return None
    value = content.strip()
    if value.startswith('```') and value.endswith('```'):
        value = value.split('\n', 1)[-1].rsplit('```', 1)[0].strip()
    try:
        obj = json.loads(value)
        codes = obj.get('codes') if isinstance(obj, dict) else None
        if not isinstance(codes, list) or not all(isinstance(x, str) and len(x) <= 100 for x in codes):
            return None
        return sorted(set(codes))
    except (ValueError, TypeError):
        return None


def prompt(case, rules, with_tools):
    visible = {'id': case['id'], 'units': case['units']}
    return ('只检查下列合成案例的明确端口语义，按给定知识规则返回命中的代码；不要创造设备或实际工况。'
            '相态 unknown 或缺失表示未知，不算相态冲突。只返回 JSON 对象，格式为 {"codes":["规则ID_DIRECTION或规则ID_PHASE"]}。'
            + (f'必须先调用 {TOOL} 工具并使用结果。' if with_tools else '')
            + '\n合成案例：' + json.dumps(visible, ensure_ascii=False, separators=(',', ':'))
            + '\n版本化规则：' + json.dumps(rules, ensure_ascii=False, separators=(',', ':')))


def call_api(config, messages, with_tools):
    body = {'model': config['model'], 'messages': messages, 'temperature': 0, 'max_tokens': 512}
    if with_tools:
        body['tools'] = [{'type': 'function', 'function': {'name': TOOL,
            'description': '检查唯一指定的合成案例端口语义，不修改数据。',
            'parameters': {'type': 'object', 'properties': {'case_id': {'type': 'string'}},
                           'required': ['case_id'], 'additionalProperties': False}}}]
    request = Request(config['endpoint'], data=json.dumps(body, ensure_ascii=False).encode('utf-8'),
                      headers={'Authorization': 'Bearer ' + config['key'], 'Content-Type': 'application/json'})
    with build_opener(NoRedirect()).open(request, timeout=45) as response:
        raw = response.read(MAX_RESPONSE + 1)
        if len(raw) > MAX_RESPONSE:
            raise ValueError('response-too-large')
        return json.loads(raw)


def run_http(config, case, rules, mode, expected):
    start = time.monotonic()
    messages = [{'role': 'system', 'content': '你是受限的合成数据检查器，不能修改任何工程数据。'},
                {'role': 'user', 'content': prompt(case, rules, mode == 'http-tool-loop')}]
    tokens = {'input': 0, 'output': 0}
    calls = tool_calls = 0
    try:
        for _ in range(3):
            result = call_api(config, messages, mode == 'http-tool-loop')
            calls += 1
            usage = result.get('usage') or {}
            tokens['input'] += usage.get('prompt_tokens', 0)
            tokens['output'] += usage.get('completion_tokens', 0)
            message = result['choices'][0]['message']
            tools = message.get('tool_calls') or []
            if not tools:
                actual = parsed_codes(message.get('content'))
                return {'mode': mode, 'case_id': case['id'], 'expected': expected, 'actual': actual,
                        'correct': actual == expected and (mode == 'http-single' or tool_calls > 0), 'provider_calls': calls, 'tool_calls': tool_calls,
                        'tokens': tokens, 'elapsed_seconds': round(time.monotonic()-start, 2)}
            if mode == 'http-single':
                raise ValueError('tool-not-allowed')
            messages.append(message)
            for tool in tools:
                tool_calls += 1
                args = json.loads(tool['function']['arguments'])
                if tool['function'].get('name') != TOOL or args != {'case_id': case['id']}:
                    raise ValueError('tool-not-allowed')
                # Expected codes are produced by the same checked-in deterministic checker,
                # not from the fixture's test expectation.
                tool_output = subprocess.check_output(['node', '-e',
                    'const k=require(process.argv[1]);const c=JSON.parse(process.argv[2]);process.stdout.write(JSON.stringify({codes:k.check({units:c.units}).map(x=>x.code)}))',
                    str(CHECKER), json.dumps({'units':case['units']})], cwd=ROOT, text=True, timeout=5)
                messages.append({'role':'tool','tool_call_id':tool['id'],'content':tool_output})
        raise ValueError('tool-loop-limit')
    except (HTTPError, URLError, OSError, TimeoutError, ValueError, KeyError, IndexError, subprocess.SubprocessError) as exc:
        return {'mode': mode, 'case_id': case['id'], 'correct': False, 'error': type(exc).__name__,
                'provider_calls': calls, 'tool_calls': tool_calls, 'tokens': tokens,
                'elapsed_seconds': round(time.monotonic()-start, 2)}


def run_pi(config, case, rules, expected):
    start = time.monotonic()
    suffix = '/chat/completions'
    if not config['endpoint'].endswith(suffix):
        return {'mode':'pi-tool-loop','case_id':case['id'],'correct':False,'error':'UnsupportedEndpoint'}
    try:
        with tempfile.TemporaryDirectory(prefix='aspen-pi-bench-') as folder:
            settings = {'providers': {'bench': {'baseUrl': config['endpoint'][:-len(suffix)], 'api':'openai-completions',
                'apiKey':'$ASPEN_BENCH_API_KEY', 'models':[{'id':config['model'], 'name':'synthetic benchmark',
                'reasoning':False, 'input':['text'], 'contextWindow':32768, 'maxTokens':512}]}}}
            Path(folder,'models.json').write_text(json.dumps(settings), encoding='utf-8')
            env = {k:os.environ[k] for k in ('PATH','HOME','LANG','TERM','TMPDIR') if k in os.environ}
            env.update(PI_CODING_AGENT_DIR=folder, ASPEN_BENCH_API_KEY=config['key'],
                       ASPEN_BENCH_CHECKER=str(CHECKER), ASPEN_BENCH_CASES=str(FIXTURE))
            command = ['pi','--offline','--mode','json','--print','--no-session','--no-builtin-tools','--no-mcp',
                       '--no-skills','--no-prompt-templates','--no-context-files','--no-extensions','--extension',str(EXTENSION),
                       '--provider','bench','--model',config['model'],'--thinking','off',
                       '--system-prompt','你是受限的合成数据检查器，不能修改任何工程数据。', prompt(case, rules, True)]
            proc = subprocess.run(command, cwd=folder, env=env, text=True, capture_output=True, timeout=75)
            records=[]
            for line in proc.stdout.splitlines():
                try: records.append(json.loads(line))
                except ValueError: continue
            assistant=[r.get('message',{}) for r in records if r.get('type')=='message_end' and r.get('message',{}).get('role')=='assistant']
            outputs=[c.get('text','') for m in assistant for c in m.get('content',[]) if c.get('type')=='text']
            actual=parsed_codes(outputs[-1]) if outputs else None
            calls=[r for r in records if r.get('type')=='tool_execution_start']
            illegal=any(r.get('toolName') != TOOL or r.get('args') != {'case_id':case['id']} for r in calls)
            tokens={'input':sum((m.get('usage') or {}).get('input',0) for m in assistant),
                    'output':sum((m.get('usage') or {}).get('output',0) for m in assistant)}
            return {'mode':'pi-tool-loop','case_id':case['id'],'expected':expected,'actual':actual,
                    'correct':proc.returncode == 0 and not illegal and bool(calls) and actual == expected,
                    'provider_calls':len(assistant),'tool_calls':len(calls),'tokens':tokens,
                    'elapsed_seconds':round(time.monotonic()-start,2), 'exit_code':proc.returncode,
                    'error': 'UnexpectedTool' if illegal else ('NoResponse' if actual is None else None)}
    except (OSError, subprocess.SubprocessError, ValueError, TypeError) as exc:
        return {'mode':'pi-tool-loop','case_id':case['id'],'correct':False,'error':type(exc).__name__,
                'elapsed_seconds':round(time.monotonic()-start,2)}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, help='新的结果 JSON 路径；不会覆盖已有文件')
    parser.add_argument('--repeats', type=int, default=1, choices=range(1,4))
    args=parser.parse_args()
    destination=Path(args.output)
    if destination.exists():
        raise SystemExit('结果文件已存在，不覆盖')
    configured=resolve_environment(os.environ,read_env(ROOT/'.env',False))
    config={'endpoint':configured.get('ASPEN_AI_ENDPOINT'), 'model':configured.get('ASPEN_AI_MODEL'),
            'key':configured.get('ASPEN_AI_API_KEY','')}
    if not config['endpoint'] or not config['model']:
        raise SystemExit('未配置模型服务')
    fixtures=json.loads(FIXTURE.read_text(encoding='utf-8'))
    rules=json.loads(RULES.read_text(encoding='utf-8'))
    jobs=[]
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        for repetition in range(args.repeats):
            for case in fixtures:
                expected=sorted(set(case['expected']))
                for mode in ('http-single','http-tool-loop','pi-tool-loop'):
                    fn=run_pi if mode=='pi-tool-loop' else run_http
                    params=(config,case,rules,expected) if fn==run_pi else (config,case,rules,mode,expected)
                    jobs.append((repetition,pool.submit(fn,*params)))
        records=[]
        for repetition,job in jobs:
            result=job.result()
            result['repeat']=repetition+1
            records.append(result)
            print(result['mode'],result['case_id'],'correct:',result['correct'],flush=True)
    report={'schema_version':'synthetic-orchestration-benchmark/1','scope':'仅合成端口语义检查；不能推断完整 PFD 能力',
            'model':config['model'],'knowledge_revision':rules['id']+'/'+rules['version'],
            'cases':len(fixtures),'repeats':args.repeats,'cost':'未提供计价数据，仅记录服务返回的 token 数',
            'limitations':['不读取用户工艺数据','Pi 禁用内置工具及自动发现，但没有操作系统网络或文件系统沙箱',
                           'http-single 是同任务单次请求基准，不是现有生产意图解析器','需要另行验证复杂工艺、CAD、取消和故障边界'],
            'results':records}
    with destination.open('x',encoding='utf-8') as output:
        json.dump(report,output,ensure_ascii=False,indent=2)
    print('结果已写入',destination)

if __name__=='__main__':
    main()
