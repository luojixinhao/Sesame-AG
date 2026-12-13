"""校验 RiskSignal 的关键判定（与 Kotlin 实现逐条对照）。

只用标准库，验证真实回归点：
1. `code=2000 msg=登录超时 reason=访问受限` 必须判成 OFFLINE 而不是 HARD_BLOCK；
2. 结构化 code 为空时能从描述串回捞 code/method；
3. 退避阶梯为分钟级 5→10→20→40→60→120（真机 12-08：按小时冻结直接停摆整天）；
4. 本地包装的失败文案（`…，请稍后再试` + `I07`）不得升级成 PUNISH / HARD_BLOCK。
"""

import re
import sys

PUNISH_CODES = {
    "USER_HAS_BEEN_PUNISHED", "USER_PUNISHED", "ACCOUNT_PUNISHED",
    "USER_BEEN_PUNISHED", "USER_FROZEN", "ACCOUNT_RESTRICTED",
}
PUNISH_KEYWORDS = [
    "暂时无法使用", "遵遵守", "遵守《", "限制使用", "无法参与", "禁止参与",
    "功能已被限制", "已被封禁", "账号被封禁", "暂时受限", "已被限制",
]
VERIFY_CODES = {"1009"}
VERIFY_KEYWORDS = [
    "需要验证", "需要驗證", "进行验证", "進行驗證", "滑动验证", "滑塊", "滑块",
    "验证码", "驗證碼", "captcha", "保障你的正常访问", "保障你的正常存取",
]
HARD_BLOCK_KEYWORDS = [
    "访问受限", "訪問受限", "访问被拒绝", "訪問被拒絕", "访问异常", "訪問異常",
]
LOCAL_FAILURE_MARKERS = ["请稍后再试", "离线模式", "本地限速"]
FREQUENCY_CODES = {
    "PLUGIN_FREQUENCY_INTERCEPT", "OP_REPEAT_CHECK", "SYSTEM_BUSY", "REMOTE_INVOKE_EXCEPTION",
}
FREQUENCY_KEYWORDS = [
    "手速太快", "操作过于频繁", "操作频繁", "请求过于频繁", "系统繁忙", "请稍后再试",
    "访问频繁", "频率过高", "太频繁",
]
OFFLINE_CODES = {"I07", "2000"}
OFFLINE_KEYWORDS = ["离线模式", "登录超时", "请重新登录"]
BACKOFF_LADDER_MIN = [5, 10, 20, 40, 60, 120]

CODE_IN_TEXT = re.compile(r"(?:^|\s)code=([^\s|,;]+)")
METHOD_IN_TEXT = re.compile(r"(?:^|\s)(?:method|rpc)=([^\s|,;]+)")


def extract_code_from_text(text):
    m = CODE_IN_TEXT.search(text)
    return m.group(1).strip() if m else ""


def extract_method_from_text(text):
    m = METHOD_IN_TEXT.search(text)
    return m.group(1).strip() if m else ""


def classify(code, message):
    safe_code = code.strip() or extract_code_from_text(message)
    safe_message = message.strip()
    local_failure = safe_code == "I07" and any(k in safe_message for k in LOCAL_FAILURE_MARKERS)

    if not local_failure and (safe_code in PUNISH_CODES or any(k in safe_message for k in PUNISH_KEYWORDS)):
        return "PUNISH", safe_code
    # 会话离线必须排在验证/硬阻断之前
    if safe_code in OFFLINE_CODES or any(k in safe_message for k in OFFLINE_KEYWORDS):
        return "OFFLINE", safe_code
    if safe_code in VERIFY_CODES or any(k in safe_message.lower() for k in VERIFY_KEYWORDS):
        return "VERIFY", safe_code
    if not local_failure and any(k in safe_message for k in HARD_BLOCK_KEYWORDS):
        return "HARD_BLOCK", safe_code
    if safe_code in FREQUENCY_CODES or any(k in safe_message for k in FREQUENCY_KEYWORDS):
        return "FREQUENCY", safe_code
    return "NORMAL", safe_code


def backoff_minutes(prior):
    return BACKOFF_LADDER_MIN[min(max(prior, 0), len(BACKOFF_LADDER_MIN) - 1)]


failures = 0


def check(name, actual, expected):
    global failures
    ok = actual == expected
    if not ok:
        failures += 1
    print(f"{'PASS' if ok else 'FAIL'}  {name} -> {actual}" + ("" if ok else f" (expected {expected})"))


relogin = "com.alipay.antfarm.syncAnimalStatus code=2000 msg=登录超时，请重新登录。 reason=访问受限"
wrapped = "method=com.alipay.antfarm.syncAnimalStatus code=2000 msg=登录超时，请重新登录。"

check("回捞 code", extract_code_from_text(relogin), "2000")
check("回捞 method（带 method= 前缀）", extract_method_from_text(wrapped), "com.alipay.antfarm.syncAnimalStatus")
check("无 code 返回空", extract_code_from_text("系统繁忙"), "")

level, code = classify("", relogin)
check("登录超时+访问受限 => OFFLINE（不被 HARD_BLOCK 抢走）", level, "OFFLINE")
check("判定结果带回捞的 code", code, "2000")

check("1009 => VERIFY", classify("1009", "为了保障您的操作安全，请进行验证后继续。")[0], "VERIFY")
check(
    "USER_HAS_BEEN_PUNISHED => PUNISH",
    classify("USER_HAS_BEEN_PUNISHED", "您暂时无法使用蚂蚁森林，请1天后再试")[0],
    "PUNISH",
)
check("纯 2000 => OFFLINE", classify("2000", "登录超时，请重新登录。")[0], "OFFLINE")
check("10000702 频控文案 => FREQUENCY", classify("10000702", "系统繁忙，请稍后再试。")[0], "FREQUENCY")
check("空消息 => NORMAL", classify("", "")[0], "NORMAL")

# [LOCAL FEATURE] 真机 12-08 回归：本地包装的失败不得升级成惩罚/硬阻断。
# 反例来源：`AntForest/collectEnergy` 因 `返回数据为空，请稍后再试` + `I07` 被冻结 8h48m。
check(
    "本地空响应包装 => 不升级为惩罚/硬阻断",
    classify("I07", "返回数据为空，请稍后再试")[0],
    "OFFLINE",
)
check(
    "本地包装里的「访问受限」不得判成 HARD_BLOCK",
    classify("I07", "访问受限，请稍后再试")[0],
    "OFFLINE",
)
check(
    "本地包装里的「限制使用」不得判成 PUNISH",
    classify("I07", "限制使用，请稍后再试")[0],
    "OFFLINE",
)
check("退避阶梯（分钟）", [backoff_minutes(i) for i in range(8)], [5, 10, 20, 40, 60, 120, 120, 120])
check("退避阶梯最长为 2 小时，不再跨小时停摆", max(BACKOFF_LADDER_MIN) <= 120, True)

# [LOCAL FEATURE] 会话失效的升级门槛（与 RiskGovernor.SESSION_EVIDENCE_MODELS 对照）。
# 真机 12-08 测试机：单个 `orchardIndex` 返回 2000，同一轮金豆夺宝却正常完成。
# 旧实现把它当全局离线，每轮只跑到农场就被 stopAllTask 打断，全天「成功 0」。
SESSION_EVIDENCE_WINDOW_MIN = 5
SESSION_EVIDENCE_MODELS = 2


def escalates_to_global_offline(models_hit):
    """窗口内命中的不同大项数 >= 2 才升级全局离线。"""
    return len(set(models_hit)) >= SESSION_EVIDENCE_MODELS


check(
    "单个大项的 2000 不升级全局离线（只屏蔽命中项）",
    escalates_to_global_offline(["AntOrchard"]),
    False,
)
check(
    "同一大项重复 2000 仍不升级（等它自己恢复）",
    escalates_to_global_offline(["AntOrchard", "AntOrchard", "AntOrchard"]),
    False,
)
check(
    "两个不同大项都报会话失效 => 升级全局离线",
    escalates_to_global_offline(["AntOrchard", "AntSesameCredit"]),
    True,
)
check(
    "证据窗口是分钟级，不是整天",
    SESSION_EVIDENCE_WINDOW_MIN <= 10,
    True,
)

print("\n全部通过" if failures == 0 else f"\n失败 {failures} 项")
sys.exit(0 if failures == 0 else 1)
