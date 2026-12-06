# -*- coding: utf-8 -*-
"""
生成 Windows 探针分发包 xdr-agent-win.zip

为什么不再单独分发 exe：
    只给 exe 的话，终端使用者还要自己找 config.yaml、自己想办法开机自启，
    部署动作无法标准化。打成 zip 把「程序 + 配置 + 自启脚本 + 说明」一次给全，
    双击 install-service.bat 就能完成安装。

编码约定（踩过的坑）：
    .bat 交给 cmd.exe 执行，中文必须用 GBK，否则显示成乱码；
    .ps1 交给 PowerShell 5.1，必须带 UTF-8 BOM，否则中文同样乱码；
    文本统一 CRLF，避免记事本打开是一整行。
"""
import argparse
import os
import re
import shutil
import sys
import zipfile

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
PKG_DIR = os.path.join(BASE_DIR, 'packaging')
DIST_DIR = os.path.join(BASE_DIR, 'dist')
EXE_PATH = os.path.join(DIST_DIR, 'xdr-agent-win.exe')
ZIP_NAME = 'xdr-agent-win.zip'

# (zip 内文件名, 源文件名, 目标编码)
EXTRA_FILES = [
    ('install-service.bat', 'install-service.bat', 'gbk'),
    ('uninstall-service.bat', 'uninstall-service.bat', 'gbk'),
    ('collect-user-info.bat', 'collect-user-info.bat', 'gbk'),
    ('service.ps1', 'service.ps1', 'utf-8-sig'),
    ('README.txt', 'README.txt', 'utf-8-sig'),
]


def build_config_text(server_url):
    """以源码配置为模板，清空身份、写入服务端地址，防止把本机 agent_id 带进分发包"""
    path = os.path.join(BASE_DIR, 'config.yaml')
    with open(path, 'r', encoding='utf-8') as f:
        text = f.read()

    text = re.sub(r'^(\s*agent_id:\s*).*$', r'\1""', text, flags=re.M)
    text = re.sub(r'^(\s*server_url:\s*).*$', r'\1' + server_url, text, flags=re.M)
    text = re.sub(r'^(\s*re_register:\s*).*$', r'\1false', text, flags=re.M)
    return text


def read_script(path, encoding):
    # 源文件已带 UTF-8 BOM，用 utf-8-sig 解码可自动剥离，避免打包时出现双 BOM
    with open(path, 'rb') as f:
        text = f.read().decode('utf-8-sig')
    # 统一 CRLF，避免记事本里挤成一行
    text = text.replace('\r\n', '\n').replace('\n', '\r\n')
    return text.encode(encoding)


def main():
    parser = argparse.ArgumentParser(description='打包 Windows 探针 zip')
    parser.add_argument('--server-url', default='http://111.229.201.185:8000',
                        help='写入 config.yaml 的服务端地址')
    parser.add_argument('--out', default=os.path.join(DIST_DIR, ZIP_NAME),
                        help='zip 输出路径')
    parser.add_argument('--copy-to', action='append', default=[],
                        help='额外复制一份到指定目录（可重复）')
    args = parser.parse_args()

    if not os.path.exists(EXE_PATH):
        print('[-] 未找到 %s，请先执行 PyInstaller 打包' % EXE_PATH)
        return 1

    for name, src, _ in EXTRA_FILES:
        if not os.path.exists(os.path.join(PKG_DIR, src)):
            print('[-] 缺少打包素材: %s' % os.path.join(PKG_DIR, src))
            return 1

    out = os.path.abspath(args.out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    if os.path.exists(out):
        os.remove(out)

    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        z.write(EXE_PATH, 'xdr-agent-win.exe')
        z.writestr('config.yaml', build_config_text(args.server_url))
        for name, src, enc in EXTRA_FILES:
            z.writestr(name, read_script(os.path.join(PKG_DIR, src), enc))

    size = os.path.getsize(out)
    print('[+] 已生成 %s（%.1f MB）' % (out, size / 1024.0 / 1024.0))

    with zipfile.ZipFile(out) as z:
        print('    内容:')
        for info in z.infolist():
            print('      %-24s %10d B' % (info.filename, info.file_size))

    for target_dir in args.copy_to:
        target_dir = os.path.abspath(target_dir)
        if not os.path.isdir(target_dir):
            print('[!] 跳过不存在的目录: %s' % target_dir)
            continue
        dst = os.path.join(target_dir, ZIP_NAME)
        shutil.copy2(out, dst)
        print('[+] 已复制到 %s' % dst)

    return 0


if __name__ == '__main__':
    sys.exit(main())
