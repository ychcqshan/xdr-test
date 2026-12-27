#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""逐文件上传 + md5 核对，避免长连接僵死。

为什么不用一条 scp 传全部：曾用单条命令传 7 个文件（约 250MB）跑到 1 小时 30 分
仍未完成，`baseline-service` 卡在 31MB/42MB，75 分钟零进展——连接已僵死却不报错。
逐个文件传 + 每个文件立刻核对 md5，能把"传坏"从"传完才发现"提前到"这一秒就发现"。

用法:
    python scripts/xdr_upload.py <local> <remote_dir> [--md5-only]
"""
import hashlib
import os
import sys

sys.path.insert(0, r'E:\project\xdr-test-workbuddy\.archify\tools')
import remote  # noqa: E402  复用它的凭据加载


def md5_local(path):
    h = hashlib.md5()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def md5_remote(c, path):
    # 用 awk 取第一列，避免 cut -d" " 里的双引号被 shq 的转义规则破坏
    _, out, _ = remote.run(c, 'md5sum %s 2>/dev/null | awk \'{print $1}\'' % remote.shq(path))
    return out.strip()


def main():
    args = [a for a in sys.argv[1:] if not a.startswith('--')]
    if len(args) < 2:
        print(__doc__)
        return 2
    local, remote_dir = args[0], args[1]
    if not os.path.isfile(local):
        print('本地文件不存在: %s' % local)
        return 2

    name = os.path.basename(local)
    remote_path = remote_dir.rstrip('/') + '/' + name
    want = md5_local(local)
    size = os.path.getsize(local)

    c = remote.connect()
    try:
        # 单个文件用 sftp 传；不要把通道超时设成几十秒——
        # 40MB 的 jar 在慢链路上单次写就可能超过 60s，通道先超时后
        # sftp 再发下一个请求就报 ENOENT（看着像"远端路径不存在"，其实是超时）。
        # 用默认超时 + 外层 SSH 的 timeout(20) 只作用于握手，不作用于数据传输。
        sftp = c.open_sftp()
        t_start = __import__('time').time()
        sftp.put(local, remote_path)
        sftp.close()
        elapsed = __import__('time').time() - t_start
        got = md5_remote(c, remote_path)
    finally:
        c.close()

    ok = got == want
    print('%-46s %6.1fMB %5.1fs %s' % (name, size / 1048576.0, elapsed,
                                       'MD5 OK' if ok else 'MD5 MISMATCH'))
    if not ok:
        print('  want=%s' % want)
        print('  got =%s' % got)
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
