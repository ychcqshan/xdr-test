#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""看门狗「按模块周期判僵死」回归测试。

背景（这是本测试存在的唯一理由）：
    periodic_forensic 每 3600s 跑一轮，每轮结束时心跳一次。而看门狗阈值是
    max(180, 采集周期×1.5) = 450s，且每 30s 扫一次。于是每轮取证结束约 8 分钟后，
    Forensic 必然被判"连续 2 轮僵死"，整个探针主动退出。
    实测两轮：03:06:49 → 03:14:07 退出、04:19:28 → 04:26:29 退出，100% 复现。

这些用例不使用 time.sleep 做真实等待——那会让测试跑 9 分钟且不可靠。
改为直接改写 _health_check_registry 里的时间戳来"伪造时间流逝"，
断言 _check_modules 在这之后**是否**触发退出。
"""
import os
import sys
import types

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(HERE, 'xdr-agent'))

PASS = 0
FAIL = 0


def check(ok, title, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print(f'PASS {title}' + (f'  [{detail}]' if detail else ''))
    else:
        FAIL += 1
        print(f'FAIL {title}  [{detail}]')


def make_watchdog(stale_after=450):
    """构造一个不启动线程的看门狗，只为直接调 _check_modules。"""
    from agent.core.watchdog import AgentWatchdog
    # config_path 传不存在的路径：_check_config 会退化为空 hash，不影响模块判定
    wd = AgentWatchdog(config_path='/nonexistent/config.yaml', stale_after=stale_after)
    wd._fatal_reasons = []
    wd.on_fatal = lambda reason: wd._fatal_reasons.append(reason)
    return wd


def age(wd, name, seconds):
    """把某模块的最后心跳时间往前推 seconds 秒，模拟时间流逝。"""
    wd._health_check_registry[name] = wd._health_check_registry[name] - seconds


# ─────────────────────────────────────────────────────────────
# 1. 阈值换算：这是修复的核心
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)

check(wd._threshold_for('Forensic', 3600) == 5400,
      '1.1 取证(3600s) 阈值 = 3600×1.5 = 5400s（原为 450s）',
      str(wd._threshold_for('Forensic', 3600)))
check(wd._threshold_for('Collector_PROCESS', 300) == 450,
      '1.2 采集器(300s) 阈值仍为 450s，与修复前一致（不带回退）',
      str(wd._threshold_for('Collector_PROCESS', 300)))
check(wd._threshold_for('CommandHandler', 10) == 450,
      '1.3 指令处理器(10s) 不因周期短而收紧阈值，仍是全局兜底 450s',
      str(wd._threshold_for('CommandHandler', 10)))
check(wd._threshold_for('Unknown', None) == 450,
      '1.4 未声明周期的模块沿用全局阈值（向后兼容）',
      str(wd._threshold_for('Unknown', None)))
check(wd._threshold_for('Zero', 0) == 450,
      '1.5 周期为 0 视为未声明，不产生 0 阈值（否则立刻判死）',
      str(wd._threshold_for('Zero', 0)))


# ─────────────────────────────────────────────────────────────
# 2. 复现原 bug：不声明周期时，取证必然被误杀
#    这一组断言"旧行为确实会坏"，用来证明第 3 组不是空跑
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic')            # 不带 interval，等同修复前的调用方式
age(wd, 'Forensic', 451)            # 取证结束后 451 秒，远未到下一轮 3600s
wd._check_modules()
check(wd._fatal_reasons == [],
      '2.0 前置：不带周期时第一轮只告警不退出（_max_stale_cycles=2）',
      str(wd._fatal_reasons))
wd._check_modules()
check(len(wd._fatal_reasons) == 1,
      '2.1 【原 bug 复现】不带周期时，451s 后第二轮就杀掉探针（修复前行为）',
      str(wd._fatal_reasons[:1]))


# ─────────────────────────────────────────────────────────────
# 3. 修复后：同样的时间流逝，不再误杀
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic', 3600)      # 修复后的调用方式
age(wd, 'Forensic', 451)            # 取证结束后 451 秒
for _ in range(5):                  # 连扫 5 轮（150s），远超原来的 2 轮退出条件
    wd._check_modules()
check(wd._fatal_reasons == [],
      '3.1 【修复生效】取证结束 451s 后连扫 5 轮，不再退出',
      str(wd._fatal_reasons))

age(wd, 'Forensic', 3600)           # 累计 4051s，接近下一轮取证的 3600s
wd._check_modules()
check(wd._fatal_reasons == [],
      '3.2 空闲 4051s（略超一个取证周期）仍不退出，给下一轮留出余量',
      str(wd._fatal_reasons))


# ─────────────────────────────────────────────────────────────
# 4. 但真的卡死必须还能发现——放宽不等于失明
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic', 3600)
age(wd, 'Forensic', 5401)           # 超过 5400s 阈值
wd._check_modules()
check(wd._fatal_reasons == [],
      '4.0 前置：超阈值第一轮只告警（_max_stale_cycles=2）',
      str(wd._fatal_reasons))
wd._check_modules()
check(len(wd._fatal_reasons) == 1 and 'Forensic' in wd._fatal_reasons[0],
      '4.1 空闲超 5400s 时第二轮仍然退出（取证真卡死能被发现）',
      str(wd._fatal_reasons[:1]))


# ─────────────────────────────────────────────────────────────
# 5. 一个模块僵死不影响另一个模块的判定（阈值按模块独立生效）
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic', 3600)
wd.heartbeat('Collector_PROCESS', 300)
age(wd, 'Forensic', 500)            # 取证没到 5400s，安全
age(wd, 'Collector_PROCESS', 500)   # 采集器超过 450s，应被判僵死
wd._check_modules()
wd._check_modules()
check(len(wd._fatal_reasons) == 1 and 'Collector_PROCESS' in wd._fatal_reasons[0],
      '5.1 同一时刻：低周期模块被判死，高周期模块不受牵连',
      str(wd._fatal_reasons[:1]))


# ─────────────────────────────────────────────────────────────
# 6. 心跳到达后计数清零（恢复能力没被破坏）
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic', 3600)
age(wd, 'Forensic', 5401)
wd._check_modules()                 # 第 1 轮：告警
wd.heartbeat('Forensic', 3600)      # 恢复心跳
wd._check_modules()
wd._check_modules()
check(wd._fatal_reasons == [],
      '6.1 告警后心跳恢复，后续判定不再累计（不会误杀已恢复的模块）',
      str(wd._fatal_reasons))
check(wd._stale_counts.get('Forensic') is None,
      '6.2 恢复后僵死计数被清空',
      str(wd._stale_counts))


# ─────────────────────────────────────────────────────────────
# 7. health() 暴露每个模块的实际阈值（排查时不再被全局值误导）
# ─────────────────────────────────────────────────────────────
wd = make_watchdog(stale_after=450)
wd.heartbeat('Forensic', 3600)
h = wd.health()
mods = h.get('modules', {})
check(isinstance(mods.get('Forensic'), dict),
      '7.1 health().modules 每项含 idleSec/staleAfterSec', str(mods.get('Forensic')))
check(mods.get('Forensic', {}).get('staleAfterSec') == 5400,
      '7.2 health() 报出的是该模块实际阈值 5400s，而非全局 450s',
      str(mods.get('Forensic', {})))


print(f'\n合计 PASS={PASS} FAIL={FAIL}')
sys.exit(1 if FAIL else 0)
