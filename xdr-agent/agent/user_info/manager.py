"""
A-USER-002~004: 用户信息管理与加密存储
"""
import sqlite3
import json
import logging
import os
import threading
from cryptography.fernet import Fernet
from agent.user_info.collector_gui import UserInfoCollectorGUI
from agent.core.config import get_agent_id, get_base_path

logger = logging.getLogger('xdr-agent')
# 用 get_base_path()：打包后 __file__ 在 PyInstaller 临时目录，数据会随重启丢失
DB_PATH = os.path.join(get_base_path(), 'cache.db')

# 简单的密钥生成/管理（实际应更安全）
SECRET_KEY_PATH = os.path.join(get_base_path(), '.secret')

class UserInfoManager:
    def __init__(self, comm_manager):
        self.comm = comm_manager
        self.key = self._get_or_create_key()
        self.cipher = Fernet(self.key)
        self._init_db()

    def _get_or_create_key(self):
        if os.path.exists(SECRET_KEY_PATH):
            with open(SECRET_KEY_PATH, 'rb') as f:
                return f.read()
        else:
            key = Fernet.generate_key()
            with open(SECRET_KEY_PATH, 'wb') as f:
                f.write(key)
            return key

    def _init_db(self):
        conn = sqlite3.connect(DB_PATH)
        conn.execute('''
            CREATE TABLE IF NOT EXISTS user_info (
                agent_id TEXT PRIMARY KEY,
                encrypted_data BLOB NOT NULL,
                updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
        ''')
        conn.commit()
        conn.close()

    def check_and_collect(self):
        """检查是否存在用户信息，不存在则弹窗采集"""
        agent_id = get_agent_id()
        if not agent_id:
            return

        conn = sqlite3.connect(DB_PATH)
        row = conn.execute('SELECT encrypted_data FROM user_info WHERE agent_id=?', (agent_id,)).fetchone()
        conn.close()

        if not row:
            # 后台线程弹窗：不阻塞 Agent 主流程，用户不填也不会让采集/心跳停摆
            if self._gui_disabled():
                logger.info("未发现用户信息，但已禁用弹窗（无人值守/自动化验证模式），跳过采集窗口")
                return
            logger.info("未发现用户信息，后台弹出采集窗口")
            self._launch_gui_async()
        else:
            # 本地已有用户信息：启动时主动补报一次，避免“首次上报失败后永久丢失”
            logger.info("已存在用户信息，执行启动补报")
            threading.Thread(target=self._report_with_retry, daemon=True).start()

    @staticmethod
    def _gui_disabled() -> bool:
        """是否禁用采集窗口。

        自动化验证/无人值守场景必须关掉 GUI：探针是 console=False 打包的，
        每次启动无用户信息就会弹「资产登记」tkinter 窗口并抢焦点，
        批量跑用例时会反复弹窗把桌面占满（2026-12-16 实际发生过，用户被迫强制关机）。
        关闭方式（任一即可）：
          - 环境变量 XDR_NO_GUI=1
          - config.yaml: user_info.skip_gui: true
        """
        if str(os.environ.get('XDR_NO_GUI', '')).strip() in ('1', 'true', 'True', 'yes'):
            return True
        try:
            from agent.core.config import get_bool
            return get_bool('user_info.skip_gui')
        except Exception:
            return False

    def _launch_gui_async(self):
        def _run():
            try:
                import tkinter
                # 检查是否能初始化，防止无 DISPLAY 或 XP 等老旧环境崩溃
                probe = tkinter.Tk()
                probe.withdraw()
                probe.destroy()

                gui = UserInfoCollectorGUI(self.save_and_report)
                gui.run()
            except Exception as e:
                logger.warning(f"GUI 环境不可用 (可能是无界面环境或缺少依赖): {e}")
                # 无界面环境下可在此处扩展到命令行采集或其他静默模式

        threading.Thread(target=_run, daemon=True).start()

    def _report_with_retry(self):
        """把本地已有的用户信息重新上报（服务端按 agentId 幂等覆盖）"""
        data = self.get_user_info()
        if not data:
            return
        agent_id = get_agent_id()
        try:
            self.comm.post(f'/api/v1/assets/{agent_id}/asset-user', data, compress=False)
            logger.info("用户信息补报完成")
        except Exception as e:
            logger.warning(f"用户信息补报失败，已进入补传队列: {e}")

    def save_and_report(self, data, block=True):
        """加密存储并上报后端

        block=False 时仅落本地库、把上报丢到后台线程，供 GUI 使用，
        避免断网时窗口被 HTTP 超时卡住。
        """
        agent_id = get_agent_id()
        encrypted_data = self.cipher.encrypt(json.dumps(data).encode())

        conn = sqlite3.connect(DB_PATH)
        conn.execute('INSERT OR REPLACE INTO user_info (agent_id, encrypted_data) VALUES (?, ?)',
                     (agent_id, encrypted_data))
        conn.commit()
        conn.close()

        def _post():
            try:
                # 上报后端 S-ASSET-008
                self.comm.post(f'/api/v1/assets/{agent_id}/asset-user', data, compress=False)
                logger.info("资产用户信息已保存并上报")
            except Exception as e:
                logger.warning(f"资产用户信息上报失败，已进入补传队列: {e}")

        if block:
            _post()
        else:
            threading.Thread(target=_post, daemon=True).start()
            logger.info("资产用户信息已保存，上报转入后台")

    def get_user_info(self):
        agent_id = get_agent_id()
        conn = sqlite3.connect(DB_PATH)
        row = conn.execute('SELECT encrypted_data FROM user_info WHERE agent_id=?', (agent_id,)).fetchone()
        conn.close()
        
        if row:
            decrypted = self.cipher.decrypt(row[0])
            return json.loads(decrypted)
        return None
