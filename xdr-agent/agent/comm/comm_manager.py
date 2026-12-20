"""
A-COMM-001~008: 通信管理器
"""
import gzip
import json
import logging
import os
import platform
import shutil
import sqlite3
import threading
import time
from typing import Optional

import requests

from agent.core.config import (
    get_server_url, get_agent_id, get_agent_token, set_agent_token, set_agent_id,
    get_int, get_bool, get_value, get_base_path, get_enroll_secret,
    get_verify_tls, get_ca_bundle,
)

logger = logging.getLogger('xdr-agent')
# 必须用 get_base_path()：打包后 __file__ 指向 PyInstaller 的临时解压目录，
# 补传缓存会随进程退出一起消失。
DB_PATH = os.path.join(get_base_path(), 'cache.db')

AGENT_VERSION = '2.5.1'
AUTH_RETRY_INTERVAL = 60  # 401 重注册最小间隔（秒）
FLUSH_BATCH_SIZE = 100    # 单轮补传上限，避免长时间占用网络

# 进程内串行化 SQLite 写事务：多线程同时 INSERT 时 SQLite 的锁等待机制容易抛
# database is locked；单实例已挡住跨进程并发，这里只需一把进程级写锁。
_DB_WRITE_LOCK = threading.RLock()


class CommManager:
    """Agent与后端的通信管理"""

    def __init__(self):
        self.base_url = get_server_url().rstrip('/')
        # requests.Session 不是为多线程共享设计的；采集/心跳/指令/检测线程各自持有
        # 独立 Session（线程本地），避免连接池与 cookie 状态竞争。
        self._local = threading.local()
        self.token = get_agent_token()
        self._trust_env = get_bool('comm.trust_env')
        self._proxies = None

        # 通信参数来自 config.yaml，缺省值见 core/config.py 的 DEFAULTS
        self.retry_times = get_int('comm.retry_times', minimum=0)
        self.retry_delay = get_int('comm.retry_delay', minimum=0)
        self.compress_enabled = get_bool('comm.compress')
        self.cache_days = get_int('comm.cache_days', minimum=1)
        self.timeout = get_int('comm.timeout', minimum=1)
        self.cache_max_bytes = get_int('comm.cache_max_mb', minimum=1) * 1024 * 1024
        self.cache_max_rows = get_int('comm.cache_max_rows', minimum=1000)
        self.cache_min_free_bytes = get_int('comm.cache_min_free_mb', minimum=0) * 1024 * 1024

        # 管控流量默认直连：requests 默认 trust_env=True 会读取 HTTP_PROXY / HTTPS_PROXY
        # 以及 Windows 注册表代理。终端上装了 Clash 之类代理软件时，上报会被劫持到
        # 127.0.0.1:7897，现象是 Read timed out（连接建得起来但拿不到响应），
        # 而补传/重试只会把事件堆在本地库里。需要走代理时显式配 comm.proxy。
        proxy = (get_value('comm.proxy') or '')
        proxy = proxy.strip() if isinstance(proxy, str) else ''
        if proxy:
            self._proxies = {'http': proxy, 'https': proxy}
            logger.info(f"Agent 使用显式代理: {proxy} -> {self.base_url}")
        elif not self._trust_env:
            env_proxy = (os.environ.get('HTTP_PROXY') or os.environ.get('http_proxy')
                         or os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy'))
            if env_proxy:
                logger.info(
                    f"检测到系统代理 {env_proxy}，Agent 管控流量改为直连 {self.base_url}"
                    f"（确需代理请在 config.yaml 配置 comm.proxy）"
                )

        self._auth_lock = threading.Lock()
        self._flush_lock = threading.Lock()
        self._last_register_attempt = 0.0

        # 注册凭证与 TLS 校验策略。这两项决定"能不能注册成功"与"上报是否可被窃听"，
        # 在启动时就解析一次，避免每条请求都读配置。
        self._enroll_secret = get_enroll_secret()
        self._verify_tls = get_verify_tls()
        self._ca_bundle = get_ca_bundle()

        # 先创建主线程的 Session，早失败早暴露
        _ = self.session
        self._init_cache_db()
        self._warn_transport()

    def _warn_transport(self):
        """启动时把传输层与注册凭证的状态一次性说清楚。

        这两条是现场排障最容易卡住的地方：
        - 明文 HTTP：凭证与全部上报内容（进程命令行、外联 IP）在网络上可读；
        - 缺注册凭证：注册会被服务端拒绝，且日志只显示 HTTP 401，
          现场很容易误判成"地址配错了"。
        """
        if self.base_url.startswith('http://'):
            logger.warning(
                "当前使用明文 HTTP 传输 Agent 凭证与上报数据，攻击者可在链路上直接读取。"
                "生产环境请将 agent.server_url 改为 https://")
        elif not self._verify_tls:
            logger.warning(
                "已关闭 TLS 证书校验（agent.verify_tls=false）：链路可被中间人解密与篡改。"
                "自签证书场景请改用 agent.ca_bundle 指向 CA 证书")
        elif self._ca_bundle and not os.path.exists(self._ca_bundle):
            logger.error(
                f"配置的 CA 证书不存在: {self._ca_bundle}，将回落到系统信任库；"
                f"若服务端为自签证书，注册与上报都会因证书校验失败而被拒绝")

        if not self._enroll_secret:
            logger.warning(
                "本机未配置注册凭证（agent.enroll_secret / XDR_ENROLL_SECRET）。"
                "服务端启用校验时注册会被拒绝（HTTP 401）——请先向运维确认服务端"
                "XDR_ENROLL_SECRET 的取值，再写入配置或设置环境变量")

    @property
    def session(self) -> requests.Session:
        """每个线程独立 Session（含各自连接池），headers/代理/TLS 配置一致"""
        sess = getattr(self._local, 'session', None)
        if sess is None:
            sess = requests.Session()
            sess.headers.update({'Content-Type': 'application/json'})
            sess.trust_env = self._trust_env
            if self._proxies:
                sess.proxies = dict(self._proxies)
            # verify 是 requests 的会话级开关，落在 Session 上而不是逐次请求里：
            # 项目里所有上报、轮询、下载都复用这些 Session，任何一处漏传 verify
            # 都会变成"偶尔能校验、偶尔不校验"，比统一不校验更危险。
            sess.verify = self._ca_bundle if (self._ca_bundle and os.path.exists(self._ca_bundle)) \
                else self._verify_tls
            self._local.session = sess
        return sess

    def _connect(self):
        """统一 SQLite 连接：WAL + busy_timeout + synchronous=NORMAL。

        WAL 让补传读取不挡事件写入；busy_timeout 避免短时锁竞争直接抛
        database is locked；单写锁在 Python 层再做一层串行化。
        """
        conn = sqlite3.connect(DB_PATH, timeout=10)
        try:
            conn.execute('PRAGMA busy_timeout=5000')
            conn.execute('PRAGMA journal_mode=WAL')
            conn.execute('PRAGMA synchronous=NORMAL')
        except sqlite3.DatabaseError:
            conn.close()
            raise
        return conn

    def _init_cache_db(self):
        """初始化本地SQLite缓存，坏库自愈

        终端上 cache.db 被断电写坏、磁盘写满截断、或被杀软隔离后，sqlite 打开会抛
        DatabaseError('file is not a database')。原实现直接抛出，导致探针启动即退出，
        且每次重启都退出——现场表现是"装上没反应"，只能人工删库。
        这里改为备份坏文件后重建：代价仅是丢掉历史补传队列，探针本身继续工作。
        """
        try:
            self._ensure_cache_schema()
        except sqlite3.DatabaseError as e:
            backup = '%s.corrupt-%s' % (DB_PATH, time.strftime('%Y%m%d-%H%M%S'))
            try:
                os.replace(DB_PATH, backup)
                logger.error(f"本地缓存库损坏（{e}），已备份为 {backup} 并重建")
            except OSError as be:
                logger.error(f"本地缓存库损坏（{e}），备份失败 {be}，直接重建")
                try:
                    os.remove(DB_PATH)
                except OSError:
                    pass
            self._ensure_cache_schema()

    def _ensure_cache_schema(self):
        conn = self._connect()
        try:
            conn.execute('''
                CREATE TABLE IF NOT EXISTS event_cache (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    endpoint TEXT NOT NULL,
                    payload TEXT NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
            ''')
            conn.execute('CREATE INDEX IF NOT EXISTS idx_event_cache_created '
                         'ON event_cache(created_at)')
            conn.commit()
        finally:
            conn.close()

    def has_token(self) -> bool:
        return bool(self.token)

    def _headers(self, extra: dict = None) -> dict:
        headers = {}
        if self.token:
            headers['Authorization'] = f'Bearer {self.token}'
        if extra:
            headers.update(extra)
        return headers

    def register_agent(self, agent_id: str = None) -> Optional[str]:
        """
        注册 Agent 并换取 JWT。服务端会校验/分配 agentId，令牌有效期 30 天。
        """
        agent_id = agent_id or get_agent_id()
        if not agent_id:
            logger.warning("缺少 agentId，无法注册 Agent")
            return None

        payload = {
            'agentId': agent_id,
            'hostname': platform.node(),
            'osType': platform.system().upper(),
            'cpuArch': platform.machine(),
            'agentVersion': AGENT_VERSION,
        }
        try:
            headers = {}
            if self._enroll_secret:
                headers['X-Enroll-Secret'] = self._enroll_secret
            resp = self.session.post(
                f"{self.base_url}/api/v1/auth/agent/register",
                json=payload,
                headers=headers,
                timeout=self.timeout
            )
            # 401/403 需要给出可操作的提示，而不是笼统的"注册失败"：
            # 这是部署阶段最常见的阻塞点，日志含糊会直接导致现场反复试错。
            if resp.status_code in (401, 403):
                logger.error(
                    f"注册被拒绝（HTTP {resp.status_code}）：注册凭证无效或缺失。"
                    f"请核对 agent.enroll_secret 与服务端 XDR_ENROLL_SECRET 是否一致")
                return None
            if resp.status_code == 503:
                logger.error(
                    f"注册被拒绝（HTTP 503）：服务端未配置注册密钥。"
                    f"请让运维在服务端设置环境变量 XDR_ENROLL_SECRET 后重启 auth-service")
                return None
            resp.raise_for_status()
            body = resp.json()
            data = body.get('data') or {}
            token = data.get('token')
            returned_id = data.get('agentId')

            if not token:
                logger.warning(f"Agent 注册响应缺少 token: {body}")
                return None

            if returned_id and returned_id != agent_id:
                logger.info(f"服务端分配了新的 AgentID: {agent_id} -> {returned_id}")
                set_agent_id(returned_id)
                agent_id = returned_id

            self.token = token
            set_agent_token(token)
            logger.info(f"Agent 注册成功，凭证已保存: {agent_id}")
            return token
        except Exception as e:
            logger.warning(f"Agent 注册失败: {e}")
            return None

    def _try_register(self) -> bool:
        """401 时重注册，带最小间隔避免请求风暴"""
        now = time.time()
        with self._auth_lock:
            if now - self._last_register_attempt < AUTH_RETRY_INTERVAL:
                return False
            self._last_register_attempt = now
        return bool(self.register_agent())

    def _request(self, method: str, endpoint: str, **kwargs):
        """统一请求入口：自动附带 Bearer Token，401 时重注册并重试一次"""
        url = f"{self.base_url}{endpoint}"
        timeout = kwargs.pop('timeout', self.timeout)
        extra_headers = kwargs.pop('headers', None)

        resp = self.session.request(
            method, url, headers=self._headers(extra_headers), timeout=timeout, **kwargs
        )
        if resp.status_code == 401:
            logger.warning(f"请求 {endpoint} 返回 401，尝试重新注册 Agent")
            if self._try_register():
                resp = self.session.request(
                    method, url, headers=self._headers(extra_headers), timeout=timeout, **kwargs
                )
        return resp

    def post(self, endpoint: str, data: dict, compress: bool = True,
             cache_on_failure: bool = True) -> Optional[dict]:
        """
        发送POST请求，失败时缓存到本地
        A-COMM-002: GZIP压缩（受 comm.compress 开关控制）
        A-COMM-005: 断网续传（失败写入本地缓存，由 flush_cache 补传）
        重试次数与间隔来自 config.yaml 的 comm.retry_times / comm.retry_delay
        """
        payload = json.dumps(data)
        last_error = None

        for attempt in range(1, self.retry_times + 2):  # 首次 + 重试
            try:
                headers = {}
                if compress and self.compress_enabled:
                    body = gzip.compress(payload.encode('utf-8'))
                    headers['Content-Encoding'] = 'gzip'
                else:
                    body = payload.encode('utf-8')

                resp = self._request('POST', endpoint, data=body, headers=headers)
                # 4xx（除 408/429）属于请求本身有问题，重试没有意义
                if 400 <= resp.status_code < 500 and resp.status_code not in (408, 429):
                    logger.warning(f"发送被拒绝 {endpoint}: HTTP {resp.status_code}")
                    return None
                resp.raise_for_status()
                return resp.json()
            except Exception as e:
                last_error = e
                if attempt <= self.retry_times:
                    logger.warning(
                        f"发送失败 {endpoint}（第 {attempt} 次），{self.retry_delay}s 后重试: {e}"
                    )
                    time.sleep(self.retry_delay)

        logger.warning(f"发送最终失败 {endpoint}: {last_error}")
        if cache_on_failure:
            logger.warning("已缓存到本地，等待网络恢复后补传")
            self._cache_event(endpoint, payload)
        return None

    def get(self, endpoint: str, params: dict = None) -> Optional[dict]:
        """发送GET请求"""
        try:
            resp = self._request('GET', endpoint, params=params)
            resp.raise_for_status()
            return resp.json()
        except Exception as e:
            logger.warning(f"GET失败 {endpoint}: {e}")
            return None

    def post_json(self, endpoint: str, payload, cache_on_failure: bool = False) -> Optional[dict]:
        """
        发送任意 JSON 结构（dict / list）的 POST。
        与 post() 的区别：不压缩、不进入事件补传队列，适合基线快照这类可重放的周期性数据。
        """
        body = json.dumps(payload, ensure_ascii=False)
        try:
            resp = self._request('POST', endpoint, data=body.encode('utf-8'))
            if resp.status_code >= 400:
                logger.warning(f"POST 被拒绝 {endpoint}: HTTP {resp.status_code}")
                return None
            return resp.json()
        except Exception as e:
            logger.warning(f"POST 失败 {endpoint}: {e}")
            if cache_on_failure:
                self._cache_event(endpoint, body)
            return None

    def heartbeat(self, asset_data: dict):
        """A-COMM-004: 心跳上报"""
        agent_id = get_agent_id()
        data = {**asset_data, 'agentId': agent_id}
        result = self.post('/api/v1/heartbeat', data, compress=False, cache_on_failure=False)
        if result:
            logger.info(f"心跳上报成功: {agent_id}")
        return result

    def report_event(self, event_type: str, event_data: dict, priority: str = 'LOW'):
        """A-COMM-003: 分级上报事件"""
        data = {
            'agentId': get_agent_id(),
            'eventType': event_type,
            'eventData': event_data,
            'priority': priority,
        }
        return self.post('/api/v1/events', data, compress=False)

    def flush_cache(self):
        """恢复网络后补传缓存数据"""
        if not self._flush_lock.acquire(blocking=False):
            logger.debug("已有补传任务在执行，跳过本轮")
            return

        conn = None
        try:
            conn = self._connect()
            # 先丢弃超过 cache_days 的陈旧事件：补传是为了断网恢复，重放几个月前的
            # 数据只会污染服务端时间线（事件自带老 timestamp，容易被误读为当前告警）
            expired = conn.execute(
                "DELETE FROM event_cache WHERE created_at < datetime('now', ?)",
                (f'-{self.cache_days} days',)
            ).rowcount
            if expired:
                conn.commit()
                logger.info(f"丢弃过期缓存事件 {expired} 条（超过 {self.cache_days} 天）")

            cursor = conn.execute(
                'SELECT id, endpoint, payload FROM event_cache ORDER BY created_at LIMIT ?',
                (FLUSH_BATCH_SIZE,)
            )
            rows = cursor.fetchall()

            success_ids = []
            for row_id, endpoint, payload in rows:
                try:
                    data = json.loads(payload)
                    resp = self._request('POST', endpoint, json=data, timeout=self.timeout)
                    if resp.status_code < 400:
                        success_ids.append(row_id)
                except Exception:
                    break  # 网络又断了，停止补传

            if success_ids:
                placeholders = ','.join('?' * len(success_ids))
                conn.execute(f'DELETE FROM event_cache WHERE id IN ({placeholders})', success_ids)
                conn.commit()
                logger.info(f"补传缓存数据 {len(success_ids)} 条")
        except Exception as e:
            logger.warning(f"补传缓存失败: {e}")
        finally:
            if conn:
                conn.close()
            self._flush_lock.release()

    def _cache_limits(self, conn):
        """缓存容量兜底：行数或体积超限时丢弃最旧事件，避免 7 天离线写满终端磁盘"""
        try:
            row_count = conn.execute('SELECT COUNT(*) FROM event_cache').fetchone()[0]
        except Exception:
            return
        remove = 0
        if row_count > self.cache_max_rows:
            remove = row_count - self.cache_max_rows
        else:
            try:
                size = os.path.getsize(DB_PATH) if os.path.exists(DB_PATH) else 0
            except OSError:
                size = 0
            if size > self.cache_max_bytes:
                want = max(100, min(row_count, max(self.cache_max_rows // 10, 100)))
                remove = want
                logger.warning(
                    f"缓存库体积 {size / 1048576:.1f}MB 超过上限 "
                    f"{self.cache_max_bytes / 1048576:.0f}MB，丢弃最旧 {want} 条")
        if remove > 0:
            conn.execute(
                'DELETE FROM event_cache WHERE id IN '
                '(SELECT id FROM event_cache ORDER BY id LIMIT ?)', (int(remove),))
            logger.warning(f"缓存超过容量上限（{row_count} 行），已丢弃最旧 {remove} 条")

    def get_pending_commands(self) -> list:
        """获取待执行的处置指令"""
        endpoint = f"/api/v1/policies/commands/pending/{get_agent_id()}"
        resp = self.get(endpoint)
        if resp and resp.get('code') == 200:
            return resp.get('data', [])
        return []

    def update_command_status(self, command_id: str, status: str, error: str = None):
        """反馈指令执行结果"""
        endpoint = f"/api/v1/policies/commands/{command_id}/status"
        params = {'status': status}
        if error:
            params['error'] = error

        try:
            resp = self._request('PUT', endpoint, params=params)
            return resp.status_code == 200
        except Exception as e:
            logger.error(f"反馈指令状态失败: {e}")
            return False

    def get_pending_upgrade(self) -> Optional[dict]:
        """拉取待执行的远程升级任务（含升级包元数据）；无任务返回 None"""
        agent_id = get_agent_id()
        if not agent_id:
            return None
        try:
            resp = self._request('GET', f"/api/v1/upgrades/tasks/pending/{agent_id}")
            if resp.status_code != 200:
                if resp.status_code not in (403, 404):
                    logger.warning(f"拉取升级任务失败: HTTP {resp.status_code}")
                return None
            body = resp.json()
            if body.get('code') != 200:
                return None
            return body.get('data') or None
        except Exception as e:
            logger.debug(f"拉取升级任务异常: {e}")
            return None

    def report_upgrade_status(self, status: str, progress: int = None, error: str = None) -> bool:
        """回传升级任务状态（身份由网关注入的 X-Agent-Id 决定）"""
        params = {'status': status}
        if progress is not None:
            params['progress'] = int(progress)
        if error:
            params['error'] = str(error)[:500]
        try:
            resp = self._request('POST', '/api/v1/upgrades/tasks/status', params=params)
            if resp.status_code == 200:
                return True
            logger.warning(f"回传升级状态 {status} 失败: HTTP {resp.status_code}")
            return False
        except Exception as e:
            logger.warning(f"回传升级状态 {status} 异常: {e}")
            return False

    def download_to_file(self, endpoint: str, dest_path: str, timeout: int = 300) -> bool:
        """流式下载到本地文件（自动附带令牌，401 重注册后重试一次）"""
        try:
            resp = self._request('GET', endpoint, stream=True, timeout=timeout)
            try:
                if resp.status_code != 200:
                    logger.warning(f"下载 {endpoint} 失败: HTTP {resp.status_code}")
                    return False
                with open(dest_path, 'wb') as f:
                    for chunk in resp.iter_content(chunk_size=65536):
                        if chunk:
                            f.write(chunk)
                return True
            finally:
                resp.close()
        except Exception as e:
            logger.warning(f"下载 {endpoint} 异常: {e}")
            return False

    def _cache_event(self, endpoint: str, payload: str):
        """缓存事件到本地SQLite

        调用方多在检测线程/定时任务里，缓存失败（磁盘满、库被锁超时）不能把异常
        抛回去——否则丢一次事件变成丢一个检测线程。这里吞掉异常并降级为日志。
        """
        conn = None
        try:
            # 磁盘剩余空间过低时不再继续堆积缓存，避免把系统盘写满导致整机异常
            if self.cache_min_free_bytes > 0:
                try:
                    free = shutil.disk_usage(os.path.dirname(DB_PATH) or '.').free
                    if free < self.cache_min_free_bytes:
                        logger.error(
                            f"磁盘剩余 {free / 1048576:.0f}MB 低于阈值 "
                            f"{self.cache_min_free_bytes / 1048576:.0f}MB，放弃缓存本条 {endpoint}")
                        return
                except OSError:
                    pass
            with _DB_WRITE_LOCK:
                conn = self._connect()
                conn.execute(
                    'INSERT INTO event_cache (endpoint, payload) VALUES (?, ?)',
                    (endpoint, payload)
                )
                # 清理超过 cache_days 天的缓存与超限容量
                conn.execute(
                    "DELETE FROM event_cache WHERE created_at < datetime('now', ?)",
                    (f'-{self.cache_days} days',)
                )
                self._cache_limits(conn)
                conn.commit()
        except Exception as e:
            logger.error(f"事件缓存失败，本条 {endpoint} 丢失: {e}")
        finally:
            if conn:
                conn.close()
