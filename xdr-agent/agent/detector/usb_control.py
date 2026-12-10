# -*- coding: utf-8 -*-
"""USB 存储管控

策略页里 usb 那组字段（enabled / mode / scope）以前是"存了 JSON 但终端不认"，
配了等于没配 —— 这比没有更危险，因为管理员以为已经禁了。

这里的落地方式刻意选了"注册表策略"而不是驱动级拦截：

- mode=BLOCK    → USBSTOR 服务 Start=4，系统拒绝加载 USB 大容量存储驱动。
                  新插入的 U 盘不会被挂载（已插入的需重新插拔才生效）。
- mode=READ_ONLY → StorageDevicePolicies\\WriteProtect=1，可读不可写。
- enabled=false → 恢复 Start=3、WriteProtect=0。

为什么不做"即时弹出已插入设备"：那需要卷级卸载或 devcon 操作，误操作风险高，
而且拔盘会打断用户正在做的事。企业里通行做法就是策略位 + 重新插拔生效，
这里如实把这个语义写进日志和告警，不假装能即时阻断。
"""
import logging
import os
import platform
import threading

import psutil

logger = logging.getLogger('xdr-agent')

USBSTOR_KEY = r'SYSTEM\CurrentControlSet\Services\USBSTOR'
WRITE_PROTECT_KEY = r'SYSTEM\CurrentControlSet\Control\StorageDevicePolicies'
START_DISABLED = 4
START_ENABLED = 3


class UsbControl:
    """按策略位管控 USB 大容量存储，并监控可移动盘接入"""

    def __init__(self, alert_callback=None, poll_interval: int = 30):
        self.alert_callback = alert_callback
        self.poll_interval = max(10, poll_interval)
        self._stop_event = threading.Event()
        self._thread = None
        self._known = set()
        self._applied = None      # (enabled, mode) 上次已应用的状态，避免反复写注册表
        self._warned = False

    # ---------------- 注册表写入 ----------------
    @staticmethod
    def _set_dword(hive, sub_key: str, name: str, value: int) -> bool:
        try:
            import winreg
        except Exception:
            return False
        try:
            with winreg.CreateKeyEx(hive, sub_key, 0, winreg.KEY_SET_VALUE) as key:
                winreg.SetValueEx(key, name, 0, winreg.REG_DWORD, value)
            return True
        except Exception as e:
            logger.warning(f"写注册表失败 {sub_key}\\{name}={value}: {e}")
            return False

    def apply(self, enabled: bool, mode: str = 'READ_ONLY', scope=None) -> bool:
        """把策略写到系统注册表。scope（DISK_DRIVE/CD_ROM）只用于日志，注册表位是全类型生效。"""
        if platform.system() != 'Windows':
            return False

        mode = str(mode or 'READ_ONLY').upper()
        state = (bool(enabled), mode)
        if state == self._applied:
            return True

        ok = True
        if not enabled:
            ok &= self._set_dword(_HKLM, USBSTOR_KEY, 'Start', START_ENABLED)
            ok &= self._set_dword(_HKLM, WRITE_PROTECT_KEY, 'WriteProtect', 0)
            describe = "USB 存储管控已关闭（允许读写）"
        elif mode == 'BLOCK':
            ok &= self._set_dword(_HKLM, USBSTOR_KEY, 'Start', START_DISABLED)
            ok &= self._set_dword(_HKLM, WRITE_PROTECT_KEY, 'WriteProtect', 0)
            describe = "USB 存储已禁用（新插入设备不挂载，已插入需重新插拔）"
        else:
            ok &= self._set_dword(_HKLM, USBSTOR_KEY, 'Start', START_ENABLED)
            ok &= self._set_dword(_HKLM, WRITE_PROTECT_KEY, 'WriteProtect', 1)
            describe = "USB 存储已设为只读（写入会被系统拒绝）"

        if ok:
            self._applied = state
            logger.info(f"策略生效: {describe}；范围={scope or ['DISK_DRIVE']}")
        else:
            # 只在失败时告警：成功是常态，不该刷屏
            self._emit({
                'type': 'USB_POLICY_FAILED',
                'severity': 'MEDIUM',
                'message': 'USB 管控策略写入失败，可能缺少 SYSTEM 权限',
                'enabled': enabled,
                'mode': mode,
            })
        return ok

    # ---------------- 接入监控 ----------------
    def start(self) -> None:
        if platform.system() != 'Windows':
            return
        self._known = self._removable_drives()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                current = self._removable_drives()
                for drive in current - self._known:
                    self._emit({
                        'type': 'USB_DEVICE_INSERTED',
                        'severity': 'MEDIUM' if self._applied and self._applied[0] else 'LOW',
                        'message': f'检测到可移动存储接入: {drive}',
                        'device': drive,
                        'managed': bool(self._applied and self._applied[0]),
                    })
                self._known = current
            except Exception as e:
                if not self._warned:
                    logger.debug(f"可移动盘巡检失败: {e}")
                    self._warned = True
            self._stop_event.wait(self.poll_interval)

    @staticmethod
    def _removable_drives() -> set:
        drives = set()
        try:
            for part in psutil.disk_partitions(all=True):
                opts = (part.opts or '').lower()
                if 'removable' in opts or part.fstype.lower() in ('fat32', 'exfat'):
                    if part.device:
                        drives.add(part.device.rstrip('\\').upper())
        except Exception:
            return drives
        return drives

    def _emit(self, alert: dict) -> None:
        if not self.alert_callback:
            return
        try:
            alert.setdefault('timestamp', __import__('datetime').datetime.now().isoformat())
            self.alert_callback(alert)
        except Exception as e:
            logger.debug(f"USB 事件上报失败: {e}")

    def stop(self) -> None:
        self._stop_event.set()


# winreg.HKEY_LOCAL_MACHINE 在非 Windows 上不存在，这里延迟取
try:
    import winreg as _winreg
    _HKLM = _winreg.HKEY_LOCAL_MACHINE
except Exception:
    _HKLM = None
