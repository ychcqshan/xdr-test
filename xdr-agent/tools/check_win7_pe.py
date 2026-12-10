# -*- coding: utf-8 -*-
"""检查 Win7 产线 exe 的运行时版本与 PathCch 依赖"""
import re
import sys

import pefile

path = sys.argv[1]
pe = pefile.PE(path, fast_load=True)
pe.parse_data_directories(directories=[pefile.DIRECTORY_ENTRY['IMAGE_DIRECTORY_ENTRY_IMPORT']])

dlls = set()
pathcch = []
for entry in pe.DIRECTORY_ENTRY_IMPORT:
    dll = entry.dll.decode('utf-8', 'ignore').lower()
    dlls.add(dll)
    for imp in entry.imports:
        name = (imp.name or b'').decode('utf-8', 'ignore').lower()
        if 'pathcch' in name or 'path-l1-1-0' in dll:
            pathcch.append('%s!%s' % (dll, name))

data = open(path, 'rb').read()
runtimes = sorted(set(x.decode() for x in re.findall(rb'python3\d+\.dll', data)))
runtime_dlls = sorted(set(x.decode() for x in re.findall(rb'(?:vcruntime140|vcruntime140_1|msvcp140|ucrtbase|api-ms-win-crt-[a-z-]+)\.dll', data)))

print('目标文件     :', path)
print('外层导入 DLL :', ', '.join(sorted(dlls)))
print('PathCch 依赖 :', pathcch or '无')
print('内嵌 Python :', runtimes or '未找到（可能被压缩）')
print('内嵌运行库   :', runtime_dlls or '未找到')
