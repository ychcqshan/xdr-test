"""
XDR Agent 核心配置管理
"""
import os
import sys
import json
import yaml

def get_base_path():
    """获取程序根目录 (兼容源码与 PyInstaller EXE)"""
    if getattr(sys, 'frozen', False):
        # 如果是打包后的 EXE
        return os.path.dirname(sys.executable)
    # 如果是源码运行
    return os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

_config = None
_config_path = os.path.join(get_base_path(), 'config.yaml')
_token_path = os.path.join(get_base_path(), '.agent_token')


def load_config(path: str = None) -> dict:
    global _config
    config_file = path or _config_path
    if not os.path.exists(config_file):
        raise FileNotFoundError(f"配置文件缺失: {config_file}")
    
    with open(config_file, 'r', encoding='utf-8') as f:
        _config = yaml.safe_load(f)
    return _config


def get_config() -> dict:
    if _config is None:
        load_config()
    return _config


def _format_scalar(value):
    """按 YAML 语法把 Python 标量写回文本"""
    if isinstance(value, bool):
        return 'true' if value else 'false'
    if value is None:
        return '""'
    if isinstance(value, str):
        return json.dumps(value, ensure_ascii=False)
    return str(value)


def _patch_agent_section(config_file, cfg):
    """
    只按行替换 agent 段内的标量，保留用户写的注释与字段顺序。

    Agent 运行时会把 agent_id / re_register 回写进配置文件，原先的 yaml.dump
    整体重写会把注释、空行和字段顺序全部冲掉，用户改过的配置也难以辨认。
    这里定位不到时返回 False，由调用方退回整体重写。
    """
    try:
        with open(config_file, 'r', encoding='utf-8') as f:
            lines = f.readlines()
    except OSError:
        return False

    agent_cfg = cfg.get('agent') or {}
    if not agent_cfg:
        return False

    in_agent = False
    patched = 0

    for i, line in enumerate(lines):
        raw = line.rstrip('\n')
        stripped = raw.strip()

        if not stripped or stripped.startswith('#'):
            continue

        indent = len(raw) - len(raw.lstrip())
        if indent == 0:
            in_agent = stripped.startswith('agent:')
            continue

        if not in_agent or indent != 2 or ':' not in stripped:
            continue

        key = stripped.split(':', 1)[0].strip()
        if key not in agent_cfg:
            continue

        newline = f'  {key}: {_format_scalar(agent_cfg[key])}'
        if line.endswith('\n'):
            newline += '\n'
        if newline != line:
            lines[i] = newline
            patched += 1

    if patched == 0:
        return False

    with open(config_file, 'w', encoding='utf-8') as f:
        f.writelines(lines)
    return True


def save_config(config: dict = None, path: str = None):
    """
    回写配置。优先只改 agent 段标量以保留注释，
    定位失败或调用方指定了其他路径时才整体重写。
    """
    cfg = config or _config
    config_file = path or _config_path

    if path is None and _patch_agent_section(config_file, cfg):
        return

    with open(config_file, 'w', encoding='utf-8') as f:
        yaml.dump(cfg, f, default_flow_style=False, allow_unicode=True)


def get_server_url() -> str:
    """服务端基地址，去掉尾部斜杠；缺少协议头直接报错，避免拼出非法 URL。

    优先读环境变量 XDR_SERVER_URL，便于同一份安装包指向不同环境而不用改配置。
    """
    raw = (os.environ.get('XDR_SERVER_URL') or
           get_config().get('agent', {}).get('server_url') or '').strip()
    if not raw:
        raise ValueError("config.yaml 缺少 agent.server_url")
    if not raw.startswith(('http://', 'https://')):
        raise ValueError(f"agent.server_url 必须以 http:// 或 https:// 开头，当前为: {raw}")
    return raw.rstrip('/')


def get_agent_id() -> str:
    return get_config()['agent'].get('agent_id', '')


def get_enroll_secret() -> str:
    """探针注册凭证，与服务端 xdr.agent.enroll-secret 一致。

    优先读环境变量 XDR_ENROLL_SECRET，便于批量部署时由安装脚本注入而不落到配置包里
    （配置包常在多台机器间复制，密钥写进去等于人手一份）。
    """
    return (os.environ.get('XDR_ENROLL_SECRET') or
            get_config().get('agent', {}).get('enroll_secret') or '').strip()


def get_verify_tls() -> bool:
    """是否校验服务端证书。

    默认 True（校验）。只有在用自签证书且未分发 CA 的过渡环境才可临时关闭，
    关闭后中间人可解密全部上报内容——必须在部署文档里写明这是应急手段。
    """
    raw = os.environ.get('XDR_VERIFY_TLS')
    if raw is not None:
        return raw.strip().lower() not in ('0', 'false', 'no', 'off')
    val = get_config().get('agent', {}).get('verify_tls', True)
    if isinstance(val, str):
        return val.strip().lower() not in ('0', 'false', 'no', 'off')
    return bool(val)


def get_ca_bundle() -> str:
    """自定义 CA 证书路径（自签场景）。

    留空则用系统信任库。政企内网常用自建 CA 签发服务端证书，
    此时把 CA 证书随安装包一起发下去、在这里指向它，比关闭校验安全得多。
    """
    path = (os.environ.get('XDR_CA_BUNDLE') or
            get_config().get('agent', {}).get('ca_bundle') or '').strip()
    if path and not os.path.isabs(path):
        # 相对路径按探针安装目录解析：配置文件里的相对路径永远是相对安装目录，
        # 用进程工作目录会因为"从哪个目录启动"而不稳定（计划任务是 C:\Windows\System32）
        path = os.path.join(get_base_path(), path)
    return path


def set_agent_id(agent_id: str):
    get_config()['agent']['agent_id'] = agent_id
    save_config()


def get_agent_token() -> str:
    """读取本地 Agent JWT；令牌单独存放，避免写入受版本控制的 config.yaml"""
    try:
        if os.path.exists(_token_path):
            with open(_token_path, 'r', encoding='utf-8') as f:
                return f.read().strip()
    except OSError:
        pass
    return ''


def set_agent_token(token: str):
    with open(_token_path, 'w', encoding='utf-8') as f:
        f.write(token or '')


def clear_agent_token():
    if os.path.exists(_token_path):
        os.remove(_token_path)


# ====== 带默认值的配置读取 ======
# config.yaml 里的可调项在这里统一兜底，避免各模块写死数字后又和配置文件对不上。
DEFAULTS = {
    'collector.asset_interval': 180,
    'collector.extra_interval': 600,
    'collector.forensic_interval': 3600,
    'heartbeat.interval': 300,
    'agent.command_interval': 10,
    'comm.flush_interval': 60,
    'comm.retry_times': 3,
    'comm.retry_delay': 5,
    'comm.compress': True,
    'comm.cache_days': 7,
    # 管控流量的代理策略：默认直连（不读系统代理），需要时显式指定 comm.proxy
    'comm.timeout': 15,
    'comm.trust_env': False,
    'comm.proxy': '',
    # 本地缓存容量上限：断网 7 天也不能把终端磁盘写满
    'comm.cache_max_mb': 50,
    'comm.cache_max_rows': 200000,
    'comm.cache_min_free_mb': 100,
    # 看门狗阈值：需求目标常驻 ≤100MB，告警 150MB、连续超 300MB 主动退出由系统拉起
    'watchdog.memory_warn_mb': 150,
    'watchdog.memory_exit_mb': 300,
    'logging.level': 'INFO',
    'baseline.enabled': True,
    'baseline.refresh_interval': 1800,
    'baseline.min_report_interval': 300,
    'detector.command.enabled': True,
    'detector.command.min_level': 'HIGH',
    'detector.alert.min_level': 'MEDIUM',
    'detector.ransomware.enabled': True,
    'detector.ransomware.watch_dir': '',
    'policy.enabled': True,
    'policy.sync_interval': 600,
    'compliance.enabled': True,
    'compliance.interval': 21600,
    'compliance.standard_id': '',
    # 远程升级：轮询待办任务间隔（秒）。升级包必须通过 SHA-256 与 --version 预检才会安装
    'upgrade.enabled': True,
    'upgrade.poll_interval': 60,
}


def _lookup(dotted_key: str):
    node = get_config()
    for part in dotted_key.split('.'):
        if not isinstance(node, dict) or part not in node:
            return None
        node = node[part]
    return node


def get_value(dotted_key: str):
    """按 a.b.c 路径取配置值，缺失时回落到 DEFAULTS"""
    value = _lookup(dotted_key)
    if value is None:
        return DEFAULTS.get(dotted_key)
    return value


def get_int(dotted_key: str, minimum: int = 1) -> int:
    """取整数配置；非法值回落到默认值，避免负数周期把调度器搞崩"""
    fallback = DEFAULTS.get(dotted_key)
    try:
        value = int(get_value(dotted_key))
    except (TypeError, ValueError):
        value = fallback
    if value is None:
        raise KeyError(f"未定义的配置项: {dotted_key}")
    return max(minimum, value)


def get_bool(dotted_key: str) -> bool:
    value = get_value(dotted_key)
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() in ('1', 'true', 'yes', 'on')
    return bool(value)


def validate_config() -> list:
    """
    启动自检：返回告警列表（不抛异常），供 main 打印后继续运行。
    server_url 非法会直接抛 ValueError，因为它决定 Agent 能否通信。
    """
    warnings = []
    url = get_server_url()  # 非法则抛出

    if url.startswith('http://'):
        warnings.append("server_url 使用明文 HTTP，生产环境建议启用 HTTPS")

    if not get_agent_id():
        warnings.append("agent_id 为空，首次启动将自动注册")

    for key in ('collector.asset_interval', 'heartbeat.interval', 'agent.command_interval'):
        if get_int(key) < 5:
            warnings.append(f"{key} 小于 5 秒，可能造成服务端压力")

    return warnings
