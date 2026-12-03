# -*- mode: python ; coding: utf-8 -*-
"""
PyInstaller 打包配置（单文件、无控制台）

最小化策略：
- datas 只带运行时真正要读的两个 YAML（特征库 + 命令行规则），其余配置走代码内置默认值；
- excludes 明确剔除本 Agent 用不到的重型库（GUI / 科学计算 / 交互式环境），
  避免在 Anaconda 这类基线环境里把 numpy、matplotlib、Qt 整包拖进来。
- 新增依赖前先确认是否被 scapy / watchdog / apscheduler 间接引用，否则容易被排除项误伤。
"""

import os
import sys

# ---------------------------------------------------------------------------
# 显式绑定 OpenSSL 运行库
#
# 不指定时 PyInstaller 会按 PATH 搜索 libssl/libcrypto，很容易抓到 PortableGit、
# Npcap 之类的第三方副本（实测拿到的是 OpenSSL 3.5.7）。cryptography 42 是按构建期
# 的 OpenSSL 编译的，版本一错就会出现「legacy provider 加载失败」→ 连带 ssl 模块
# 报 LIBRARY_HAS_NO_CIPHERS，整个进程连 HTTP 都发不出去。
# 这里固定使用构建机 Python 自带的那一份，保证与开发环境完全一致。
# ---------------------------------------------------------------------------
_openssl_dir = os.path.join(sys.base_prefix, 'Library', 'bin')  # conda 布局
if not os.path.isdir(_openssl_dir):
    _openssl_dir = os.path.join(sys.base_prefix, 'DLLs')        # 官方 CPython 布局

_openssl_binaries = [
    (os.path.join(_openssl_dir, name), '.')
    for name in ('libssl-3-x64.dll', 'libcrypto-3-x64.dll')
    if os.path.exists(os.path.join(_openssl_dir, name))
]

a = Analysis(
    ['main.py'],
    pathex=[],
    binaries=_openssl_binaries,
    datas=[
        ('config.yaml', '.'),
        ('agent/rules/attack_features.yaml', 'agent/rules'),
        ('agent/rules/command_rules.yaml', 'agent/rules'),
    ],
    hiddenimports=[],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[
        # 注意：tkinter 不能排除 —— 首次注册要弹「用户信息采集窗口」
        # （agent/user_info/collector_gui.py），排掉会导致新终端采集不到使用人信息。
        # 交互式环境
        'IPython', 'jupyter', 'notebook', 'nbformat', 'nbconvert', 'ipykernel',
        'PyQt5', 'PyQt6', 'PySide2', 'PySide6', 'wx',
        # 科学计算与绘图（Agent 不做本地分析）
        'numpy', 'pandas', 'matplotlib', 'scipy', 'sympy', 'sklearn',
        'numexpr', 'bottleneck', 'tables', 'h5py',
        # 开发/测试工具链
        'pytest', '_pytest', 'unittest', 'pydoc', 'doctest',
        'setuptools', 'pkg_resources', 'pip', 'wheel',
        # 其它无关模块
        'PIL', 'cv2', 'sqlalchemy', 'jinja2', 'flask', 'django', 'tornado',
    ],
    noarchive=False,
    optimize=0,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='xdr-agent-win',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)
