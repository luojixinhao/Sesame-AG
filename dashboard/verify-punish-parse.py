#!/usr/bin/env python3
"""验证惩罚天数解析规则，与 RiskSignal.parsePunishDuration 保持一致。"""
import re

DAY = 24 * 3600 * 1000
HOUR = 3600 * 1000
MINUTE = 60 * 1000
MIN_BLOCK = 1 * MINUTE
MAX_BLOCK = 30 * DAY

DAY_P = re.compile(r"(\d+)\s*天(?:后|後)?(?:再试|可|才能|后)")
HOUR_P = re.compile(r"(\d+)\s*(?:小时|小時|h)(?:后|後)?(?:再试|可|才能|后)")
MIN_P = re.compile(r"(\d+)\s*(?:分钟|分鐘|min)(?:后|後)?(?:再试|可|才能|后)")


def parse(msg):
    for pat, unit in ((DAY_P, DAY), (HOUR_P, HOUR), (MIN_P, MINUTE)):
        m = pat.search(msg)
        if m:
            return max(MIN_BLOCK, min(MAX_BLOCK, int(m.group(1)) * unit))
    return 0


CASES = [
    ("您暂时无法使用蚂蚁森林，请5天后再试，同时遵守《蚂蚁森林用户使用须知》", 5 * DAY, "真实日志"),
    ("请3天后再试", 3 * DAY, "基础天数"),
    ("请24小时后后再试", 24 * HOUR, "小时"),
    ("请30分钟后再试", 30 * MINUTE, "分钟"),
    ("暂时无法使用该功能", 0, "无天数→退避"),
    ("操作过于频繁", 0, "频控非惩罚"),
    ("访问受限", 0, "硬阻断非惩罚"),
    ("请100天后再试", 30 * DAY, "上限夹取"),
]


def main():
    failed = 0
    for msg, expect, name in CASES:
        got = parse(msg)
        ok = got == expect
        failed += 0 if ok else 1
        print(f"{'PASS' if ok else 'FAIL'}  {name:12} expect={expect:>12} got={got:>12}  {msg[:38]}")
    print()
    print("全部通过" if failed == 0 else f"{failed} 个失败")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
