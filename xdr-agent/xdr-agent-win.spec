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

# ---------------------------------------------------------------------------
# 双产线：同一份源码出 Win10 与 Win7 两个包
#
# Win7 那条必须用 Python 3.8（3.10 起官方不再支持 Win7，3.12 的内嵌 dll 依赖
# PathCch* 系列 API，Win7 内核根本没有），构建时用环境变量切：
#     set XDR_TARGET=win7 && E:\py38\python.exe -m PyInstaller xdr-agent-win.spec
# 差别只有两处：
#   1. 剔除 scapy —— 它依赖 Npcap，新版 Npcap 已要求 Win10+；代码侧已做导入降级
#   2. 关掉 UPX —— 老机器杀软对 UPX 壳极度敏感，体积换稳定
# ---------------------------------------------------------------------------
_build_target = os.environ.get('XDR_TARGET', 'win10').lower()
_is_win7 = _build_target == 'win7'

# Win7 出厂基本不带 VC++ 2015+ 运行库（vcruntime140），缺了 python38.dll 直接加载失败。
# 官方 installer 装的 Python 会自带这两份 dll，conda 的放在 Library\bin，统一收集进包。
_crt_binaries = []
for _name in ('vcruntime140.dll', 'vcruntime140_1.dll'):
    for _dir in (os.path.join(sys.base_prefix, 'Library', 'bin'),
                 os.path.join(sys.base_prefix, 'DLLs'),
                 os.path.join(os.environ.get('SystemRoot', r'C:\Windows'), 'System32')):
        _p = os.path.join(_dir, _name)
        if os.path.exists(_p):
            _crt_binaries.append((_p, '.'))
            break

_excludes = [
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
]
if _is_win7:
    _excludes += ['scapy', 'scapy.all', 'scapy.layers', 'scapy.arch']

a = Analysis(
    ['main.py'],
    pathex=[],
    binaries=_openssl_binaries + _crt_binaries,
    datas=[
        ('config.yaml', '.'),
        ('agent/rules/attack_features.yaml', 'agent/rules'),
        ('agent/rules/command_rules.yaml', 'agent/rules'),
    ],
    hiddenimports=[],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=_excludes,
    noarchive=False,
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
    upx=(not _is_win7),
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)
