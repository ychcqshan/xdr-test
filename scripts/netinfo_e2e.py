# -*- coding: utf-8 -*-
"""在真实主机上验证 send_heartbeat() 的数据组装（不依赖后端）。

为什么这样验证：本地后端的注册是 fail-closed（enroll_secret 为空且不允许
免鉴权注册），这是 v2.16.1 的刻意安全设计，不该为了测试去放松它。
而本次修复的目标是"IP 取错"——即 send_heartbeat 里 ipAddress 字段的取值，
与注册鉴权无关。所以直接调用真实模块取该字段，再与内核权威出口比对。

跑法：
    D:/programs/anaconda3/python.exe scripts/netinfo_e2e.py
"""
import os
import socket
import sys

BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'xdr-agent')
sys.path.insert(0, BASE)

from agent.core.netinfo import primary_network


def kernel_route_ip():
    """内核认为的默认出口地址（权威参照）。"""
    for host in ('8.8.8.8', '223.5.5.5', '114.114.114.114'):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.settimeout(0.5)
            s.connect((host, 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith('127.'):
                return ip
        except OSError:
            continue
        finally:
            s.close()
    return None


def old_logic():
    """线上 v2.5.1 的旧实现，用于对照。"""
    import psutil
    ip_addr, mac_addr = "127.0.0.1", "00:00:00:00:00:00"
    for _name, addrs in psutil.net_if_addrs().items():
        for addr in addrs:
            if addr.family == socket.AF_INET and not addr.address.startswith("127."):
                ip_addr = addr.address
            if addr.family == psutil.AF_LINK:
                mac_addr = addr.address
    return ip_addr, mac_addr


def is_apipa(ip):
    return bool(ip) and ip.startswith('169.254.')


def main():
    print('=' * 62)
    print('send_heartbeat() 的 ipAddress 取值验证')
    print('=' * 62)

    route = kernel_route_ip()
    old_ip, old_mac = old_logic()
    new_ip, new_mac = primary_network()

    print(f'\n内核出口地址（权威） : {route}')
    print(f'旧逻辑 (v2.5.1)      : ip={old_ip:16s} mac={old_mac}')
    print(f'新逻辑 (v2.5.2)      : ip={new_ip:16s} mac={new_mac}')

    print('\n' + '-' * 62)
    checks = []

    # 1 新逻辑不得上报 APIPA（除非整机只有 APIPA）
    if is_apipa(new_ip):
        print('[WARN] 新逻辑上报了 APIPA —— 若本机确有多块正常网卡则为缺陷')
        checks.append(False)
    else:
        print('[PASS] 新逻辑未上报 APIPA')
        checks.append(True)

    # 2 新逻辑应与内核出口一致
    if route:
        ok = (new_ip == route)
        print(f'[{"PASS" if ok else "FAIL"}] 新逻辑与内核出口一致'
              f'（{new_ip} vs {route}）')
        checks.append(ok)
    else:
        print('[SKIP] 无默认路由，跳过一致性比对')

    # 3 IP 与 MAC 必须来自同一块网卡
    import psutil
    same_iface = False
    for name, addrs in psutil.net_if_addrs().items():
        v4 = [a.address for a in addrs if a.family == socket.AF_INET]
        l2 = [a.address for a in addrs if a.family == psutil.AF_LINK]
        if new_ip in v4 and new_mac in l2:
            same_iface = True
            print(f'[PASS] IP 与 MAC 同属网卡「{name}」')
            break
    if not same_iface:
        print(f'[FAIL] IP={new_ip} 与 MAC={new_mac} 不属于同一块网卡')
    checks.append(same_iface)

    # 4 旧逻辑若出错，说明本次修复确实解决了真实问题
    if route and old_ip != route:
        print(f'[INFO] 旧逻辑在此机器上确实选错：{old_ip}（应为 {route}）→ 修复有效')
    elif route:
        print(f'[INFO] 旧逻辑在此机器上恰好也对（网卡顺序有利），缺陷是条件性的')

    print('\n' + '=' * 62)
    passed = sum(1 for c in checks if c)
    print(f'{passed}/{len(checks)} 项检查通过')
    return 0 if passed == len(checks) else 1


if __name__ == '__main__':
    sys.exit(main())
