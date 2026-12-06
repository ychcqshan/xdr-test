"""
A-USER-001: 首次安装信息采集 GUI (tkinter)

设计要点：
1. 分组表单（组织信息 / 使用人信息），必填项带红色星号；
2. 提交后立即返回，HTTP 上报丢到后台线程，断网不会卡住窗口；
3. 窗口关闭视为“稍后填写”，不阻塞 Agent 启动。
"""
import logging
import queue
import threading
import tkinter as tk
from tkinter import ttk, messagebox

logger = logging.getLogger('xdr-agent')

# 视觉常量
BRAND = '#4F46E5'
BRAND_DARK = '#3730A3'
BG = '#F8FAFC'
CARD = '#FFFFFF'
TEXT = '#0F172A'
MUTED = '#64748B'
BORDER = '#E2E8F0'

FONT = '微软雅黑'


class UserInfoCollectorGUI:
    # (显示名, 字段名, 是否必填, 提示)
    ORG_FIELDS = [
        ('一级单位', 'unitLevel1', True, '如：某某集团有限公司'),
        ('二级单位', 'unitLevel2', True, '如：信息技术分公司'),
        ('三级单位', 'unitLevel3', False, '选填'),
        ('四级单位', 'unitLevel4', False, '选填'),
        ('所属部门', 'department', False, '如：运维部'),
    ]
    USER_FIELDS = [
        ('用户岗位', 'post', False, '如：系统管理员'),
        ('使用人', 'username', True, '真实姓名'),
        ('手机号', 'phone', True, '11 位手机号'),
        ('常用邮箱', 'email', False, '选填'),
    ]

    def __init__(self, on_submit):
        self.on_submit = on_submit
        self.entries = {}
        self._submitting = False
        self._result_q = queue.Queue()

        self.root = tk.Tk()
        self.root.title('XDR 终端安全 · 资产登记')
        self.root.configure(bg=BG)
        self.root.resizable(False, False)

        self._setup_style()
        self._create_widgets()
        # 高 DPI 下固定尺寸会把底部按钮裁掉，改为按实际内容自适应高度
        self._fit_and_center()
        self.root.protocol('WM_DELETE_WINDOW', self._on_close)

    # ---------- 布局 ----------

    def _fit_and_center(self):
        width = 460
        self.root.update_idletasks()
        height = max(self.root.winfo_reqheight() + 10, 620)
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        x = int((sw - width) / 2)
        y = int((sh - height) / 2) - 30
        self.root.geometry('%dx%d+%d+%d' % (width, height, x, max(y, 0)))

    def _setup_style(self):
        style = ttk.Style(self.root)
        try:
            style.theme_use('clam')
        except tk.TclError:
            pass
        style.configure('TEntry', fieldbackground=CARD, bordercolor=BORDER,
                        lightcolor=BORDER, darkcolor=BORDER, padding=6)
        style.map('TEntry', bordercolor=[('focus', BRAND)])
        style.configure('Hint.TLabel', background=CARD, foreground=MUTED, font=(FONT, 9))
        style.configure('Field.TLabel', background=CARD, foreground=TEXT, font=(FONT, 10))
        style.configure('Section.TLabel', background=CARD, foreground=BRAND_DARK,
                        font=(FONT, 10, 'bold'))
        style.configure('Submit.TButton', font=(FONT, 11, 'bold'), padding=(0, 9))
        style.map('Submit.TButton',
                  background=[('active', BRAND_DARK), ('!disabled', BRAND)],
                  foreground=[('!disabled', '#FFFFFF')])

    def _create_widgets(self):
        # 顶部品牌条
        header = tk.Frame(self.root, bg=BRAND, height=88)
        header.pack(fill='x')
        header.pack_propagate(False)
        tk.Label(header, text='终端资产登记', bg=BRAND, fg='#FFFFFF',
                 font=(FONT, 15, 'bold')).pack(anchor='w', padx=24, pady=(18, 0))
        tk.Label(header, text='首次运行需登记使用人与归属单位，用于资产台账与责任追溯',
                 bg=BRAND, fg='#E0E7FF', font=(FONT, 9)).pack(anchor='w', padx=24, pady=(5, 0))

        # 表单卡片
        card = tk.Frame(self.root, bg=CARD)
        card.pack(fill='both', expand=True, padx=16, pady=14)

        body = tk.Frame(card, bg=CARD)
        body.pack(fill='both', expand=True, padx=18, pady=14)

        self._section(body, '组织信息')
        for label, key, required, hint in self.ORG_FIELDS:
            self._field(body, label, key, required, hint)

        self._section(body, '使用人信息', top=10)
        for label, key, required, hint in self.USER_FIELDS:
            self._field(body, label, key, required, hint)

        # 底部操作区
        footer = tk.Frame(self.root, bg=BG)
        footer.pack(fill='x', padx=16, pady=(0, 14))

        self.status = tk.Label(footer, text='标 * 为必填项', bg=BG, fg=MUTED, font=(FONT, 9))
        self.status.pack(side='left')

        self.btn = ttk.Button(footer, text='确认并上报', style='Submit.TButton',
                              command=self._submit)
        self.btn.pack(side='right', ipadx=22)

    def _section(self, parent, title, top=0):
        tk.Label(parent, text=title, bg=CARD, fg=BRAND_DARK,
                 font=(FONT, 10, 'bold')).pack(anchor='w', pady=(top, 6))

    def _field(self, parent, label, key, required, hint):
        row = tk.Frame(parent, bg=CARD)
        row.pack(fill="x", pady=3)

        label_box = tk.Frame(row, bg=CARD, width=84)
        label_box.pack(side='left', fill='y')
        label_box.pack_propagate(False)

        if required:
            tk.Label(label_box, text='*', bg=CARD, fg='#DC2626',
                     font=(FONT, 10, 'bold')).pack(side='left')
        tk.Label(label_box, text=label, bg=CARD, fg=TEXT,
                 font=(FONT, 10), anchor='w').pack(side='left', padx=(0 if required else 7, 0))

        entry = ttk.Entry(row, style='TEntry', font=(FONT, 10))
        entry.pack(side='left', fill='x', expand=True)
        entry.insert(0, hint)
        entry.configure(foreground=MUTED)

        def on_focus_in(_e, en=entry, h=hint):
            if en.get() == h:
                en.delete(0, 'end')
                en.configure(foreground=TEXT)

        def on_focus_out(_e, en=entry, h=hint):
            if not en.get().strip():
                en.insert(0, h)
                en.configure(foreground=MUTED)

        entry.bind('<FocusIn>', on_focus_in)
        entry.bind('<FocusOut>', on_focus_out)
        self.entries[key] = (entry, hint)

    # ---------- 交互 ----------

    def _collect(self):
        data = {}
        for key, (entry, hint) in self.entries.items():
            value = entry.get().strip()
            data[key] = '' if value == hint else value
        return data

    def _submit(self):
        if self._submitting:
            return

        data = self._collect()
        missing = [label for label, key, required, _ in
                   (self.ORG_FIELDS + self.USER_FIELDS)
                   if required and not data.get(key)]
        if missing:
            messagebox.showwarning('请补充必填项', '以下必填项不能为空：\n\n' + '、'.join(missing),
                                   parent=self.root)
            return

        phone = data.get('phone', '')
        if not (phone.isdigit() and len(phone) == 11):
            messagebox.showwarning('手机号格式有误', '请输入 11 位数字手机号。', parent=self.root)
            return

        email = data.get('email', '')
        if email and ('@' not in email or '.' not in email.split('@')[-1]):
            messagebox.showwarning('邮箱格式有误', '请输入正确的邮箱地址。', parent=self.root)
            return

        for key in ['unitLevel3', 'unitLevel4', 'department', 'post', 'email']:
            if not data.get(key):
                data[key] = '-'

        self._submitting = True
        self.btn.configure(state='disabled', text='正在上报...')
        self.status.configure(text='正在提交，可稍后关闭窗口', fg=BRAND)

        # 关键：上报放后台线程，避免断网时 Tk 主线程被 HTTP 超时卡死
        threading.Thread(target=self._worker, args=(data,), daemon=True).start()
        self.root.after(120, self._poll_result)

    def _worker(self, data):
        try:
            self.on_submit(data)
            self._result_q.put(('ok', None))
        except Exception as e:  # on_submit 内部已吞异常，这里再兜一层
            self._result_q.put(('error', str(e)))

    def _poll_result(self):
        try:
            status, msg = self._result_q.get_nowait()
        except queue.Empty:
            self.root.after(120, self._poll_result)
            return

        self._submitting = False
        if status == 'ok':
            self.status.configure(text='已提交', fg='#16A34A')
            self.root.destroy()
        else:
            self.btn.configure(state='normal', text='重新上报')
            self.status.configure(text='上报失败，数据已存本地，将在网络恢复后补传', fg='#DC2626')
            messagebox.showinfo('已保存',
                                '用户信息已保存到本地。\n当前无法连接服务端，网络恢复后会自动补报。',
                                parent=self.root)
            self.root.destroy()

    def _on_close(self):
        # 关闭不视为失败：未填时下次启动会再次提示
        self.root.destroy()

    def run(self):
        self.root.mainloop()


if __name__ == '__main__':
    setup = UserInfoCollectorGUI(lambda d: print('Collected: %s' % d))
    setup.run()
