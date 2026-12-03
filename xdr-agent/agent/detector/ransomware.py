import logging
import os
import random
import string
from datetime import datetime

from watchdog.events import FileSystemEventHandler
from watchdog.observers import Observer

from agent.core.config import get_bool, get_value

logger = logging.getLogger('xdr-agent')


class HoneyfileHandler(FileSystemEventHandler):
    def __init__(self, callback, file_path):
        self.callback = callback
        self.file_path = file_path

    def on_modified(self, event):
        if not event.is_directory and os.path.abspath(event.src_path) == os.path.abspath(self.file_path):
            self.callback("MODIFIED", event.src_path)

    def on_deleted(self, event):
        if not event.is_directory and os.path.abspath(event.src_path) == os.path.abspath(self.file_path):
            self.callback("DELETED", event.src_path)

    def on_moved(self, event):
        if not event.is_directory and os.path.abspath(event.src_path) == os.path.abspath(self.file_path):
            self.callback("RENAMED", event.src_path)


class RansomwareDetector:
    """
    诱饵文件检测模块 (Honeyfiles)

    watch_dir 可通过 detector.ransomware.watch_dir 指定；留空使用 ~/Documents。
    指定目录不存在时回落到默认目录，避免因配置错误导致监控静默失效。
    """

    def __init__(self, alert_callback):
        self.alert_callback = alert_callback
        self.enabled = get_bool('detector.ransomware.enabled')

        configured_dir = str(get_value('detector.ransomware.watch_dir') or '').strip()
        if configured_dir:
            watch_dir = os.path.expandvars(os.path.expanduser(configured_dir))
            if not os.path.isdir(watch_dir):
                logger.warning(f"诱饵目录不存在，回落到默认目录: {watch_dir}")
                watch_dir = os.path.join(os.path.expanduser("~"), "Documents")
        else:
            watch_dir = os.path.join(os.path.expanduser("~"), "Documents")

        os.makedirs(watch_dir, exist_ok=True)
        self.honey_path = os.path.join(watch_dir, ".sys_cache_info")
        self.observer = Observer()

    def deploy(self):
        """创建诱饵文件；已存在则复用，不覆盖内容（避免把勒索行为误判为自身修改）"""
        if getattr(self, '_deployed', False):
            return
        self._deployed = True

        if os.path.exists(self.honey_path):
            logger.info(f"复用已有诱饵文件: {self.honey_path}")
            return
        try:
            with open(self.honey_path, "w", encoding="utf-8") as f:
                f.write("".join(random.choices(string.ascii_letters + string.digits, k=1024)))
            if os.name == 'nt':
                import ctypes
                ctypes.windll.kernel32.SetFileAttributesW(self.honey_path, 0x02)  # HIDDEN
            logger.info(f"已投放诱饵文件: {self.honey_path}")
        except Exception as e:
            logger.error(f"诱饵文件投放失败: {e}")

    def start(self):
        if not self.enabled:
            logger.info("诱饵文件检测已关闭 (detector.ransomware.enabled=false)")
            return
        self.deploy()
        event_handler = HoneyfileHandler(self._on_honey_event, self.honey_path)
        try:
            self.observer.schedule(event_handler, os.path.dirname(self.honey_path), recursive=False)
            self.observer.start()
        except Exception as e:
            logger.error(f"诱饵目录监控启动失败: {e}")

    def _on_honey_event(self, action, path):
        alert = {
            "type": "RANSOMWARE_ALERT",
            "severity": "CRITICAL",
            "rule_name": "诱饵文件被动",
            "message": f"Honeyfile {action}: {path}",
            "process": "",
            "timestamp": datetime.now().isoformat()
        }
        self.alert_callback(alert)

    def stop(self):
        try:
            self.observer.stop()
            self.observer.join(timeout=3)
        except Exception:
            pass
