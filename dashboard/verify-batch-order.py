#!/usr/bin/env python3
"""对照旧 12 段批次与目录波次，确认执行顺序语义一致。"""

# 旧实现：12 段硬编码顺序（每个是一批）
LEGACY_BATCHES = [
    ["AntSports"],
    ["YouthPrivilege"],
    ["AntForest"],
    ["AntForestPatrol"],
    ["AntOcean"],
    ["AntOrchard"],
    ["AntFarm"],
    ["AntMember"],
    ["AntDodo"],
    ["AntSesameCredit"],
    ["GoldenBeanTreasure"],
    ["AntStall", "GreenFinance", "MyBankWelfare", "AntCooperate", "EcoProtection", "Reserve"],
]

# 目录波次（ItemPolicies.majors 的 wave）
CATALOG_WAVE = {
    "AntSports": 0,
    "YouthPrivilege": 0,
    "AntForest": 1,
    "AntForestPatrol": 1,
    "AntOcean": 1,
    "AntOrchard": 2,
    "AntFarm": 2,
    "AntMember": 2,
    "AntDodo": 2,
    "AntSesameCredit": 2,
    "GoldenBeanTreasure": 2,
    "AntStall": 3,
    "GreenFinance": 3,
    "MyBankWelfare": 3,
    "AntCooperate": 4,
    "EcoProtection": 4,
    "Reserve": 4,
    "ManualTaskModel": 5,
    "AnswerAI": 5,
}

# 必须保持的先后约束（依赖链）
REQUIRED_ORDER = [
    ("AntSports", "AntForest"),
    ("YouthPrivilege", "AntForest"),
    ("AntForest", "AntForestPatrol"),
    ("AntForestPatrol", "AntOcean"),
    ("AntForest", "AntOrchard"),
    ("AntOrchard", "AntFarm"),
    ("AntFarm", "AntMember"),
    ("AntMember", "AntSesameCredit"),
    ("AntSesameCredit", "GoldenBeanTreasure"),
    ("AntForest", "AntStall"),
    ("AntMember", "AntDodo"),
    ("AntForest", "AntDodo"),
]


def legacy_position(name):
    for i, batch in enumerate(LEGACY_BATCHES):
        if name in batch:
            return i
    return 99


def main():
    problems = 0

    # 1) 旧批次里靠前的模块，在新波次里不能反而更靠后。
    legacy_order = [n for batch in LEGACY_BATCHES for n in batch]
    for a in legacy_order:
        for b in legacy_order:
            if legacy_position(a) < legacy_position(b):
                if CATALOG_WAVE[a] > CATALOG_WAVE[b]:
                    print(f"FAIL 顺序反转: {a}(旧{legacy_position(a)}/新{CATALOG_WAVE[a]}) 应在 "
                          f"{b}(旧{legacy_position(b)}/新{CATALOG_WAVE[b]}) 之前")
                    problems += 1

    # 2) 依赖约束必须全部满足
    for earlier, later in REQUIRED_ORDER:
        if CATALOG_WAVE[earlier] > CATALOG_WAVE[later]:
            print(f"FAIL 依赖被打破: {earlier} -> {later}")
            problems += 1

    # 3) 顺带说明合并了哪些批次（不是错误，只是信息）
    print("\n合并情况（旧批次 -> 新波次）：")
    for i, batch in enumerate(LEGACY_BATCHES):
        waves = sorted({CATALOG_WAVE[n] for n in batch})
        print(f"  旧第 {i:2d} 批 -> 新波次 {waves}  {batch}")

    print()
    print("一致" if problems == 0 else f"{problems} 处不一致")
    return 0 if problems == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
