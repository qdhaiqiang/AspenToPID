#!/usr/bin/env python3
"""Start the P0 service using an explicitly configured local provider profile.

The profile is never printed or copied; environment variables override it.
"""
import argparse
import os
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
MAX_ENV_BYTES = 16384


def read_env(path, required):
    path = Path(path).expanduser()
    if not path.exists() and not required:
        return {}
    if not path.is_file() or path.stat().st_size > MAX_ENV_BYTES:
        raise ValueError('模型配置文件不存在或大小无效')
    result = {}
    for line in path.read_text(encoding='utf-8-sig').splitlines():
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        if line.startswith('export '):
            line = line[7:].strip()
        key, sep, value = line.partition('=')
        key, value = key.strip(), value.strip()
        if not sep or not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*', key):
            raise ValueError('模型配置文件包含无效行')
        if len(value) >= 2 and value[0] in ('"', "'") and value[-1] == value[0]:
            value = value[1:-1]
        result[key] = value
    return result


def resolve_environment(environ, local):
    env = dict(environ)
    path = environ.get('ASPEN_AI_PROFILE_FILE') or local.get('ASPEN_AI_PROFILE_FILE')
    profile = read_env(path, True) if path else {}
    endpoint = environ.get('ASPEN_AI_ENDPOINT') or local.get('ASPEN_AI_ENDPOINT') or profile.get('ASPEN_AI_ENDPOINT')
    model = environ.get('ASPEN_AI_MODEL') or local.get('ASPEN_AI_MODEL') or profile.get('ASPEN_AI_MODEL')
    # Do not send a credential from a stored profile to a different endpoint
    # selected by an overriding environment variable or local file.
    key = environ.get('ASPEN_AI_API_KEY')
    if not key and (not environ.get('ASPEN_AI_ENDPOINT') or environ['ASPEN_AI_ENDPOINT'] == local.get('ASPEN_AI_ENDPOINT')):
        key = local.get('ASPEN_AI_API_KEY')
    if not key and endpoint and endpoint == profile.get('ASPEN_AI_ENDPOINT'):
        key = profile.get('ASPEN_AI_API_KEY')
    if path and not endpoint and profile.get('DEEPSEEK_BASE_URL'):
        endpoint = profile['DEEPSEEK_BASE_URL'].rstrip('/') + '/chat/completions'
        model = model or profile.get('DEEPSEEK_MODEL')
        key = key or profile.get('DEEPSEEK_API_KEY')
    if endpoint or model or key:
        parts = urlsplit(endpoint or '')
        local_http = parts.scheme == 'http' and parts.hostname in ('localhost', '127.0.0.1', '::1')
        if not model or not parts.hostname or (parts.scheme != 'https' and not local_http) or parts.username or parts.password or parts.query or parts.fragment:
            raise ValueError('模型地址或名称无效；须使用 HTTPS 或本机 HTTP，且地址不能含凭据、查询参数或片段')
        if any('\n' in value or '\r' in value for value in (endpoint, model, key or '')):
            raise ValueError('模型配置包含无效换行')
        env['ASPEN_AI_ENDPOINT'] = endpoint
        env['ASPEN_AI_MODEL'] = model
        if key:
            env['ASPEN_AI_API_KEY'] = key
    return env


def without_ai(environ):
    """显式禁用模型并移除可能继承的模型配置，不读取本机密钥文件。"""
    return {key: value for key, value in environ.items() if not key.startswith('ASPEN_AI_')}


def main():
    parser = argparse.ArgumentParser(description='启动 AspenToPID，按需读取本机模型配置')
    parser.add_argument('--check', action='store_true', help='仅显示配置状态，不启动服务')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--pi', action='store_true', help='启用本机 Pi 改图试点，使用 Pi 账户中的 DeepSeek 配置')
    mode.add_argument('--no-ai', action='store_true', help='忽略模型配置，仅使用本地规则')
    args = parser.parse_args()
    try:
        os.chdir(ROOT)
        if args.pi:
            if not (ROOT / 'scripts/ai-edit-worker/node_modules/@earendil-works/pi-coding-agent/package.json').is_file():
                raise ValueError('请先运行 npm ci --prefix scripts/ai-edit-worker --ignore-scripts')
            env = without_ai(os.environ)
            env.update(ASPEN_EDIT_RUNS='pilot', ASPEN_P0_HOST='127.0.0.1')
        elif args.no_ai:
            env = without_ai(os.environ)
            env['ASPEN_EDIT_RUNS'] = 'off'
        else:
            env = resolve_environment(os.environ, read_env(ROOT / '.env', False))
        if args.check:
            if args.pi:
                print('已安装 Pi 改图组件，限本机访问。模型为 DeepSeek Flash，调用时验证 Pi 授权。')
                return
            endpoint = env.get('ASPEN_AI_ENDPOINT')
            print('模型：' + (env.get('ASPEN_AI_MODEL', '未配置')))
            print('服务主机：' + (urlsplit(endpoint).hostname if endpoint else '未配置'))
            print('认证密钥：' + ('已配置' if env.get('ASPEN_AI_API_KEY') else '未配置'))
            return
        os.execvpe('clojure', ['clojure', '-M:run'], env)
    except (OSError, UnicodeError, ValueError) as error:
        print('无法启动：' + str(error), file=sys.stderr)
        sys.exit(1)


if __name__ == '__main__':
    main()
