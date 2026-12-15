import json
import os
import platform
import re
import subprocess
from datetime import datetime

import psutil

from .base import BaseCollector
from agent.core.config import get_int
from agent.core.procutil import run_text, run_powershell
from agent.core.platform_info import is_win7_or_older, os_type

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

        if line.startswith('Date:') or line.startswith('日期:'):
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


def _decode_reg_value(value):
    if isinstance(value, bytes):
        for enc in ('utf-16-le', 'gbk', 'utf-8'):
            try:
                return value.decode(enc).strip('\x00')
            except Exception:
                continue
        return value.decode('utf-8', errors='replace')
    return str(value)


def _friendly_usb_name(class_key: str) -> str:
    """把 Disk&Ven_SanDisk&Prod_Cruzer&Rev_1.00 转成可读名称"""
    text = class_key or ''
    parts = []
    for seg in text.split('&'):
        if '_' in seg:
            k, v = seg.split('_', 1)
            if k in ('Ven', 'Prod', 'Rev'):
                parts.append(v.replace('_', ' '))
        else:
            parts.append(seg)
    return ' '.join(parts).strip() or class_key


class ExtraCollector(BaseCollector):
    """
    采集软件列表、USB设备历史、登录审计

    软件全表 + USB + 4624 登录都较重（注册表遍历 / PowerShell / wevtutil），
    原实现每 60s 随资产采集一起跑。这里按 collector.extra_interval 节流
    （默认 600s），周期内复用上次结果，进程/端口仍按 60s 采集。
    """
    def __init__(self):
        self._refresh_interval = get_int('collector.extra_interval', minimum=60)
        self._last_refresh = 0.0
        self._cache = None
        self._degraded = []

    def name(self) -> str:
        return "EXTRA"

    def _refresh(self):
        degraded = []
        softwares = self._get_softwares(degraded)
        usb_devices = self._get_usb_devices(degraded)
        logins = self._get_logins(degraded)
        self._cache = {
            "softwares": softwares,
            "usb_devices": usb_devices,
            "logins": logins,
            "degraded": degraded,
        }
        self._degraded = degraded
        self._last_refresh = datetime.now().timestamp()

    def collect(self):
        now = datetime.now().timestamp()
        if self._cache is None or now - self._last_refresh >= self._refresh_interval:
            self._refresh()
        result = dict(self._cache)
        result["timestamp"] = datetime.now().isoformat()
        return result

    def _get_softwares(self, degraded=None):
        degraded = degraded if degraded is not None else []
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
            except Exception as e:
                degraded.append(f"软件注册表读取失败: {e}")
        else:
            # Linux：麒麟服务器/openEuler 多为 rpm，桌面版/统信为 dpkg，双路探测
            loaded = False
            try:
                res = run_text(["dpkg-query", "-W", "-f=${Package};${Version}\n"], timeout=15)
                for line in res.splitlines():
                    parts = line.split(";")
                    if len(parts) == 2:
                        softwares.append({"name": parts[0], "version": parts[1], "installDate": "", "publisher": ""})
                        loaded = True
            except (FileNotFoundError, OSError, subprocess.SubprocessError):
                pass
            if not softwares:
                try:
                    res = run_text(["rpm", "-qa", "--qf", "%{NAME};%{VERSION}-%{RELEASE}\n"], timeout=20)
                    for line in res.splitlines():
                        parts = line.split(";")
                        if len(parts) == 2:
                            softwares.append({"name": parts[0], "version": parts[1], "installDate": "", "publisher": ""})
                            loaded = True
                except (FileNotFoundError, OSError, subprocess.SubprocessError):
                    pass
            if not loaded:
                degraded.append("软件清单为空（dpkg-query / rpm 均不可用）")
        return softwares

    def _get_usb_devices(self, degraded=None):
        degraded = degraded if degraded is not None else []
        devices = []
        by_id = {}
        now_ts = datetime.now().isoformat()
        if platform.system() == "Windows":
            # 1. USBSTOR 注册表：Win7/XP 起就有，保留历史插入过的设备与序列号。
            #    原实现用 Get-PnpDevice（PS3+/Win8+），Win7 直接抛错被吞，USB 恒空。
            try:
                import winreg
                base = r"SYSTEM\CurrentControlSet\Enum\USBSTOR"
                with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, base) as root:
                    class_count = winreg.QueryInfoKey(root)[0]
                    for ci in range(class_count):
                        try:
                            class_key = winreg.EnumKey(root, ci)
                        except OSError:
                            continue
                        try:
                            with winreg.OpenKey(root, class_key) as cls:
                                inst_count = winreg.QueryInfoKey(cls)[0]
                                cls_name = _friendly_usb_name(class_key)
                                try:
                                    raw, _ = winreg.QueryValueEx(cls, "FriendlyName")
                                    if str(raw).strip():
                                        cls_name = str(raw).strip()
                                except OSError:
                                    pass
                                for ii in range(inst_count):
                                    try:
                                        serial = winreg.EnumKey(cls, ii)
                                        with winreg.OpenKey(cls, serial) as inst:
                                            name = cls_name
                                            try:
                                                raw_name, _ = winreg.QueryValueEx(inst, "FriendlyName")
                                                if str(raw_name).strip():
                                                    name = str(raw_name).strip()
                                            except OSError:
                                                pass
                                            device_id = f"USBSTOR\\{class_key}\\{serial}"
                                            item = {
                                                "name": name,
                                                "deviceId": device_id,
                                                "serialNumber": serial,
                                                "lastSeen": now_ts,
                                                # 注册表保留了曾经插入的设备；Win8+ 下方用 PnP 标 CONNECTED
                                                "status": "HISTORY",
                                                "class": "USB",
                                            }
                                            by_id[device_id.lower()] = item
                                            devices.append(item)
                                    except OSError:
                                        continue
                        except OSError:
                            continue
            except FileNotFoundError:
                pass
            except Exception as e:
                degraded.append(f"USBSTOR 读取失败: {e}")

            # 2. Win8+ 再用 Get-PnpDevice 补充当前设备名称与连接状态；Win7 PS2 不支持，跳过
            if not is_win7_or_older():
                try:
                    ps_cmd = (
                        "Get-PnpDevice -Class 'USB', 'DiskDrive', 'CDROM' | "
                        "Where-Object { $_.Status -eq 'OK' -or $_.Present -eq $true } | "
                        "Select-Object FriendlyName, InstanceId, Status, Class | ConvertTo-Json"
                    )
                    res = run_powershell(ps_cmd, timeout=15)
                    if res.strip():
                        raw_data = json.loads(res)
                        items = raw_data if isinstance(raw_data, list) else [raw_data]
                        for item in items:
                            name = item.get("FriendlyName")
                            device_id = item.get("InstanceId")
                            status = item.get("Status")
                            pnp_class = item.get("Class")
                            if not name or not device_id:
                                continue
                            if "Host Controller" in name or "Root Hub" in name:
                                continue
                            key = str(device_id).lower()
                            if key in by_id:
                                existing = by_id[key]
                                existing["name"] = name or existing["name"]
                                existing["status"] = "CONNECTED" if status == "OK" else existing["status"]
                                existing["class"] = pnp_class or existing["class"]
                                continue
                            entry = {
                                "name": name,
                                "deviceId": device_id,
                                "lastSeen": now_ts,
                                "status": "CONNECTED" if status == "OK" else "HISTORY",
                                "class": pnp_class
                            }
                            by_id[key] = entry
                            devices.append(entry)
                except Exception as e:
                    degraded.append(f"Get-PnpDevice 失败: {e}")
        else:
            # Linux 基线（完整版走 Go 探针）：sysfs 读取当前 USB 设备
            try:
                base = "/sys/bus/usb/devices"
                if os.path.isdir(base):
                    for entry in sorted(os.listdir(base)):
                        dev_dir = os.path.join(base, entry)
                        id_vendor = self._read_sysfs(os.path.join(dev_dir, "idVendor"))
                        id_product = self._read_sysfs(os.path.join(dev_dir, "idProduct"))
                        if not id_vendor and not id_product:
                            continue
                        name = self._read_sysfs(os.path.join(dev_dir, "product")) or f"USB {id_vendor}:{id_product}"
                        serial = self._read_sysfs(os.path.join(dev_dir, "serial"))
                        devices.append({
                            "name": name,
                            "deviceId": f"usb:{id_vendor}:{id_product}",
                            "serialNumber": serial,
                            "lastSeen": now_ts,
                            "status": "CONNECTED",
                            "class": "USB",
                        })
                else:
                    try:
                        res = run_text(["lsusb"], timeout=10)
                        for line in res.splitlines():
                            devices.append({
                                "name": line.strip(),
                                "deviceId": line.strip()[:30],
                                "lastSeen": now_ts,
                                "status": "CONNECTED",
                                "class": "USB",
                            })
                    except Exception:
                        degraded.append("USB 设备为空（sysfs / lsusb 均不可用）")
            except Exception as e:
                degraded.append(f"USB 采集失败: {e}")
        return devices

    @staticmethod
    def _read_sysfs(path):
        try:
            with open(path, "r", encoding="utf-8", errors="ignore") as f:
                return f.read().strip()
        except OSError:
            return ""

    def _get_logins(self, degraded=None):
        degraded = degraded if degraded is not None else []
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
            except Exception as e:
                degraded.append(f"当前会话读取失败: {e}")

            # 2. 历史登录记录 (wevtutil 读取安全日志 EventID 4624)，必须带超时
            try:
                cmd = 'wevtutil qe Security /q:"*[System[(EventID=4624)]]" /f:text /rd:true /c:10'
                output = run_text(cmd, shell=True, timeout=15)
                logins.extend(parse_4624_text(output or ''))
            except subprocess.TimeoutExpired:
                degraded.append("wevtutil 读取 4624 超时")
            except Exception as e:
                degraded.append(f"4624 读取失败: {e}")
        else:
            try:
                for user in psutil.users():
                    logins.append({
                        "userName": user.name,
                        "terminal": user.terminal,
                        "host": user.host,
                        "loginTime": datetime.fromtimestamp(user.started).isoformat(),
                        "status": "ACTIVE"
                    })
            except Exception as e:
                degraded.append(f"Linux 会话读取失败: {e}")

        # 去重：以 userName + loginTime 为准
        unique_logins = []
        seen = set()
        for l in logins:
            key = f"{l.get('userName')}|{l.get('loginTime')}"
            if key not in seen:
                seen.add(key)
                unique_logins.append(l)

        return unique_logins
