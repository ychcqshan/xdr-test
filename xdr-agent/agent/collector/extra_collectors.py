import os
import platform
import re
import psutil
import subprocess
from datetime import datetime
from .base import BaseCollector
from agent.core.procutil import run_text

_ISO_PREFIX = re.compile(r'(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2})')


def normalize_event_time(raw: str) -> str:
    """把 wevtutil 的 Date 字段归一化为本地时间的 ISO 字符串。

    坑：`wevtutil /f:text` 输出的 Date 是**本地时间**，但常常带 .NET 的
    7 位小数 + `Z` 后缀（如 2026-12-06T14:52:40.0120000Z）。直接透传给前端，
    会被当成 UTC 再 +8 小时，登录审计时间就偏了。这里统一裁掉时区后缀。
    """
    if not raw:
        return raw
    m = _ISO_PREFIX.search(raw)
    if m:
        return '%sT%s' % (m.group(1), m.group(2))
    return raw


def parse_4624_text(text: str):
    """解析 `wevtutil /f:text` 的 4624 文本输出。

    注意：文本输出没有 TargetUserName/IpAddress 这类 ASCII 字段名，
    而是本地化的“描述块”（新登录 / 网络信息），字段名随系统语言变化。
    早期实现按 TargetUserName 找，导致账户名与源 IP 恒为空。
    """
    events = []
    cur = None
    section = ''

    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue

        if line.startswith('Event['):
            if cur and (cur.get('loginTime') or cur.get('userName')):
                events.append(cur)
            cur = {'status': 'HISTORICAL'}
            section = ''
            continue

        if cur is None:
            continue

        if line.startswith('Date:'):
            cur['loginTime'] = normalize_event_time(line.split(':', 1)[1].strip())
        elif line.startswith(('新登录', 'New Logon')):
            section = 'logon'
        elif line.startswith(('进程信息', 'Process Information')):
            section = 'process'
        elif line.startswith(('网络信息', 'Network Information')):
            section = 'network'
        elif section == 'logon' and ':' in line and (
                '账户名称' in line or 'Account Name' in line):
            # setdefault：网络账户名称 等字段排在后面，不能覆盖首个账户名称
            cur.setdefault('userName', line.split(':', 1)[-1].strip())
        elif section == 'network' and ':' in line and (
                '源网络地址' in line or 'Source Network Address' in line):
            value = line.split(':', 1)[-1].strip()
            if value and value != '-':
                cur['host'] = value

    if cur and (cur.get('loginTime') or cur.get('userName')):
        events.append(cur)

    return events

class ExtraCollector(BaseCollector):
    """
    采集软件列表、USB设备历史、登录审计
    """
    def name(self) -> str:
        return "EXTRA"

    def collect(self):
        return {
            "softwares": self._get_softwares(),
            "usb_devices": self._get_usb_devices(),
            "logins": self._get_logins(),
            "timestamp": datetime.now().isoformat()
        }

    def _get_softwares(self):
        softwares = []
        seen = set()
        if platform.system() == "Windows":
            try:
                import winreg
                reg_paths = [
                    (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
                    (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall"),
                    (winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Uninstall")
                ]
                for hive, key_path in reg_paths:
                    try:
                        with winreg.OpenKey(hive, key_path) as key:
                            for i in range(winreg.QueryInfoKey(key)[0]):
                                try:
                                    subkey_name = winreg.EnumKey(key, i)
                                    with winreg.OpenKey(key, subkey_name) as subkey:
                                        name, _ = winreg.QueryValueEx(subkey, "DisplayName")
                                        version = ""
                                        install_date = ""
                                        publisher = ""
                                        try:
                                            version, _ = winreg.QueryValueEx(subkey, "DisplayVersion")
                                        except FileNotFoundError:
                                            pass
                                        try:
                                            raw_date, _ = winreg.QueryValueEx(subkey, "InstallDate")
                                            if raw_date and len(raw_date) == 8:
                                                install_date = f"{raw_date[:4]}-{raw_date[4:6]}-{raw_date[6:8]}"
                                            else:
                                                install_date = str(raw_date) if raw_date else ""
                                        except FileNotFoundError:
                                            pass
                                        try:
                                            publisher, _ = winreg.QueryValueEx(subkey, "Publisher")
                                        except FileNotFoundError:
                                            pass
                                        dedup_key = f"{name}|{version}"
                                        if dedup_key not in seen:
                                            seen.add(dedup_key)
                                            softwares.append({
                                                "name": name,
                                                "version": version,
                                                "installDate": install_date,
                                                "publisher": publisher
                                            })
                                except Exception:
                                    continue
                    except FileNotFoundError:
                        continue
            except Exception:
                pass
        else:
            try:
                res = run_text(["dpkg-query", "-W", "-f=${Package};${Version}\n"])
                for line in res.splitlines():
                    parts = line.split(";")
                    if len(parts) == 2:
                        softwares.append({"name": parts[0], "version": parts[1], "installDate": "", "publisher": ""})
            except Exception:
                pass
        return softwares

    def _get_usb_devices(self):
        devices = []
        now_ts = datetime.now().isoformat()
        if platform.system() == "Windows":
            try:
                # 升级：改用 PowerShell 获取磁盘驱动器、U盘及光驱
                # 监控类目：USB (通用)、DiskDrive (移动硬盘/U盘)、CDROM (外置光驱)
                ps_cmd = (
                    "Get-PnpDevice -Class 'USB', 'DiskDrive', 'CDROM' | "
                    "Where-Object { $_.Status -eq 'OK' -or $_.Present -eq $true } | "
                    "Select-Object FriendlyName, InstanceId, Status, Class | ConvertTo-Json"
                )
                res = run_text(
                    ['powershell', '-Command', ps_cmd],
                    timeout=15
                )
                
                if res.strip():
                    import json
                    raw_data = json.loads(res)
                    # 处理单个对象或对象列表
                    items = raw_data if isinstance(raw_data, list) else [raw_data]
                    
                    for item in items:
                        name = item.get("FriendlyName")
                        device_id = item.get("InstanceId")
                        status = item.get("Status")
                        pnp_class = item.get("Class")
                        
                        if name and device_id:
                            # 过滤掉一些基础的控制器，保留具体的设备
                            if "Host Controller" in name or "Root Hub" in name:
                                continue
                                
                            devices.append({
                                "name": name,
                                "deviceId": device_id,
                                "lastSeen": now_ts,
                                "status": "CONNECTED" if status == "OK" else "HISTORY",
                                "class": pnp_class
                            })
            except Exception:
                pass
        else:
            try:
                res = run_text(["lsusb"])
                for line in res.splitlines():
                    devices.append({
                        "name": line.strip(), 
                        "deviceId": line.strip()[:30], 
                        "lastSeen": now_ts,
                        "status": "CONNECTED"
                    })
            except Exception:
                pass
        return devices

    def _get_logins(self):
        logins = []
        if platform.system() == "Windows":
            # 1. 获取当前登录用户 (psutil)
            try:
                for user in psutil.users():
                    logins.append({
                        "userName": user.name,
                        "terminal": user.terminal or "CONSOLE",
                        "host": user.host or "localhost",
                        "loginTime": datetime.fromtimestamp(user.started).isoformat(),
                        "status": "ACTIVE"
                    })
            except Exception:
                pass
            
            # 2. 尝试获取历史登录记录 (通过 wevtutil 读取安全日志 EventID 4624)
            # 仅取最近 10 条历史以防上报过大
            try:
                cmd = 'wevtutil qe Security /q:"*[System[(EventID=4624)]]" /f:text /rd:true /c:10'
                output = run_text(cmd, shell=True)
                logins.extend(parse_4624_text(output or ''))
            except Exception:
                pass
        else:
            # Linux: 通过 last 命令或 psutil
            try:
                for user in psutil.users():
                    logins.append({
                        "userName": user.name,
                        "terminal": user.terminal,
                        "host": user.host,
                        "loginTime": datetime.fromtimestamp(user.started).isoformat(),
                        "status": "ACTIVE"
                    })
            except Exception:
                pass
        
        # 去重：以 userName + loginTime 为准
        unique_logins = []
        seen = set()
        for l in logins:
            key = f"{l.get('userName')}|{l.get('loginTime')}"
            if key not in seen:
                seen.add(key)
                unique_logins.append(l)
        
        return unique_logins
