"""
XDR Agent 核心配置管理
"""
import os
import sys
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


def save_config(config: dict = None, path: str = None):
    cfg = config or _config
    config_file = path or _config_path
    with open(config_file, 'w', encoding='utf-8') as f:
        yaml.dump(cfg, f, default_flow_style=False, allow_unicode=True)


def get_server_url() -> str:
    return get_config()['agent']['server_url']


def get_agent_id() -> str:
    return get_config()['agent'].get('agent_id', '')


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
