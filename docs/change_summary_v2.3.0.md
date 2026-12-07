# v2.3.0 变更说明（2026-12-06）

> 一句话：**终端探针从"单文件 exe"改为"ZIP 安装包"，装上即自带开机自启与故障重启。**
> 提交：`80ddd49` ｜ 影响范围：下载中心、终端部署方式、upgrade-service

---

## 一、改了什么

| 模块 | 变更 | 对使用者的影响 |
|---|---|---|
| 分发包 | `xdr-agent-win.exe` → `xdr-agent-win.zip`（约 21.5 MB，7 个文件） | 下载后解压即得完整运行环境，不再"只拷 exe、漏掉 config" |
| 下载中心 | 按钮改「立即下载 (ZIP)」，文件名与版本号（v2.3.0）同步修正 | 页面展示与服务端实际下发一致 |
| 服务端 | `upgrade-service` 下发文件名切换为 zip，接口路径未变 | 老终端走原有升级链路，无需改配置 |
| 开机自启 | 新增 `install-service.bat` → 注册计划任务 `XDR-Agent` | 一条命令完成安装，重启后自动运行 |
| 故障重启 | 进程异常退出后 **1 分钟**自动拉起，最多 999 次 | 现场不用再守着重启探针 |
| 终端登记 | 新增 `xdr-agent-win.exe --collect-user` 独立入口 | 服务化后界面仍可弹出（原界面在会话 0 不可见） |

**ZIP 内文件**：`xdr-agent-win.exe`、`config.yaml`、`install-service.bat`、`uninstall-service.bat`、`collect-user-info.bat`、`service.ps1`、`README.txt`

---

## 二、终端部署（三步）

```bat
:: 1. 解压 xdr-agent-win.zip（建议解压到 D:\xdr-agent）
:: 2. 右键"以管理员身份运行" install-service.bat
:: 3. 双击桌面「XDR 终端登记」快捷方式，填写使用人信息
```

安装脚本会自动完成：复制文件到 `C:\Program Files\XDR-Agent` → 注册计划任务（SYSTEM 身份、开机启动、单实例、不限时长）→ 建桌面快捷方式。

**卸载**：`uninstall-service.bat`（停任务、结束进程、删任务、删快捷方式）。

**核查命令**：`schtasks /Query /TN XDR-Agent /V`；仅看任务定义：`powershell -File service.ps1 -Action dumpxml`。

---

## 三、为什么不用 `sc create`

探针是 PyInstaller 单文件控制台程序，注册为 Windows 服务后启动返回 **1053**（未及时响应控制请求）。计划任务能达到同等效果，且不引入 nssm 等第三方依赖。

代价是**运行在会话 0**，桌面交互界面不可见——因此单独提供 `--collect-user` 入口，快捷方式以普通用户身份运行，只做登记，不启采集。

---

## 四、升级注意

1. **已在跑老 exe 的终端**：先 `taskkill /F /IM xdr-agent-win.exe`，再按上面三步重装；`.agent_token` 保留则无需重新注册。
2. **配置项**：`config.yaml` 中的 `server.url` 已在打包时写入，解压后一般不用改；改端口/地址仍以该文件为准。
3. **目录权限**：安装目录给 Users 组授了写权限（登记窗口需写 `cache.db` 与日志），如企业策略收紧需另行放行。

---

## 五、验证情况

| 项 | 结果 |
|---|---|
| 打包产物编码 | ✅ `service.ps1`/`README.txt` 带 BOM，`.bat` 为 GBK，行尾 CRLF |
| `service.ps1` 语法 | ✅ PowerShell Parser 解析 0 错误 |
| 任务 XML 断言 | ✅ SYSTEM、BootTrigger、PT1M×999、PT0S、IgnoreNew 等 8 项通过 |
| exe 双分支实测 | ✅ 未注册时提示"请先安装服务"，已注册时弹出登记表单 |
| 版本上报 | ✅ 服务端 `asset.agent_version` = `2.3.0` |
| **开机自启 / 故障重启** | ⚠️ **未实测** — 当前开发机安全策略禁用 `schtasks.exe`，需在普通终端确认一次 |

> 待确认动作：正常终端执行安装脚本 → `taskkill /F /IM xdr-agent-win.exe` → 观察 1 分钟内是否自动拉起。

---

## 六、已知限制

- 计划任务以 SYSTEM 运行，日志在 `C:\Program Files\XDR-Agent\logs`，普通用户不可写，排查需管理员权限。
- 故障重启有 1 分钟间隔，属预期行为，非"立即重启"。
- 分发包含 `config.yaml`，若现场需不同服务端地址，请在**打包时**改，而非终端解压后逐个改。

---

## 附：本次同时修复的问题（v2.2.5 累积）

- 看门狗把正常采集器误判为"僵死"（阈值 90s < 采集周期 300s），已改为按采集周期动态计算并去重。
- 告警详情补「证据明细」，可按维度展示取证结论与原始 JSON。
- 「调查取证」按钮此前是空点击，现已接 `POST /assets/{agentId}/trigger-forensics` 下发 `INTRUSION_SCAN`。
- 「误报忽略」下拉项同样无点击事件，已修复。
