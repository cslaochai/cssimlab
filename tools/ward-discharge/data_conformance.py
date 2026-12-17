# -*- coding: utf-8 -*-
"""临床数据一致性体检（只读，不写任何数据）。

为什么要有这个：造数脚本以前全院随机取患者、按科室取历史诊断，两边不校验，
必然产出「男性 · 妇科 · 子宫肌瘤」这类反义数据。HIS 侧现在把这些矛盾做成了闸门
（结诊 / 住院文书提交·归档 / 出院 / 手术 / 住院医嘱开立），矛盾数据会卡在链路上，
后面全是半截单据。

两种用法：
  1. 造数前后各跑一次，看「矛盾条数」有没有增长 —— 增长说明造数侧又造错数据了；
  2. 顺手确认规则是否已铺底（没铺底时闸门是空转的，体检数字全是"待拦"）。

用法：
  python data_conformance.py          # 体检 + 规则铺底状态
  python data_conformance.py --gate   # 有矛盾则退出码 1（可挂到回归里）
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ward_sweep as sw  # noqa: E402

q = sw.q

FEMALE_ONLY = ("子宫", "卵巢", "宫颈", "阴道", "妊娠", "异位妊娠", "孕", "分娩", "月经", "剖宫产")
MALE_ONLY = ("前列腺", "睾丸", "精囊", "附睾", "阴茎", "包皮")

# 待确认已铺底的规则（125/126/127/130 号增量 SQL 里的那批）
RULE_CODES = ["QC-GENDER-DIAG-001", "QC-AGE-DIAG-001", "QC-DIAG-EXCL-001", "QC-MAIN-DIAG-001",
              "QC-DEPT-GENDER-001", "QC-DEPT-AGE-001", "QC-ALLERGY-RX-001", "QC-GENDER-ITEM-001",
              "QC-GENDER-HISTORY-001", "QC-GENDER-OP-001", "QC-OP-INDICATION-001", "QC-OP-AGE-001"]


def _or_like(col, words):
    return "(" + " or ".join([f"{col} like '%%{w}%%'" for w in words]) + ")"


def check_dept_gender():
    """住院：妇科/产科收了男的、男科收了女的。"""
    return q(f"""
        select count(*) c from biz_admission a
          join biz_patient p on p.id = a.patient_id
          join sys_department d on d.id = a.dept_id
        where a.del_flag = 0 and (
              ((d.dept_name like '%妇科%' or d.dept_name like '%产科%') and p.gender = 1)
           or (d.dept_name like '%男科%' and p.gender = 2))""")[0]["c"]


def check_admit_dx_gender():
    """住院：入院诊断与患者性别矛盾。"""
    return q(f"""
        select count(*) c from biz_admission a join biz_patient p on p.id = a.patient_id
        where a.del_flag = 0 and (
              (p.gender = 1 and ({_or_like('a.admit_diagnosis_name', FEMALE_ONLY)}
                                 or {_or_like('a.diagnosis', FEMALE_ONLY)}))
           or (p.gender = 2 and ({_or_like('a.admit_diagnosis_name', MALE_ONLY)}
                                 or {_or_like('a.diagnosis', MALE_ONLY)})))""")[0]["c"]


def check_discharge_dx_gender():
    """出院：出院诊断与患者性别矛盾（这一条出院闸会硬拦）。"""
    return q(f"""
        select count(*) c from biz_discharge d
          join biz_admission a on a.admission_id = d.admission_id
          join biz_patient p on p.id = a.patient_id
        where d.del_flag = 0 and (
              (p.gender = 1 and {_or_like('d.discharge_diagnosis', FEMALE_ONLY)})
           or (p.gender = 2 and {_or_like('d.discharge_diagnosis', MALE_ONLY)}))""")[0]["c"]


def check_dx_age():
    """诊断含小儿/儿童/新生儿字样，但患者已超过 14 岁。"""
    child = "(a.admit_diagnosis_name like '%小儿%' or a.admit_diagnosis_name like '%儿童%'" \
            " or a.admit_diagnosis_name like '%新生儿%')"
    return q(f"""
        select count(*) c from biz_admission a join biz_patient p on p.id = a.patient_id
        where a.del_flag = 0 and p.age > 14 and {child}""")[0]["c"]


def check_record_dx_gender():
    """门诊病历：诊断与患者性别矛盾（结诊闸判的就是这一条）。"""
    return q(f"""
        select count(*) c from biz_medical_record r
        where r.del_flag = 0 and (
              (r.gender = 1 and ({_or_like('r.diagnosis_name', FEMALE_ONLY)}
                                 or {_or_like('r.diagnosis', FEMALE_ONLY)}))
           or (r.gender = 2 and ({_or_like('r.diagnosis_name', MALE_ONLY)}
                                 or {_or_like('r.diagnosis', MALE_ONLY)})))""")[0]["c"]


CASES = [
    ("住院 科室↔性别", check_dept_gender, "妇科/产科收了男性、男科收了女性"),
    ("住院 入院诊断↔性别", check_admit_dx_gender, "男性子宫肌瘤一类"),
    ("出院 出院诊断↔性别", check_discharge_dx_gender, "出院闸硬拦的那一类"),
    ("住院 诊断↔年龄", check_dx_age, "小儿/新生儿诊断给了超龄患者"),
    ("门诊 病历诊断↔性别", check_record_dx_gender, "结诊闸判的那一类"),
]


def rules_status():
    mark = ",".join(["%s"] * len(RULE_CODES))
    # 525 号增量才给这张表加 encounter_scope/effective_*；库没升级时按老列查，
    # 别让"规则还没铺底"这件事藏在一条 SQL 报错里
    extended = True
    try:
        rows = q("select rule_code, status, severity, stages, encounter_scope from biz_qc_rule"
                 " where rule_code in (%s)" % mark, tuple(RULE_CODES))
    except Exception:
        extended = False
        rows = q("select rule_code, status, severity, stages from biz_qc_rule"
                 " where rule_code in (%s)" % mark, tuple(RULE_CODES))
    found = {r["rule_code"]: r for r in rows}
    print("\n规则铺底状态（缺失 = 增量 SQL 还没执行，对应闸门空转）")
    if not extended:
        print("  ! 规则表还没有 encounter_scope 列：525 号增量未执行")
    for code in RULE_CODES:
        r = found.get(code)
        if not r:
            print(f"  ✗ {code}\t未铺底")
            continue
        scope = f"\t就诊={r['encounter_scope']}" if extended else ""
        print(f"  {'✓' if r['status'] == 1 else '·'} {code}\t状态={r['status']}"
              f"\t级别={r['severity']}\t环节={r['stages']}{scope}")
    return [c for c in RULE_CODES if c not in found]


def main():
    gate = "--gate" in sys.argv
    total = 0
    print("临床数据一致性体检（只读）")
    for name, fn, desc in CASES:
        try:
            n = int(fn() or 0)
        except Exception as e:  # 库连不上就直说，不要假装 0
            print(f"  ! {name}\t查询失败：{e}")
            continue
        total += n
        print(f"  {'✓' if n == 0 else '✗'} {name}\t{n} 条\t{desc}")
    missing = rules_status()
    print(f"\n矛盾合计 {total} 条；未铺底规则 {len(missing)} 条")
    if total:
        print("说明：矛盾存量是历史造数留下的，改造后新造的数据不应再增长；")
        print("      要清存量按单据逐条改，别 UPDATE 批量洗（病历是签名过的文书）。")
    if gate and total:
        sys.exit(1)


if __name__ == "__main__":
    main()
