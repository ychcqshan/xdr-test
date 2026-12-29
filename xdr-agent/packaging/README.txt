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
   检查 config.yaml 里的 server_url 是否是管理端可达的地址，以及终端能否访问该地址的
   8000 端口。包内预填的 http://change-me.invalid:8000 是**占位值**，必须改掉 ——
   .invalid 是保留域名，永远解析不了，见下面第 3 条。

2. 日志里出现 "网络不可达 / Read timed out"
   终端上如果装了 Clash 之类的代理软件，可能把探针上报流量劫持到本地代理。
   本程序默认不读取系统代理（comm.trust_env: false）。确需走代理时在 config.yaml
   里填 comm.proxy，例如 http://127.0.0.1:7897。

3. 修改服务器地址（现场最常用）
   改安装目录下的 config.yaml（默认 C:\Program Files\XDR-Agent\config.yaml）。
   这一步有三个坑，每一个都会让"明明改了却没反应"：

   (1) 必须用管理员权限编辑。
       C:\Program Files 下普通用户只有读权限，记事本保存会提示"拒绝访问"，
       或者被系统静默重定向到虚拟存储 —— 文件看着改了，实际那台机器上的
       真实配置没动。

   (2) 保存时编码必须是 UTF-8，不能是 ANSI。
       探针按 UTF-8 严格读取配置，存成 ANSI(GBK) 后探针启动即报错退出，
       表现为"服务装了但不干活"，而日志里只有一行解码错误，很容易被忽略。
       - 记事本：另存为 -> 编码选 "UTF-8"（Win10 1703 之前默认是 ANSI，必须手动选）
       - 推荐用 VS Code / Notepad++ / 写字板，不要用老记事本
       带不带 BOM 都可以，探针能正确读取。

   (3) 改完必须重启探针，否则不生效。
       探针只在启动时读一次配置（模块级缓存），运行中改文件不会热加载。
       Ctrl+S 保存后以为就生效了，是这一步最常见的误解。

           schtasks /End /TN XDR-Agent
           schtasks /Run /TN XDR-Agent

   地址写法：必须带 http:// 或 https://，不要带末尾斜杠，端口要与平台一致。
       正确  http://192.168.1.20:8000
       错误  192.168.1.20:8000         （缺协议头，探针拒绝启动）
       末尾斜杠会被自动去掉，不影响使用。

   改完怎么验证（不需要装 Python，用探针自带自检）：

       cd "C:\Program Files\XDR-Agent"
       .\xdr-agent-win.exe --doctor

   输出是一段 JSON，看两个字段：

       "serverUrl": "http://192.168.1.20:8000"      <- 应等于你刚写的地址
       "configWarnings": []                          <- 应为空

   出现下面两种输出说明没改对，按提示修：

       配置加载失败: agent.server_url 必须以 http:// 或 https:// 开头，当前为: ...
           -> 漏了 http://

       配置加载失败: 'utf-8' codec can't decode byte 0xd7 in position 228: ...
           -> 存成 ANSI 了，按上面 (2) 另存为 UTF-8

   注意 --doctor 只读取配置、不发网络请求，所以它显示 serverUrl 正确
   不等于已经连上平台；最终以页面上能否看到这台终端为准。

4. 想重新登记（换使用人）
   先删除安装目录下的 cache.db 中的 user_info 表记录，或直接双击登记快捷方式覆盖提交。
   服务端按 agentId 幂等覆盖，重复提交以最后一次为准。
