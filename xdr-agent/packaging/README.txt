XDR 终端探针 - Windows 部署说明
================================

压缩包内容
----------
xdr-agent-win.exe        探针主程序
config.yaml              配置文件（服务端地址等）
install-service.bat      安装为开机自启服务（需管理员）
uninstall-service.bat    卸载服务（需管理员）
collect-user-info.bat    打开终端登记窗口（普通用户即可）
service.ps1              安装脚本，被上面两个 bat 调用
README.txt               本说明

安装（管理员）
--------------
1. 把整个压缩包解压到任意目录（不要只把 exe 单独拷出来，config.yaml 必须和它同级）。
2. 右键 install-service.bat -> 以管理员身份运行。
3. 脚本会做这几件事：
   - 把文件复制到 C:\Program Files\XDR-Agent（可通过 -InstallDir 参数改）
   - 注册计划任务 XDR-Agent：以 SYSTEM 身份开机启动、进程异常退出后 1 分钟内自动重启、
     不限制执行时长、同一时间只允许一个实例
   - 在公共桌面创建「XDR 终端登记」快捷方式
   - 立即启动 Agent
4. 提示 “Agent 已运行，PID: xxxx” 即安装成功。

为什么是计划任务而不是 Windows 服务
------------------------------------
本程序是 PyInstaller 单文件控制台程序，不是 Windows 服务程序，用 sc create 注册后
启动会报 1053 错误（服务未及时响应控制请求）。计划任务能达到同样的效果：
开机自启、无需用户登录、崩溃自动重启，而且不需要 nssm 之类的第三方包装工具。

登记使用人与所属单位
--------------------
Agent 以 SYSTEM 身份运行在会话 0，界面无法弹到用户桌面，所以首次部署后需要
用户自己双击公共桌面上的「XDR 终端登记」，或运行 collect-user-info.bat。
填写完成并提交后，管理端「资产管理」里该终端的负责人、所属单位等字段就会显示。

注意：使用人姓名（username）是必填项，留空服务端会拒绝。

查看运行状态
------------
在安装目录打开 PowerShell 执行：

    powershell -ExecutionPolicy Bypass -File service.ps1 -Action status

会列出计划任务状态、上次运行结果和进程占用。
日志在安装目录下的 logs\agent.log。

卸载
----
右键 uninstall-service.bat -> 以管理员身份运行。会停止任务、结束进程、删除计划任务
和桌面快捷方式。安装目录内的文件与本地缓存不会自动删除，如需彻底清理请手动删除目录。

常见问题
--------
1. 页面看不到这台终端
   检查 config.yaml 里的 server_url 是否是管理端可达的地址（默认
   http://111.229.201.185:8000），以及终端能否访问该地址的 8000 端口。

2. 日志里出现 “网络不可达 / Read timed out”
   终端上如果装了 Clash 之类的代理软件，可能把探针上报流量劫持到本地代理。
   本程序默认不读取系统代理（comm.trust_env: false）。确需走代理时在 config.yaml
   里填 comm.proxy，例如 http://127.0.0.1:7897。

3. 需要换服务端地址
   改安装目录下的 config.yaml，然后重启任务：

       schtasks /End /TN XDR-Agent
       schtasks /Run /TN XDR-Agent

4. 想重新登记（换使用人）
   先删除安装目录下的 cache.db 中的 user_info 表记录，或直接双击登记快捷方式覆盖提交。
   服务端按 agentId 幂等覆盖，重复提交以最后一次为准。
