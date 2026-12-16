# -*- coding: utf-8 -*-
"""探针远程升级执行器（Windows / Python 版）

链路：
  GET  /api/v1/upgrades/tasks/pending/{agentId}   待办任务 + 升级包元数据
  GET  /api/v1/upgrades/packages/{id}/download    升级包（zip 或 exe）
  POST /api/v1/upgrades/tasks/status              回传 DOWNLOADING/INSTALLING/SUCCESS/FAILED

安全与可靠性：
  1. 升级包必须通过服务端 SHA-256 校验，缺失校验值直接拒绝；
  2. 安装前运行新 exe `--version` 预检（Win7 上误推 Python3.12 版本会在这里拦住），
     并核对版本号与升级包一致；
  3. 替换前备份当前 exe 为 .bak，由独立批处理脚本在新进程退出后完成替换与启动；
     新进程连续 3 次启动失败自动回滚到 .bak 并拉起旧版本；
  4. 新版本启动后确认版本一致，经心跳成功后回传 SUCCESS；被回滚则回传 FAILED。
"""
import hashlib
import json
import logging
import os
import platform
import shutil
import subprocess
import sys
import time
import zipfile

from agent.core.config import get_base_path, get_bool, get_int

logger = logging.getLogger('xdr-agent')


def sha256_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(262144), b''):
            digest.update(chunk)
    return digest.hexdigest()


class UpgradeManager:
    """轮询待办升级任务、下载校验、替换自身并在重启后确认"""

    def __init__(self, comm, on_restart=None, base_dir: str = None):
        self.comm = comm
        self.on_restart = on_restart
        self.base_dir = base_dir or get_base_path()
        self.update_dir = os.path.join(self.base_dir, 'update')
        self.marker_path = os.path.join(self.update_dir, 'pending.json')
        self.enabled = get_bool('upgrade.enabled')
        self.poll_interval = get_int('upgrade.poll_interval', minimum=30)
        self._busy = False

    # ---------- 平台识别 ----------

    @staticmethod
    def _platform():
        if sys.platform.startswith('win'):
            try:
                ver = sys.getwindowsversion()
                if ver.major == 6 and ver.minor == 1:
                    return 'win7'
            except Exception:
                pass
            return 'windows'
        return sys.platform

    @staticmethod
    def _arch():
        machine = platform.machine().lower()
        return {
            'amd64': 'x86_64', 'x86_64': 'x86_64', 'x64': 'x86_64',
            'arm64': 'arm64', 'aarch64': 'arm64',
            'x86': 'x86', 'i386': 'x86', 'i686': 'x86',
        }.get(machine, machine)

    @classmethod
    def _check_compat(cls, pkg_platform, pkg_arch, agent_platform, agent_arch):
        """返回 (是否兼容, 不兼容原因)"""
        if not agent_platform.startswith('win'):
            return False, f'当前平台 {agent_platform} 不支持 Python 探针自升级（Linux/麒麟请使用 Go 探针）'
        p = str(pkg_platform or '').strip().lower()
        allowed = {'windows', 'win', 'win7'} if agent_platform == 'win7' else {'windows', 'win', 'win7'}
        if p not in allowed:
            return False, f"升级包平台为 {p or '空'}，当前终端为 {agent_platform}"
        a = str(pkg_arch or '').strip().lower()
        if a and a not in ('all', 'any', '*', agent_arch, 'amd64' if agent_arch == 'x86_64' else agent_arch):
            return False, f"升级包架构为 {a}，当前终端为 {agent_arch}"
        return True, ''

    # ---------- 启动/确认/回滚 ----------

    def _read_marker(self):
        try:
            if not os.path.exists(self.marker_path):
                return None
            with open(self.marker_path, 'r', encoding='utf-8') as f:
                data = json.load(f)
            return data if isinstance(data, dict) else None
        except Exception as e:
            logger.warning(f"读取升级标记失败（忽略）: {e}")
            return None

    def _write_marker(self, marker: dict):
        os.makedirs(self.update_dir, exist_ok=True)
        tmp = self.marker_path + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump(marker, f, ensure_ascii=False, indent=2)
        os.replace(tmp, self.marker_path)

    def _clear_marker(self):
        try:
            if os.path.exists(self.marker_path):
                os.remove(self.marker_path)
        except OSError as e:
            logger.warning(f"清理升级标记失败: {e}")

    def _finish(self, marker: dict, status: str, message: str = '', progress: int = None) -> bool:
        """回传终态并清理标记；网络失败保留标记等下一轮重试"""
        from agent.comm.comm_manager import AGENT_VERSION
        ok = self.comm.report_upgrade_status(
            status, progress=progress, error=(None if status == 'SUCCESS' else message))
        if not ok:
            logger.warning(f"升级终态 {status} 回传失败，稍后重试: {message}")
            return False
        if status == 'SUCCESS':
            logger.info(f"远程升级成功: {marker.get('fromVersion')} -> {marker.get('targetVersion')}")
            for key in ('newExe', 'downloadPath'):
                path = marker.get(key)
                if path and os.path.exists(path):
                    try:
                        os.remove(path)
                    except OSError:
                        pass
        else:
            logger.error(f"远程升级失败: {message}")
        self._clear_marker()
        return True

    def on_startup(self):
        """进程启动时处理上一次升级的收尾标记"""
        from agent.comm.comm_manager import AGENT_VERSION
        marker = self._read_marker()
        if not marker:
            return
        marker['attempts'] = int(marker.get('attempts') or 0) + 1
        target = str(marker.get('targetVersion') or '')
        if target == AGENT_VERSION:
            marker['phase'] = 'confirm'
            self._write_marker(marker)
            logger.info(f"检测到升级标记: 新版本 {AGENT_VERSION} 已启动（任务 {marker.get('taskId')}），等待心跳确认")
        else:
            marker['phase'] = 'rollback'
            self._write_marker(marker)
            logger.error(f"升级未生效: 当前版本 {AGENT_VERSION}，目标版本 {target}（已由替换脚本回滚或替换失败）")

    def confirm_after_heartbeat(self):
        """心跳成功后调用：确认升级成功"""
        from agent.comm.comm_manager import AGENT_VERSION
        marker = self._read_marker()
        if not marker:
            return
        target = str(marker.get('targetVersion') or '')
        if target == AGENT_VERSION:
            if marker.get('phase') != 'confirm':
                marker['phase'] = 'confirm'
                self._write_marker(marker)
            self._finish(marker, 'SUCCESS', progress=100)
        else:
            self._finish(marker, 'FAILED',
                         f"升级后版本仍为 {AGENT_VERSION}（目标 {target}），已回滚")

    # ---------- 轮询与执行 ----------

    def poll(self):
        if not self.enabled or self._busy:
            return
        self._busy = True
        try:
            marker = self._read_marker()
            if marker:
                # 有未完成的升级标记：只做状态收尾，不再拉新任务。
                # 必须覆盖全部三种情况，否则标记会永远留着（例如心跳已成功但回传失败）。
                from agent.comm.comm_manager import AGENT_VERSION
                target = str(marker.get('targetVersion') or '')
                if target == AGENT_VERSION and marker.get('phase') == 'confirm':
                    # 上次回传 SUCCESS 失败：重试
                    self._finish(marker, 'SUCCESS', progress=100)
                elif target != AGENT_VERSION or marker.get('phase') == 'rollback':
                    self._finish(marker, 'FAILED',
                                 f"升级后版本仍为 {AGENT_VERSION}（目标 {target}），已回滚")
                return
            task = self.comm.get_pending_upgrade()
            if task:
                self._execute(task)
        except Exception as e:
            logger.error(f"升级轮询异常: {e}")
        finally:
            self._busy = False

    @staticmethod
    def _cleanup_file(path: str):
        try:
            if path and os.path.exists(path):
                os.remove(path)
        except OSError:
            pass

    def _fail(self, message: str):
        logger.error(f"升级失败: {message}")
        self.comm.report_upgrade_status('FAILED', error=message)

    def _execute(self, task: dict):
        pkg = task.get('package') or {}
        task_id = task.get('id')
        agent_platform = self._platform()
        agent_arch = self._arch()
        if not pkg:
            self._fail('升级任务缺少升级包信息（升级包可能已被删除）')
            return
        pkg_id = pkg.get('id') or task.get('packageId')
        expected = str(pkg.get('version') or '').strip().lstrip('v')
        if not expected:
            self._fail('升级包缺少版本号')
            return

        compat, reason = self._check_compat(pkg.get('platform'), pkg.get('arch'),
                                            agent_platform, agent_arch)
        if not compat:
            self._fail(f'升级包与当前终端不匹配，拒绝安装: {reason}')
            return

        checksum = str(pkg.get('checksum') or '').strip().lower()
        if not checksum or len(checksum) != 64:
            self._fail('升级包缺少有效的 SHA-256 校验值，拒绝安装')
            return

        download_url = pkg.get('downloadUrl') or f'/api/v1/upgrades/packages/{pkg_id}/download'
        filename = os.path.basename(str(pkg.get('fileName') or f'upgrade-{expected}.bin'))
        download_path = os.path.join(self.update_dir, filename)
        new_exe = os.path.join(self.update_dir, 'xdr-agent-update.exe')

        os.makedirs(self.update_dir, exist_ok=True)
        logger.info(f"发现升级任务: 版本 {expected} 文件 {filename} 平台 {pkg.get('platform')}/{pkg.get('arch')}")
        self.comm.report_upgrade_status('DOWNLOADING', progress=5)

        if not self.comm.download_to_file(download_url, download_path, timeout=600):
            self._cleanup_file(download_path)
            self._fail('升级包下载失败')
            return

        expected_size = pkg.get('fileSize')
        if expected_size:
            try:
                actual_size = os.path.getsize(download_path)
                if actual_size != int(expected_size):
                    self._fail(f'升级包大小不一致: 期望 {expected_size} 实际 {actual_size}')
                    return
            except (OSError, ValueError):
                pass

        actual = sha256_file(download_path)
        if actual != checksum:
            self._cleanup_file(download_path)
            self._fail(f'SHA-256 校验失败，已丢弃升级包（期望 {checksum[:12]}… 实际 {actual[:12]}…）')
            return
        logger.info(f"升级包校验通过: {filename} sha256={actual[:16]}…")
        self.comm.report_upgrade_status('DOWNLOADING', progress=50)

        try:
            self._extract_executable(download_path, filename, new_exe, agent_platform)
        except Exception as e:
            self._cleanup_file(download_path)
            self._fail(f'升级包解包失败: {e}')
            return

        try:
            output = self._probe_new_exe(new_exe)
        except Exception as e:
            self._cleanup_file(new_exe)
            self._fail(f'新版本预检失败: {e}')
            return
        if expected not in output:
            self._cleanup_file(new_exe)
            self._fail(f'升级包版本不匹配: 期望 {expected}，新程序输出 {output[:120]}')
            return
        logger.info(f"新版本预检通过: {output[:120]}")

        self.comm.report_upgrade_status('INSTALLING', progress=80)
        self._install(new_exe, download_path, task, expected)

    @staticmethod
    def _extract_executable(archive_path, filename, new_exe, agent_platform):
        """zip 内挑与当前系统匹配的 exe；裸 exe 直接复制为待安装文件"""
        lower = filename.lower()
        if lower.endswith('.zip') or zipfile.is_zipfile(archive_path):
            with zipfile.ZipFile(archive_path) as zf:
                names = [i.filename for i in zf.infolist()
                         if not i.is_dir() and i.filename.lower().endswith('.exe')
                         and not os.path.basename(i.filename).startswith('.')]
                if not names:
                    raise RuntimeError('压缩包内未找到 .exe 可执行文件')
                want_win7 = (agent_platform == 'win7')

                def rank(name):
                    base = os.path.basename(name).lower()
                    return (
                        0 if ('win7' in base) == want_win7 else 1,
                        0 if 'xdr-agent' in base else 1,
                        len(base),
                    )
                chosen = sorted(names, key=rank)[0]
                with zf.open(chosen) as src, open(new_exe, 'wb') as dst:
                    shutil.copyfileobj(src, dst, 262144)
            logger.info(f"已从升级包提取可执行文件: {chosen}")
        elif lower.endswith('.exe'):
            shutil.copyfile(archive_path, new_exe)
        else:
            raise RuntimeError(f'不支持的升级包类型: {filename}')
        return new_exe

    @staticmethod
    def _probe_new_exe(new_exe: str) -> str:
        flags = getattr(subprocess, 'CREATE_NO_WINDOW', 0) if os.name == 'nt' else 0
        try:
            proc = subprocess.run([new_exe, '--version'], capture_output=True,
                                  timeout=45, creationflags=flags)
        except subprocess.TimeoutExpired:
            raise RuntimeError('新版本 --version 预检超时（45s）')
        except OSError as e:
            raise RuntimeError(f'新版本无法在本机启动: {e}')
        raw = (proc.stdout or b'') + (proc.stderr or b'')
        text = raw.decode('utf-8', 'replace').strip()
        if proc.returncode != 0:
            raise RuntimeError(f'新版本 --version 退出码 {proc.returncode}: {text[:200]}')
        return text

    @staticmethod
    def _bat_path(path: str) -> str:
        """转成批处理能正确识别的 Windows 路径。

        必须用反斜杠：Python 的 os.path.join 在本项目里会产出正斜杠形式
        （如 E:/project/x/y.exe），而 cmd 的 copy/move 把 `/` 开头的片段当命令行
        选项解析，结果是 "已复制 0 个文件 / 系统找不到指定的文件"，
        替换永远失败却看不出原因。这是升级静默失败的另一个根因。
        """
        p = os.path.abspath(path)
        if os.name == 'nt':
            p = p.replace('/', '\\')
        return p

    def _write_apply_batch(self, bat_path, target, backup, new_exe, pids):
        """pids 需包含 PyInstaller onefile 的引导父进程与 Python 子进程：
        只等子进程退出就覆盖 exe，引导父进程可能仍占用文件导致替换失败/启动旧版。

        新进程是否真起来，用启动凭证（boot.marker）判定，不能用 tasklist 按镜像名：
        同机其他目录的同名探针会命中，导致静默假成功。"""
        pid_lines = [f'set "PID{i + 1}={int(pid)}"' for i, pid in enumerate(pids[:2])]
        pid_count = len(pids[:2])

        # 等待旧进程退出。写成子程序（call）而不是内联标签：
        # 内联的 `if errorlevel 1 goto pidN_dead` 会把标签留在主流程里，
        # 下一轮从 :wait 顺序执行时会"穿过"标签后继续往下跑，跳过后续判断，
        # 导致 ALIVE 判定错乱、循环空转。
        #
        # 判定写法经实测筛选：
        # 1. 不能用 `find /I "xxx.exe"`：查不到时 tasklist 输出本地化提示
        #    "信息: 没有运行的任务匹配指定标准。"，其中含 "exe"，find 会命中，
        #    于是永远判"还活着"，等待循环空转到超时（曾导致替换一直失败）。
        # 2. 不能用 findstr 按 CSV 引号判定：/C: 后跟空串报 "缺少参数"，
        #    且引号在 bat 里极易被吃掉。
        # 3. 用"空格+数字+空格"边界匹配 PID 列，避免被内存列（"7,908 K"）
        #    或其他 PID 的子串误命中。
        # 4. 循环/子程序内变量一律 !VAR! 延迟展开，%VAR% 在解析期就被替换。
        sub_lines = [':checkalive', 'set "ALIVE="']
        for n in range(1, pid_count + 1):
            sub_lines += [
                f'tasklist /FI "PID eq !PID{n}!" 2>nul | findstr /R /C:" !PID{n}! " >nul',
                f'if errorlevel 1 goto checkalive_next{n}',
                'set "ALIVE=1"',
                f'taskkill /F /PID !PID{n}! >nul 2>&1',
                f':checkalive_next{n}',
            ]
        sub_lines += ['goto :eof', '']
        lines = [
            '@echo off',
            # 必须开延迟展开：循环体内用 %VAR% 会在解析期一次性替换，
            # 拿到的是进入循环时的旧值（实测 echo %PID1% 直接打印字面 "PID1"），
            # 导致存活判定恒错、重试计数不递增。循环内一律用 !VAR!。
            'setlocal enabledelayedexpansion',
            # 路径一律经 _bat_path 转成反斜杠形式，正斜杠会被 cmd 当命令行选项吃掉。
            f'set "TARGET={self._bat_path(target)}"',
            f'set "BAK={self._bat_path(backup)}"',
            f'set "NEW={self._bat_path(new_exe)}"',
            f'set "EXENAME={os.path.basename(target)}"',
            f'set "LOG={self._bat_path(os.path.join(self.update_dir, "apply.log"))}"',
            f'set "BOOT={self._bat_path(os.path.join(self.update_dir, "boot.marker"))}"',
            *pid_lines,
            f'cd /d "{self._bat_path(self.base_dir)}"',
            'del /f /q "!LOG!" >nul 2>&1',
            'echo [!date! !time!] apply start pids=!PID1!,!PID2!>>"!LOG!"',
            'set /a WAITN=0',
            ':wait',
            'set /a WAITN+=1',
            'if !WAITN! GTR 60 goto waittimeout',
            'call :checkalive',
            'if not defined ALIVE goto dead',
            'ping -n 2 127.0.0.1 >nul',
            'goto wait',
            ':waittimeout',
            'echo [!date! !time!] wait timeout, force continue>>"!LOG!"',
            ':dead',
            'echo [!date! !time!] old process gone, backup>>"!LOG!"',
            'ping -n 2 127.0.0.1 >nul',
            'copy /y "!TARGET!" "!BAK!" >nul 2>&1',
            'set /a RETRY=0',
            ':apply',
            'set /a RETRY+=1',
            # 变量后必须留一个空格再重定向：`!RETRY!>>"!LOG!"` 会被 cmd 当成句柄重定向
            # （1>>），数字被吃掉，日志里只剩 "apply attempt"。
            'echo [!date! !time!] apply attempt #!RETRY! >>"!LOG!"',
            # 旧进程可能还没完全释放文件句柄：copy 失败就等一会儿重试，
            # 绝不能带着失败继续 start —— 那会拉起旧版本，而旧版本同样会写启动凭证，
            # 把一次失败的替换伪装成成功。
            'set /a CP=0',
            ':copytry',
            'set /a CP+=1',
            'copy /y "!NEW!" "!TARGET!" >nul 2>&1',
            'if not errorlevel 1 goto copied',
            'if !CP! GEQ 8 goto copyfail',
            'ping -n 3 127.0.0.1 >nul',
            'goto copytry',
            ':copyfail',
            'echo   copy failed after 8 tries, errorlevel=!CP!>>"!LOG!"',
            'if !RETRY! GEQ 3 goto rollback',
            'goto apply',
            ':copied',
            'del /f /q "!BOOT!" >nul 2>&1',
            'start "" /B "!TARGET!" --boot-marker "!BOOT!"',
            'echo   started, waiting boot marker>>"!LOG!"',
            'set /a B=0',
            ':bootwait',
            'set /a B+=1',
            'ping -n 2 127.0.0.1 >nul',
            'if exist "!BOOT!" goto bootok',
            'if !B! LSS 12 goto bootwait',
            'echo   no boot marker after 24s>>"!LOG!"',
            'if !RETRY! GEQ 3 goto rollback',
            'goto apply',
            ':bootok',
            'echo   boot marker ok:>>"!LOG!"',
            'type "!BOOT!" >>"!LOG!" 2>nul',
            'echo   apply success>>"!LOG!"',
            'exit /b 0',
            ':rollback',
            'echo [!date! !time!] ROLLBACK to backup>>"!LOG!"',
            'copy /y "!BAK!" "!TARGET!" >nul 2>&1',
            'del /f /q "!BOOT!" >nul 2>&1',
            'start "" /B "!TARGET!" --boot-marker "!BOOT!"',
            'set /a B=0',
            ':rbwait',
            'set /a B+=1',
            'ping -n 2 127.0.0.1 >nul',
            'if exist "!BOOT!" goto rbok',
            'if !B! LSS 12 goto rbwait',
            'echo   rollback also dead>>"!LOG!"',
            'exit /b 1',
            ':rbok',
            'echo   rollback alive>>"!LOG!"',
            'exit /b 1',
            '',
            # 子程序放在主流程之后；主流程已用 exit /b 结束，不会顺序落入这里。
            *sub_lines,
        ]
        encoding = 'mbcs' if os.name == 'nt' else 'utf-8'
        with open(bat_path, 'wb') as f:
            f.write('\r\n'.join(lines).encode(encoding, 'replace'))

    @staticmethod
    def _self_pids(target):
        """返回所有共用该 exe 的进程 PID：当前进程 + PyInstaller onefile 引导父进程。

        onefile 打包后磁盘上只有一个 exe，但运行期是"引导父进程 + Python 子进程"
        两个进程，父进程退出前一直持有 exe 句柄。只杀子进程无法替换文件，
        只等子进程退出就 copy 也会失败。
        先按 exe 路径精确枚举（覆盖父子两个），再按父子关系兜底。
        """
        pids = [os.getpid()]
        norm_target = os.path.normcase(os.path.abspath(target))
        try:
            import psutil
        except Exception:
            return pids
        # 1) 按可执行路径精确匹配（最可靠）
        try:
            for p in psutil.process_iter(['pid', 'exe']):
                try:
                    exe = p.info.get('exe')
                    if exe and os.path.normcase(os.path.abspath(exe)) == norm_target:
                        if p.pid not in pids:
                            pids.append(p.pid)
                except Exception:
                    continue
        except Exception:
            pass
        # 2) 父子关系兜底（exe 路径读不到权限时）
        try:
            parent = psutil.Process(os.getpid()).parent()
            if parent is not None and parent.pid not in pids:
                try:
                    if os.path.normcase(os.path.abspath(parent.exe())) == norm_target:
                        pids.append(parent.pid)
                except Exception:
                    pass
        except Exception:
            pass
        return pids

    def _install(self, new_exe, download_path, task, target_version):
        from agent.comm.comm_manager import AGENT_VERSION
        if not getattr(sys, 'frozen', False):
            self._cleanup_file(new_exe)
            self._fail('当前为源码运行模式，不支持自升级（仅打包后的 exe 可替换自身）')
            return

        target = os.path.abspath(sys.executable)
        backup = target + '.bak'
        marker = {
            'taskId': task.get('id'),
            'packageId': task.get('packageId'),
            'targetVersion': target_version,
            'fromVersion': AGENT_VERSION,
            'target': target,
            'backup': backup,
            'newExe': new_exe,
            'downloadPath': download_path,
            'attempts': 1,
            'phase': 'installing',
            'startedAt': time.strftime('%Y-%m-%d %H:%M:%S'),
        }
        bat_path = os.path.join(self.update_dir, 'apply_update.bat')
        try:
            os.makedirs(self.update_dir, exist_ok=True)
            self._write_apply_batch(bat_path, target, backup, new_exe, self._self_pids(target))
            self._write_marker(marker)
            flags = 0
            if os.name == 'nt':
                # 用 CREATE_NO_WINDOW 而不是 DETACHED_PROCESS：
                # DETACHED 让 cmd 完全没有控制台，脚本里的 ping/tasklist/findstr
                # 这类控制台程序无法初始化 stdio，批处理会在第一条命令后就静默死掉
                # （实测只写出 "apply start" 就再无输出、替换永不发生）。
                # CREATE_NO_WINDOW 创建隐藏控制台，子孙进程有有效 stdout，且不弹窗。
                flags = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
            # 显式把脚本输出落到文件，便于现场排查（--boot-marker 之外的第二证据链）
            bat_log = open(os.path.join(self.update_dir, 'apply_stdout.log'), 'wb')
            subprocess.Popen(
                ['cmd.exe', '/c', bat_path],
                cwd=self.base_dir,
                creationflags=flags,
                stdin=subprocess.DEVNULL,
                stdout=bat_log,
                stderr=bat_log,
                close_fds=True,
            )
            bat_log.close()
        except Exception as e:
            self._clear_marker()
            self._cleanup_file(new_exe)
            self._fail(f'拉起升级替换脚本失败: {e}')
            return

        logger.warning(f"升级安装已启动: {AGENT_VERSION} -> {target_version}，探针退出等待替换脚本重启")
        if self.on_restart:
            self.on_restart('远程升级安装')
        else:
            logging.shutdown()
            os._exit(0)
