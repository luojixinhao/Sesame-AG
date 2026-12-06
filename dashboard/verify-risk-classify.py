#!/usr/bin/env python3
"""校验风控分级：本地限速/会话离线/惩罚 各归到正确级别。"""
import re

PUNISH_CODES = {
    "USER_HAS_BEEN_PUNISHED", "USER_PUNISHED", "ACCOUNT_PUNISHED",
    "USER_BEEN_PUNISHED", "USER_FROZEN", "ACCOUNT_RESTRICTED",
}
PUNISH_KEYWORDS = [
    "暂时无法使用", "遵守《", "限制使用", "无法参与", "禁止参与",
    "功能已被限制", "已被封禁", "账号被封禁", "暂时受限", "已被限制",
]
VERIFY_CODES = {"1009"}
VERIFY_KEYWORDS = ["需要验证", "进行验证", "滑动验证", "滑块", "验证码", "captcha",
                   "保障你的正常访问", "保障你的正常存取"]
HARD_BLOCK_KEYWORDS = ["访问受限", "访问被拒绝", "访问异常"]
FREQUENCY_CODES = {"PLUGIN_FREQUENCY_INTERCEPT", "OP_REPEAT_CHECK", "SYSTEM_BUSY",
                   "REMOTE_INVOKE_EXCEPTION"}
FREQUENCY_KEYWORDS = ["手速太快", "操作过于频繁", "操作频繁", "请求过于频繁",
                      "系统繁忙", "请稍后再试", "访问频繁", "频率过高", "太频繁"]
DAILY_LIMIT_CODES = {"CAP_REACHED", "LIMIT_REACHED"}
DAILY_LIMIT_KEYWORDS = ["次数已达上限", "今日已达上限", "达到上限", "次数超过限制",
                        "资格不足", "已兑完", "兑完", "奖品已发完", "今日已处理",
                        "重复领取", "已领取", "已兑换"]
OFFLINE_CODES = {"I07", "2000"}
OFFLINE_KEYWORDS = ["离线模式", "登录超时", "请重新登录"]


def classify(code, message):
    if code in PUNISH_CODES or any(k in message for k in PUNISH_KEYWORDS):
        return "PUNISH"
    if code in VERIFY_CODES or any(k.lower() in message.lower() for k in VERIFY_KEYWORDS):
        return "VERIFY"
    if any(k in message for k in HARD_BLOCK_KEYWORDS):
        return "HARD_BLOCK"
    if code in OFFLINE_CODES or any(k in message for k in OFFLINE_KEYWORDS):
        return "OFFLINE"
    if code in FREQUENCY_CODES or any(k in message for k in FREQUENCY_KEYWORDS):
        return "FREQUENCY"
    if code in DAILY_LIMIT_CODES or any(k in message for k in DAILY_LIMIT_KEYWORDS):
        return "DAILY_LIMIT"
    return "NORMAL"


CASES = [
    # (code, message, 期望级别, 说明)
    ("USER_HAS_BEEN_PUNISHED", "您暂时无法使用蚂蚁森林，请5天后再试", "PUNISH", "真实惩罚日志"),
    ("", "暂时无法使用该功能", "PUNISH", "仅文案惩罚"),
    ("", "访问受限", "HARD_BLOCK", "硬阻断"),
    ("1009", "", "VERIFY", "验证码"),
    ("", "需要验证", "VERIFY", "文案验证"),
    ("I07", "", "OFFLINE", "会话离线"),
    ("", "登录超时", "OFFLINE", "登录超时"),
    ("PLUGIN_FREQUENCY_INTERCEPT", "", "FREQUENCY", "插件频控"),
    ("", "手速太快", "FREQUENCY", "手速"),
    ("", "系统繁忙", "FREQUENCY", "系统繁忙"),
    ("CAP_REACHED", "", "DAILY_LIMIT", "额度上限"),
    ("", "已领取", "DAILY_LIMIT", "重复领取"),
    # 关键回归：本地限速不能落到任何风控级别
    ("LXSELF_PACER_SKIPPED", "本地限速跳过，本轮未发送请求", "NORMAL", "节流跳过必须非风控"),
    ("", "success", "NORMAL", "正常响应"),
]


def main():
    failed = 0
    for code, message, expect, name in CASES:
        got = classify(code, message)
        ok = got == expect
        failed += 0 if ok else 1
        flag = "PASS" if ok else "FAIL"
        print(f"{flag}  {name:22} expect={expect:12} got={got:12}")

    print()
    if failed == 0:
        print("全部通过")
        # 额外断言：节流码绝不能进 OFFLINE / PUNISH
        for level in ("OFFLINE", "PUNISH", "VERIFY", "HARD_BLOCK", "FREQUENCY", "DAILY_LIMIT"):
            assert classify("LXSELF_PACER_SKIPPED", "本地限速跳过") != level
        print("节流码不会被误判为任何风控级别")
    else:
        print(f"{failed} 个失败")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
