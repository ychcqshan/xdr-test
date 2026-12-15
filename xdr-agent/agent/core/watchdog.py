import hashlib
import json
import logging
import os
import threading
import time

import yaml

logger = logging.getLogger('xdr-agent')


def _normalized_config_hash(path: str) -> str:
    """配置文件完整性摘要。

    忽略 agent.agent_id 与 agent.re_register：这两个字段由 Agent 自己注册时回写，
    不忽略会导致每次首次注册后都误报"配置被篡改"（原实现正因此一直误报）。
    其余字段（server_url、检测开关等）被外部改动仍会触发告警。
    """
    if not path or not os.path.exists(path):
        return ''
    try:
        with open(path, 'rb') as f:
            raw = f.read()
        try:
            data = yaml.safe_load(raw) or {}
            if isinstance(data, dict):
                agent = data.get('agent')
                if isinstance(agent, dict):
                    agent = dict(agent)
                    agent.pop('agent_id', None)
                    agent.pop('re_register', None)
                    data = dict(data)
                    data['agent'] = agent
            return hashlib.md5(
                json.dumps(data, sort_keys=True, ensure_ascii=False, default=str).encode('utf-8')
            ).hexdigest()
        except Exception:
            return hashlib.md5(raw).hexdigest()
    except OSError:
        return ''


class AgentWatchdog(threading.Thread):
    """
    轻量级进程守护线程：

    - 记录各模块心跳，发现模块长时间僵死先告警，连续多轮仍僵死则触发退出，
      交给 systemd / Windows 计划任务重新拉起（避免"进程活着但不出数"）；
    - 监控自身内存，超过告警阈值只记录，连续超硬阈值则退出重启；
    - 配置完整性基线：启动时记录，忽略 Agent 自己回写的字段，外部修改告警。
    """
    def __init__(self, config_path, check_interval=30, stale_after=None):
        super().__init__(name="WatchdogThread", daemon=True)
        self.config_path = config_path
        self.check_interval = check_interval
        # 僵死判定阈值：必须大于一个完整采集周期，否则每轮采集之间都必然误报
        # （曾经固定 3×30s=90s，而采集周期是 300s，导致启动 90 秒后所有采集器被批量判死）
        self.stale_after = stale_after or check_interval * 3
        self.running = True
        self._lock = threading.Lock()
        self._config_hash = _normalized_config_hash(config_path)
        self.config_changed = False
        self._health_check_registry = {}
        self._stale_counts = {}
        # 已告警过的模块，避免同一个僵死模块每 30 秒刷一条 ERROR
        self._stale_reported = set()
        self._memory_warned = False
        self._memory_high_count = 0
        self._max_stale_cycles = 2
        self.on_fatal = None
        try:
            from agent.core.config import get_int
            self.memory_warn_mb = get_int('watchdog.memory_warn_mb', minimum=50)
            self.memory_exit_mb = get_int('watchdog.memory_exit_mb', minimum=100)
        except Exception:
            self.memory_warn_mb = 150
            self.memory_exit_mb = 300

    def run(self):
        logger.info("Watchdog: 守护线程已启动")
        while self.running:
            try:
                self._check_config()
                self._check_modules()
                self._check_memory()
            except Exception as e:
                logger.error(f"Watchdog: 内部异常: {e}")
            time.sleep(self.check_interval)

    def _check_config(self):
        current_hash = _normalized_config_hash(self.config_path)
        if current_hash and self._config_hash and current_hash != self._config_hash:
            # 只告警，不覆盖基线，避免持续告警被静默吞掉；下一次合法保存由 update_baseline 重置
            if not self.config_changed:
                logger.warning(f"Watchdog: 检测到配置文件 {self.config_path} 被修改（非 Agent 回写字段）")
                self.config_changed = True
        elif current_hash and current_hash == self._config_hash and self.config_changed:
            self.config_changed = False

    def _check_modules(self):
        now = time.time()
        with self._lock:
            items = list(self._health_check_registry.items())
        for name, last_seen in items:
            if now - last_seen > self.stale_after:
                count = self._stale_counts.get(name, 0) + 1
                self._stale_counts[name] = count
                if name not in self._stale_reported:
                    logger.error(f"Watchdog: 模块 [{name}] 疑似僵死 (最后活跃: {time.ctime(last_seen)})")
                    self._stale_reported.add(name)
                if count >= self._max_stale_cycles:
                    self._fatal(f"模块 [{name}] 连续 {count} 轮未恢复心跳，主动退出等待系统拉起")
                    return
            else:
                self._stale_counts.pop(name, None)
                self._stale_reported.discard(name)

    def _check_memory(self):
        try:
            import psutil
            process = psutil.Process()
            mem_mb = process.memory_info().rss / 1024 / 1024
        except Exception:
            return
        if mem_mb > self.memory_exit_mb:
            self._memory_high_count += 1
            logger.warning(
                f"Watchdog: Agent 内存 {mem_mb:.1f}MB 超过硬阈值 {self.memory_exit_mb}MB "
                f"({self._memory_high_count}/3)")
            if self._memory_high_count >= 3:
                self._fatal(f"Agent 内存持续超限 ({mem_mb:.1f}MB > {self.memory_exit_mb}MB)，主动退出")
        else:
            self._memory_high_count = 0
            if mem_mb > self.memory_warn_mb and not self._memory_warned:
                logger.warning(f"Watchdog: Agent 内存占用偏高 ({mem_mb:.2f}MB > {self.memory_warn_mb}MB)")
                self._memory_warned = True
            elif mem_mb < self.memory_warn_mb:
                self._memory_warned = False

    def _fatal(self, reason: str):
        logger.critical(f"Watchdog: {reason}")
        self.running = False
        cb = self.on_fatal
        if cb:
            try:
                cb(reason)
                return
            except Exception as e:
                logger.error(f"Watchdog: 触发退出回调失败: {e}")
        # 没有回调（例如未进入调度循环前）时只停止自身，由主流程兜底
        self.running = False

    def heartbeat(self, module_name):
        """由各模块调用以表明存活"""
        with self._lock:
            self._health_check_registry[module_name] = time.time()
            self._stale_counts.pop(module_name, None)
            self._stale_reported.discard(module_name)

    def health(self) -> dict:
        with self._lock:
            return {
                'configChanged': self.config_changed,
                'staleAfterSec': self.stale_after,
                'modules': {k: round(time.time() - v, 1) for k, v in self._health_check_registry.items()},
            }

    def stop(self):
        self.running = False

    def _get_file_hash(self, path):
        return _normalized_config_hash(path)

    def update_baseline(self):
        """更新配置基线（当由 Agent 自行修改配置或确认合法保存后调用）"""
        self._config_hash = _normalized_config_hash(self.config_path)
        self.config_changed = False
