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


def _normalize_usb_key(raw) -> str:
    """把 USB 序列号 / PNPDeviceID 归一成可比对的 key。

    两种来源的写法差异很大：
        USBSTOR 序列号    001478544883BA80370801B7&0
        Win32_DiskDrive   SerialNumber 可能是 001478544883BA80370801B7
                          PNPDeviceID   USBSTOR\\DISK&VEN_KINGSTON&...\\001478...&0
    只做保守归一（小写、去空白、去末尾 &0），不做模糊匹配——
    宁可漏判成 HISTORY，也不要把别的设备误认成已连接。
    """
    if not raw:
        return ''
    s = str(raw).strip().lower()
    if not s:
        return ''
    # Win32_DiskDrive 的 SerialNumber 常带尾部 &0（分区号），USBSTOR 键名也带
    while s.endswith('&0'):
        s = s[:-2]
    return s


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


# ---------------------------------------------------------------------------
# USB 外设：只保留「存储」与「刻录」两类
#
# 为什么必须用白名单：黑名单永远漏词。历史实现只挡了英文的
# "Host Controller" / "Root Hub"，而中文系统返回的是「可扩展主机控制器」
# 「USB 根集线器」「USB4 主机路由器」，一个都没挡住——线上实测 4,168 条
# class=USB 的记录里有 3,719 条（89%）是这类噪声，把真正的 U 盘淹没了。
#
# 判定顺序：先看 class（USBSTOR 扫到的天然是 Disk&/CdRom&），再看名称。
# 只靠名称匹配在中文/英文/繁中三种系统上不可靠。
# ---------------------------------------------------------------------------
STORAGE_USB_CLASSES = {'usbstor', 'diskdrive', 'cdrom'}

# 名称黑名单（小写匹配，覆盖中英文）。仅在 class 判定不可用时兜底。
_USB_NOISE_PATTERNS = (
    'host controller', 'root hub', 'composite device',
    '主机控制器', '根集线器', '复合设备', '主机路由器', '根路由器',
    'generic usb hub', 'usb hub', 'usb 集线器', '集线器',
    'usb4', 'thunderbolt', '雷电',
    # SES = SCSI Enclosure Services，是硬盘盒/移动硬盘的**附属控制接口**，
    # 不是独立存储设备。同一块 WD My Passport 会在 USBSTOR 下同时注册
    # `Disk&Ven_WD&Prod_My_Passport` 与 `Other&Ven_WD&Prod_SES_Device` 两条，
    # 不排掉就会让一块盘在列表里出现两次。
    'ses device', 'ses_device',
)

# USBSTOR 下的设备子类前缀：Disk& = 移动硬盘/U 盘，CdRom& = 外置刻录光驱。
# 其余前缀（Other&、Wpd&、SmartCard&…）都不是"存储接入"事件，一律不要。
_USBSTOR_STORAGE_PREFIXES = ('disk&', 'cdrom&')


def _is_storage_usb(class_name: str, device_name: str, device_id: str) -> bool:
    """判断是否为需要展示的存储/刻录类 USB 设备。

    判据必须组合使用，任何单一维度都会误判：
      - 只看 class 会把**内置** SATA/ATA 硬盘与内置光驱也放进来（它们同属
        DiskDrive/CDROM 类，线上实测有一条 `SCSI\\DISK&VEN_ATA\\TOSHIBA DT01ACA100`
        就是这样混进来的）；
      - 只看名称会被中英文差异击穿（"Host Controller" vs "可扩展主机控制器"）；
      - 只看 deviceId 前缀最可靠：`USBSTOR\\` 一定是外接存储/刻录，
        `USB\\` 需要再排除集线器与复合设备。

    因此：先要求 deviceId 是 USB 前缀（USBSTOR / USB），再用 class+名称排噪声。
    """
    did = (device_id or '').lower()
    cls = (class_name or '').strip().lower()
    name_l = (device_name or '').lower()

    # 第一关：必须是 USB 总线上的设备。SCSI\IDE\NVME 一律排除（内置盘/内置光驱）
    is_usb_bus = did.startswith('usbstor\\') or did.startswith('usb\\') or did.startswith('usb:')
    if not is_usb_bus:
        return False

    # 第二关：USB 总线上也要排掉集线器/主机控制器/复合设备/HID
    if any(p in name_l for p in _USB_NOISE_PATTERNS):
        return False

    # 第三关：USBSTOR\ 前缀再细分。只有 Disk& 与 CdRom& 是存储/刻录设备本体；
    # Other& 是 SES 附属接口之类的旁支，放行会导致同一块盘重复出现。
    if did.startswith('usbstor\\'):
        sub = did[len('usbstor\\'):].split('\\', 1)[0]
        return sub.startswith(_USBSTOR_STORAGE_PREFIXES)

    # 第四关：USB\ 前缀需 class 明确是存储类，否则多半是 HID/打印机/蓝牙
    if cls in ('diskdrive', 'cdrom', 'usbstor'):
        return True
    return False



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

    def _get_current_mounts(self, degraded=None):
        """当前已挂载的可移动磁盘 / 光驱盘符集合（用于判定 CONNECTED）。

        为什么不能靠 Get-PnpDevice 的 InstanceId 与 USBSTOR 键名对撞：
            USBSTOR 的键名是 `USBSTOR\\Disk&Ven_Kingston&Prod_...\\<serial>`，
            而 PnP 的 InstanceId 是 `USB\\VID_0951&PID_1666\\<serial>`，
            两者格式完全不同，用小写做键永远匹配不上。历史实现在这里退化成
            「注册表扫到的一律 HISTORY、PnP 扫到的一律 CONNECTED」，
            结果内置硬盘和主机控制器显示「已连接」，真正插着的 U 盘显示「历史记录」，
            语义完全反了。
        改用 Win32_LogicalDisk 的 DriveType（2=可移动，5=光驱）拿"当前确实有盘符"的集合，
        再与 Win32_DiskDrive 的 PNPDeviceID/SerialNumber 做关联。
        """
        degraded = degraded if degraded is not None else []
        mounted = set()      # 归一化后的 key：serial 或 pnpdeviceid
        drive_letters = []
        if platform.system() != "Windows":
            return mounted, drive_letters
        try:
            ps_cmd = (
                "Get-CimInstance Win32_LogicalDisk | "
                "Where-Object { $_.DriveType -eq 2 -or $_.DriveType -eq 5 } | "
                "Select-Object DeviceID, DriveType, VolumeName | ConvertTo-Json -Compress"
            )
            res = run_powershell(ps_cmd, timeout=15)
            if res.strip():
                raw = json.loads(res)
                items = raw if isinstance(raw, list) else [raw]
                for it in items:
                    letter = str(it.get("DeviceID") or "").strip()
                    if letter:
                        drive_letters.append(letter)
        except Exception as e:
            degraded.append(f"盘符枚举失败: {e}")

        try:
            ps_cmd = (
                "Get-CimInstance Win32_DiskDrive | "
                "Where-Object { $_.InterfaceType -eq 'USB' } | "
                "Select-Object SerialNumber, PNPDeviceID | ConvertTo-Json -Compress"
            )
            res = run_powershell(ps_cmd, timeout=15)
            if res.strip():
                raw = json.loads(res)
                items = raw if isinstance(raw, list) else [raw]
                for it in items:
                    for key in (it.get("SerialNumber"), it.get("PNPDeviceID")):
                        k = _normalize_usb_key(key)
                        if k:
                            mounted.add(k)
        except Exception as e:
            degraded.append(f"USB 磁盘枚举失败: {e}")
        return mounted, drive_letters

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
                                            # class_key 形如 Disk&Ven_... / CdRom&Ven_...
                                            pnp_class = 'CDROM' if class_key.lower().startswith('cdrom') else 'DiskDrive'
                                            by_id[device_id.lower()] = {
                                                "name": name,
                                                "deviceId": device_id,
                                                "serialNumber": serial,
                                                "lastSeen": now_ts,
                                                "status": "HISTORY",
                                                "class": pnp_class,
                                                "source": "USBSTOR",
                                            }
                                    except OSError:
                                        continue
                        except OSError:
                            continue
            except FileNotFoundError:
                pass
            except Exception as e:
                degraded.append(f"USBSTOR 读取失败: {e}")

            # 2. Win8+ 用 Get-PnpDevice 补充"当前插着且 PnP 状态 OK"的存储设备。
            #    注意：这里只补 class 为 DiskDrive/CDROM 的，HID/打印机/蓝牙一概不进来。
            if not is_win7_or_older():
                try:
                    ps_cmd = (
                        "Get-PnpDevice -Class 'DiskDrive', 'CDROM' | "
                        "Where-Object { $_.Status -eq 'OK' } | "
                        "Select-Object FriendlyName, InstanceId, Status, Class | ConvertTo-Json -Compress"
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
                            # 内置盘也走 DiskDrive 类：靠 InterfaceType 无法在此拿到，
                            # 用 InstanceId 前缀区分——USB/SCSI 前缀的才可能是外接
                            if not str(device_id).upper().startswith(('USB\\', 'USBSTOR\\')):
                                continue
                            if not _is_storage_usb(pnp_class, name, device_id):
                                continue
                            key = str(device_id).lower()
                            base_key = _normalize_usb_key(device_id)
                            if key in by_id:
                                existing = by_id[key]
                                existing["name"] = name or existing["name"]
                                existing["status"] = "CONNECTED" if status == "OK" else existing["status"]
                                existing["class"] = pnp_class or existing["class"]
                                continue
                            by_id[key] = {
                                "name": name,
                                "deviceId": device_id,
                                "lastSeen": now_ts,
                                "status": "CONNECTED" if status == "OK" else "HISTORY",
                                "class": pnp_class,
                                "source": "PnP",
                                "_serialKey": base_key,
                            }
                except Exception as e:
                    degraded.append(f"Get-PnpDevice 失败: {e}")

            # 3. 用"当前挂载的移动盘/光驱"覆盖 CONNECTED 判定。
            #    这一步才是准确的：有盘符 = 现在插着且能访问。
            mounted_keys, drive_letters = self._get_current_mounts(degraded)
            for item in by_id.values():
                serial_key = _normalize_usb_key(item.get("serialNumber"))
                dev_key = _normalize_usb_key(item.get("deviceId"))
                is_mounted = bool(
                    (serial_key and serial_key in mounted_keys) or
                    (dev_key and dev_key in mounted_keys)
                )
                if is_mounted:
                    item["status"] = "CONNECTED"
                elif item.get("source") != "PnP":
                    # USBSTOR 有记录但当前没挂载 → 历史上插过
                    item["status"] = "HISTORY"
            if drive_letters:
                for item in by_id.values():
                    if item.get("status") == "CONNECTED":
                        item.setdefault("driveLetters", drive_letters)

            # 4. 过滤到"存储/刻录"两类，并按 deviceId 去重
            unique = {}
            for item in by_id.values():
                if not _is_storage_usb(item.get("class"), item.get("name"), item.get("deviceId")):
                    continue
                item.pop("source", None)
                item.pop("_serialKey", None)
                # firstSeen 由探针侧不维护、服务端以库内首见时间为准；
                # 这里给出本轮采集时间作为"最后发现"，服务端只在新建时采用
                unique[item["deviceId"].lower()] = item
            devices = list(unique.values())
        else:
            # Linux 基线（完整版走 Go 探针）：sysfs 读取当前 USB 存储设备。
            # 注意：/sys/bus/usb/devices 里绝大多数是集线器（bDeviceClass=09）与
            # 各类 HID 设备，直接全列会把真正的 U 盘淹没。这里只保留 bDeviceClass=08
            # （大容量存储）与 00/其它但接口为 mass_storage 的设备。
            try:
                base = "/sys/bus/usb/devices"
                if os.path.isdir(base):
                    for entry in sorted(os.listdir(base)):
                        dev_dir = os.path.join(base, entry)
                        id_vendor = self._read_sysfs(os.path.join(dev_dir, "idVendor"))
                        id_product = self._read_sysfs(os.path.join(dev_dir, "idProduct"))
                        if not id_vendor and not id_product:
                            continue
                        dev_class = self._read_sysfs(os.path.join(dev_dir, "bDeviceClass"))
                        # 09 = Hub，直接排除
                        if dev_class.strip() == '09':
                            continue
                        # 只保留大容量存储（08）；bDeviceClass=00 的设备需看接口类
                        if dev_class.strip() not in ('08', '00', ''):
                            continue
                        if dev_class.strip() in ('', '00'):
                            # 查第一个接口的 bInterfaceClass，08 才是 mass_storage
                            iface_hit = False
                            for sub in sorted(os.listdir(dev_dir)) if os.path.isdir(dev_dir) else []:
                                if ':' not in sub:
                                    continue
                                icls = self._read_sysfs(os.path.join(dev_dir, sub, "bInterfaceClass"))
                                if icls.strip() == '08':
                                    iface_hit = True
                                    break
                            if not iface_hit:
                                continue
                        name = self._read_sysfs(os.path.join(dev_dir, "product")) or f"USB 存储 {id_vendor}:{id_product}"
                        serial = self._read_sysfs(os.path.join(dev_dir, "serial"))
                        devices.append({
                            "name": name,
                            "deviceId": f"usbstor:{id_vendor}:{id_product}:{serial or entry}",
                            "serialNumber": serial,
                            "lastSeen": now_ts,
                            "status": "CONNECTED",
                            "class": "USBSTOR",
                        })
                else:
                    # lsusb 回退：只能拿到厂商/产品串，无法可靠区分集线器，标注降级
                    try:
                        res = run_text(["lsusb"], timeout=10)
                        for line in res.splitlines():
                            low = line.lower()
                            if 'hub' in low or 'root hub' in low:
                                continue
                            devices.append({
                                "name": line.strip(),
                                "deviceId": line.strip()[:60],
                                "lastSeen": now_ts,
                                "status": "CONNECTED",
                                "class": "USB",
                            })
                        if devices:
                            degraded.append("USB 明细来自 lsusb，无法区分存储类与 HID，建议用 Go 探针")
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
