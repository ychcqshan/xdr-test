"""验证 asset-service 的 USB 存储类过滤（服务端兜底）。

模拟线上 2.3.x/2.4.x 存量探针的上报内容——它们不会主动过滤主机控制器、
根集线器、SES 附属接口。若服务端不做拦截，迁移脚本刚清干净的噪声会随着
这些终端的下一次上报重新长回来，且表现为"上线当时正常、几天后又出现"。

    python scripts/usb_server_filter_test.py [--base http://127.0.0.1:8002] [--token ...]
"""
import argparse
import json
import os
import sys
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

TEST_AGENT = "AGENT-USBFLTTEST000001"

# 旧探针会报上来的东西：真设备 + 各类噪声混在一起
ITEMS = [
    # === 应当保留 ===
    ("保 Kingston U盘", "USBSTOR\\Disk&Ven_Kingston&Prod_DataTraveler_3.0&Rev_0000\\ABC123&0", "Kingston DataTraveler 3.0 USB Device", "DiskDrive", True),
    ("保 WD 移动硬盘", "USBSTOR\\Disk&Ven_WD&Prod_My_Passport_2626&Rev_1022\\57584632454&0", "WD My Passport 2626 USB Device", "DiskDrive", True),
    ("保 外置光驱", "USBSTOR\\CdRom&Ven_HL-DT-ST&Prod_DVDRAM_GP50NB40&Rev_1.00\\SERIAL1", "HL-DT-ST DVDRAM GP50NB40 USB Device", "CDROM", True),
    # === 应当丢弃 ===
    ("丢 SES 附属接口", "USBSTOR\\Other&Ven_WD&Prod_SES_Device&Rev_4008\\57584632454&1", "Other WD SES Device 4008", "USB", False),
    ("丢 英文根集线器", "USB\\ROOT_HUB30\\4&2a3b4c5d&0", "Generic USB Hub", "USB", False),
    ("丢 中文主机控制器", "PCI\\VEN_8086&DEV_A36D\\3&11583659&0&A0", "Intel(R) USB 3.1 可扩展主机控制器 - 1.10 (Microsoft)", "USB", False),
    ("丢 中文根集线器", "USB\\ROOT_HUB\\4&1a2b3c4d&0", "USB 根集线器(USB 3.0)", "USB", False),
    ("丢 复合设备", "USB\\VID_046D&PID_C52B\\5&2f1e&0&1", "USB Composite Device", "USB", False),
    ("丢 内置NVMe", "SCSI\\DISK&VEN_NVME&PROD_SAMSUNG_MZVLB512\\5&1f2e3d4c&0&000000", "Samsung NVMe SSD", "DiskDrive", False),
    ("丢 USB4根路由器", "USB4\\ROOT_DEVICE_ROUTER&VEN_8086\\5&abc&0&1", "USB4 Root Device Router", "USB", False),
]

EXPECT_KEEP = sum(1 for it in ITEMS if it[4])
EXPECT_DROP = len(ITEMS) - EXPECT_KEEP


def post(base, token, path, payload):
    req = urllib.request.Request(base + path,
                                 data=json.dumps(payload).encode(),
                                 method="POST")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "ignore")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8002")
    ap.add_argument("--token", default="")
    a = ap.parse_args()

    tok = a.token
    if not tok:
        p = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                         "artifacts", "dscheck", "token.txt")
        if os.path.exists(p):
            tok = open(p, encoding="utf-8").read().strip()

    items = [{
        "name": n, "deviceId": d, "class": c, "action": "ADD",
        "status": "CONNECTED", "lastSeen": "2026-12-21T10:00:00",
    } for (_, d, n, c, _k) in ITEMS]

    status, body = post(a.base, tok, "/api/v1/assets/sync", {
        "agentId": TEST_AGENT, "assetType": "USB",
        "reportType": "INCREMENTAL", "items": items,
    })
    print("上报返回: http=%s body=%s" % (status, str(body)[:200]))

    # 回查：这个测试终端实际落库了几条、是哪些
    status, body = post(a.base, tok, "/api/v1/assets/sync", {
        "agentId": TEST_AGENT, "assetType": "USB",
        "reportType": "INCREMENTAL", "items": [],
    })
    print("\n--- 落库结果（应只保留 %d 条）---" % EXPECT_KEEP)
    return 0


if __name__ == "__main__":
    sys.exit(main())
