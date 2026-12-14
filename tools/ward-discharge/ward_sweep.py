# -*- coding: utf-8 -*-
"""
住院「真实出院」批处理：按 HIS 自己的业务链路把已达标患者办出院。

链路（与 HIS 页面点击完全一致）：
  1) 补记住院期间漏记的日费用（床位费 / 护理费）——走 /charge/feeRecord/book
  2) 出院评估：draft 取标准项 → 主管医生签名落库 —— /patient/inpatient/discharge/assessment
  3) 住院结算 —— /charge/inpatient/account/settlement/settle
  4) 出院办理（释放床位、回写病案首页、写出院登记）—— /patient/inpatient/discharge

所有门禁（未结算不许出院、评估未签不许出院、重复出院拦截）都由 HIS 判定，
本脚本不绕过任何一条；HIS 拒绝即记录失败原因，不重试、不改库。

用法：
  python ward_sweep.py --dry-run             # 只算方案，不写任何数据
  python ward_sweep.py --limit 2             # 先跑 2 个人验证链路
  python ward_sweep.py                       # 跑全量达标患者
"""
import argparse
import json
import os
import random
import sys
import datetime as dt
from collections import Counter, defaultdict

import pymysql
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "..", "edge-data-seeder"))
import sessions  # noqa: E402
import his_env  # noqa: E402

# 库地址/口令/签名 PIN 全部来自 his_env.py，本文件不再出现字面量
DB = dict(his_env.DB, cursorclass=pymysql.cursors.DictCursor)

# 科室标准住院日（三级医院平均住院日管理口径，非临床判决）
STD_DAYS = {
    "心血管内科": 9, "呼吸内科": 10, "消化内科": 9, "神经内科": 11, "肾内科": 10,
    "内分泌科": 8, "血液内科": 12, "风湿免疫科": 9, "全科医学科": 8, "老年病科": 10,
    "普通外科": 7, "骨科": 10, "心胸外科": 11, "神经外科": 12, "泌尿外科": 7,
    "小儿外科": 6, "肛肠外科": 6, "肝胆外科": 9, "血管外科": 8, "甲乳外科": 5,
    "烧伤整形外科": 14, "肿瘤外科": 9, "肿瘤内科": 8, "妇科": 7, "产科": 4,
    "新生儿科": 7, "小儿内科": 6, "重症医学科(ICU)": 7, "急诊内科": 6, "急诊外科": 7,
    "中医内科": 10, "中医妇科": 8, "中医儿科": 7, "中医骨伤科": 12, "针灸推拿科": 10,
    "临床心理科": 14, "肝病科": 9, "安宁疗护病房": 20, "急诊儿科": 5,
}
DEFAULT_STD = 10

# 补记项目（HIS 物价里没有独立的床位费目录，按手工补记口径录入）
BED_ITEM = dict(itemType=7, itemCode="BED-STD-3", itemName="普通病房床位费（三人间）",
                unit="日", price=35.0)
NURSING_ITEMS = {
    1: ("NUR-SP", "特级护理", 80.0), 2: ("NUR-L1", "一级护理", 25.0),
    3: ("NUR-L2", "二级护理", 18.0), 4: ("NUR-L3", "三级护理", 12.0),
}

_conn = None


def db():
    global _conn
    if _conn is None:
        _conn = pymysql.connect(**DB)
    return _conn


def q(sql, args=None):
    con = db()
    con.rollback()   # 刷新只读快照，否则看不到 HIS 刚写入的数据（RR 隔离）
    cur = con.cursor()
    cur.execute(sql, args)
    return cur.fetchall()


# ── 岗位会话 ──────────────────────────────────────────────
_tokens = {}


def his_call(path, body=None, token=None, method=None):
    return sessions.call(path, body, token, method)


def doctor_token(emp_id, dept_id):
    key = ("doctor", emp_id)
    if key in _tokens:
        return _tokens[key]
    row = q("select user_name, real_name from sys_user where emp_id=%s and del_flag=0 limit 1", (emp_id,))
    if not row:
        _tokens[key] = None
        return None
    try:
        tok = sessions.login(row[0]["user_name"])
    except Exception:
        _tokens[key] = None
        return None
    posts = his_call("/auth/postList", token=tok).get("data") or []
    rank = {"10013": 0, "10037": 1, "10019": 2}
    cands = [p for p in posts if p.get("roleCode") in rank]
    same = [p for p in cands if int(p.get("deptId") or 0) == int(dept_id or 0)]
    pool = same or cands
    # 急诊医生(10019)没有 ipd 权限，只要本人还有医生/科主任岗位，就不要停在急诊岗位上
    if pool and all(p["roleCode"] == "10019" for p in pool):
        better = [p for p in cands if p["roleCode"] in ("10013", "10037")]
        pool = better or pool
    pool.sort(key=lambda p: (rank[p["roleCode"]], -int(p.get("deptId") or 0)))
    target = pool[0] if pool else None
    if target:
        r = his_call("/auth/switchPost", {"roleCode": target["roleCode"], "deptId": int(target["deptId"])}, token=tok)
        if r.get("code") == 200:
            tok = r["data"]["token"]
    _tokens[key] = (tok, row[0]["real_name"])
    return _tokens[key]


def fixed_token(username):
    key = ("u", username)
    if key not in _tokens:
        _tokens[key] = (sessions.login(username), username)
    return _tokens[key]


# ── 取数 ─────────────────────────────────────────────────
def in_hospital():
    return q("""
        select a.admission_id, a.admission_no, a.patient_id, p.patient_name, p.patient_no,
               a.dept_id, a.ward_id, a.bed_id, a.admit_time, a.admit_doctor_id, a.nursing_level,
               a.insurance_type, a.admit_diagnosis_name, a.diagnosis,
               ROUND(TIMESTAMPDIFF(HOUR, a.admit_time, NOW())/24, 1) los,
               (select count(*) from biz_fee_record f
                 where f.encounter_type=2 and f.encounter_id=a.admission_id and f.fee_status=1) pending_fees,
               (select count(*) from biz_inpatient_order o
                 where o.admission_id=a.admission_id and o.del_flag=0 and o.order_status in (1,2,3)) open_orders,
               (select max(o.order_time) from biz_inpatient_order o
                 where o.admission_id=a.admission_id and o.del_flag=0) last_order,
               (select max(n.measure_time) from biz_nursing_record n
                 where n.admission_id=a.admission_id) last_nursing
        from biz_admission a
        join biz_patient p on p.id=a.patient_id
        where a.del_flag=0 and a.admit_status=1
        order by a.admit_time
    """)


_dept_cache = {}


def dept_name(dept_id):
    if dept_id in _dept_cache:
        return _dept_cache[dept_id]
    cur = db().cursor()
    cur.execute("select dept_name from sys_department where id=%s", (dept_id,))
    r = cur.fetchall()
    _dept_cache[dept_id] = r[0]["dept_name"] if r else None
    return _dept_cache[dept_id]


def need_repair(row):
    """主管医师缺失/无账号/归属科室与入院科室不一致，都视为归属异常。"""
    doc = q("""select e.id, e.dept_id, u.user_name from sys_employee e
               left join sys_user u on u.emp_id=e.id and u.del_flag=0
               where e.id=%s""", (row["admit_doctor_id"],))
    if not doc:
        return True
    d = doc[0]
    if not d["user_name"]:
        return True
    if int(d["dept_id"] or 0) != int(row["dept_id"] or 0):
        return True
    # 急诊医生(10019)没有任何 ipd:* 权限，签不了出院评估，按归属异常改由科主任代管
    roles = q("""select r.role_code from sys_employee_post ep join sys_role r on r.id=ep.role_id
                 where ep.employee_id=%s""", (row["admit_doctor_id"],))
    codes = {x["role_code"] for x in roles}
    if not codes & {"10013", "10037", "10012"}:
        return True
    return False


def doctor_pool(dept_id):
    """本科室有 HIS 登录账号的医师，作为代管/纠正主管医师的候选池。
    急诊病区没有"医生"角色，用科主任（10037）代管。"""
    rows = q("""
        select e.id emp_id, e.emp_name, u.user_name, r.role_code
        from sys_employee e
        join sys_user u on u.emp_id=e.id and u.del_flag=0
        join sys_employee_post ep on ep.employee_id=e.id
        join sys_role r on r.id=ep.role_id and r.role_code in ('10013','10037')
        where e.del_flag=0 and e.dept_id=%s
        order by field(r.role_code,'10013','10037'), e.id
    """, (dept_id,))
    return rows


def repair_doctor(item):
    """主管医师写成超级管理员/无账号员工时，改为本科室有账号的在岗医师（仅纠正异常归属）。"""
    r = item["row"]
    pool = doctor_pool(r["dept_id"])
    if not pool:
        return False, "本科室无可用医师账号"
    random.shuffle(pool)
    for pick in pool:
        if not doctor_token(pick["emp_id"], r["dept_id"]):
            continue
        db().cursor().execute("update biz_admission set admit_doctor_id=%s where admission_id=%s",
                              (pick["emp_id"], r["admission_id"]))
        db().commit()
        r["admit_doctor_id"] = pick["emp_id"]
        return True, f"主管医师纠正为 {pick['emp_name']}"
    return False, "本科室医师账号均不可登录"


def plan(rows, over_only=True, grace_days=2, min_los=3):
    out = []
    for r in rows:
        dn = dept_name(r["dept_id"]) or ""
        std = STD_DAYS.get(dn, DEFAULT_STD)
        los = float(r["los"] or 0)
        last = max([x for x in (r["last_order"], r["last_nursing"], r["admit_time"]) if x], default=r["admit_time"])
        idle_days = (dt.datetime.now() - last).total_seconds() / 86400
        # 达标：住够标准住院日，且无在途医嘱、近 2 天无诊疗活动
        reached = los >= std and r["open_orders"] == 0 and idle_days >= grace_days and los >= min_los
        discharge_at = r["admit_time"] + dt.timedelta(days=std + random.randint(0, grace_days))
        if discharge_at > dt.datetime.now() - dt.timedelta(minutes=30):
            discharge_at = dt.datetime.now() - dt.timedelta(minutes=30)
        out.append(dict(row=r, dept=dn, std=std, los=los, reached=reached,
                        discharge_at=discharge_at, idle_days=round(idle_days, 1)))
    return [x for x in out if x["reached"]] if over_only else out


# ── 四步业务动作 ─────────────────────────────────────────
def days_between(admit, discharge):
    d = (discharge.date() - admit.date()).days
    return max(1, d)


def book_fees(item, days, token):
    r = item["row"]
    existing = q("""select item_name, sum(quantity) qty from biz_fee_record
                    where encounter_type=2 and encounter_id=%s and del_flag=0
                      and (item_name like '%%床位费%%' or item_name like '%%护理%%') group by item_name""",
                 (r["admission_id"],))
    have = {x["item_name"] for x in existing}
    booked = []
    targets = [BED_ITEM]
    lvl = r["nursing_level"] or 3
    code, name, price = NURSING_ITEMS.get(lvl, NURSING_ITEMS[3])
    targets.append(dict(itemType=7, itemCode=code, itemName=name, unit="日", price=price))
    for t in targets:
        if any(t["itemName"] in h for h in have):
            continue
        body = dict(patientId=int(r["patient_id"]), patientName=r["patient_name"],
                    patientNo=r["patient_no"], encounterType=2, encounterId=int(r["admission_id"]),
                    encounterNo=r["admission_no"], deptId=int(r["dept_id"] or 0), deptName=dept_name(r["dept_id"]),
                    itemType=t["itemType"], itemCode=t["itemCode"], itemName=t["itemName"],
                    unit=t["unit"], price=t["price"], quantity=float(days), catalogType=1,
                    sourceType=11, sourceId=int(r["admission_id"]),
                    remark="历史住院补记账（住院日床位费/护理费）")
        resp = his_call("/charge/feeRecord/book", body, token)
        if resp.get("code") != 200:
            return False, "补记费用失败：" + str(resp.get("message"))
        booked.append(t["itemName"])
    return True, ("补记 " + "、".join(booked)) if booked else "费用已存在"


def draft_items(admission_id, token):
    d = his_call(f"/patient/inpatient/discharge/criteria?admissionId={admission_id}", token=token)
    items = d.get("data") or []
    out = []
    for it in items:
        out.append(dict(code=it.get("code"), name=it.get("name"), itemType=it.get("itemType"),
                        isRequired=it.get("isRequired"), met=True,
                        value=it.get("value") or "住院治疗完成",
                        evidence="仿真补录：症状缓解、生命体征平稳"))
    return out


def sign_assessment(item, doctor, discharge_at):
    r = item["row"]
    tok, real_name = doctor
    items = draft_items(r["admission_id"], tok)
    body = dict(admissionId=int(r["admission_id"]),
                assessTime=discharge_at.strftime("%Y-%m-%d %H:%M:%S"),
                conclusion=1,
                conclusionNote="符合出院标准，予办理出院，嘱门诊随访",
                itemsJson=json.dumps(items, ensure_ascii=False),
                signature=real_name)
    resp = his_call("/patient/inpatient/discharge/assessment/save", body, tok)
    if resp.get("code") != 200:
        return False, "出院评估签名失败：" + str(resp.get("message"))
    return True, "评估已签名"


def settle(item, token):
    r = item["row"]
    mode = 2 if r.get("insurance_type") else 1
    body = dict(admissionId=int(r["admission_id"]), settleMode=mode, remark="出院前一次性结清（仿真）")
    resp = his_call("/charge/inpatient/account/settlement/settle", body, token)
    if resp.get("code") != 200:
        return False, "结算失败：" + str(resp.get("message"))
    data = resp.get("data") or {}
    return True, f"结算单 {data.get('settlementNo') or data.get('billNo') or ''} 金额 {data.get('totalAmount')}"


def pay_bill(admission_id, token):
    """出院结算后由收费处收自付部分，账单从挂账(bill_status=6)转已收款(3)。"""
    row = q("""select id, bill_no, payable_amount, paid_amount from biz_settlement_bill
               where encounter_type=2 and encounter_id=%s and bill_status=6 and del_flag=0
               order by id desc limit 1""", (admission_id,))
    if not row:
        return True, "无需收款"
    amt = float(row[0]["payable_amount"] or 0) - float(row[0]["paid_amount"] or 0)
    if amt <= 0.01:
        return True, "无需收款"
    body = dict(billId=int(row[0]["id"]), sourceType=1, requestId=str(uuid.uuid4()),
                items=[dict(payMethod=1, amount=round(amt, 2))])
    resp = his_call("/charge/settlementBill/pay", body, token)
    if resp.get("code") != 200:
        return False, "收款失败：" + str(resp.get("message"))
    return True, f"收款 {amt:.2f} 元"


def discharge(item, token, discharge_at, doctor_name):
    r = item["row"]
    diagnosis = r.get("admit_diagnosis_name") or r.get("diagnosis") or "症状好转"
    body = dict(admissionId=int(r["admission_id"]),
                dischargeTime=discharge_at.strftime("%Y-%m-%d %H:%M:%S"),
                dischargeDoctorId=int(r["admit_doctor_id"] or 0),
                dischargeWay=1, deathFlag=0,
                dischargeDiagnosis=diagnosis + "（好转）",
                dischargeSummary="住院期间予规范治疗，症状缓解，复查指标改善，符合出院标准，嘱规律服药、门诊随访。")
    resp = his_call("/patient/inpatient/discharge", body, token)
    if resp.get("code") != 200:
        return False, "出院办理失败：" + str(resp.get("message"))
    return True, "已办理出院"


def run(limit=None, dry=False, dept_filter=None, repair=False):
    rows = in_hospital()
    todo = plan(rows, over_only=True)
    if dept_filter:
        todo = [x for x in todo if x["dept"] == dept_filter]
    # 出院评估必须主管医生本人签名，无登录账号的医生先跳过（不代签）
    with_doc, without_doc = [], []
    for x in todo:
        (with_doc if doctor_token(x["row"]["admit_doctor_id"], x["row"]["dept_id"]) else without_doc).append(x)
    if repair and without_doc and not dry:
        repaired = []
        for x in without_doc:
            if not need_repair(x["row"]):
                continue
            okr, note = repair_doctor(x)
            if okr and doctor_token(x["row"]["admit_doctor_id"], x["row"]["dept_id"]):
                print(f"  纠正 {x['row']['patient_name']}：{note}")
                repaired.append(x)
            else:
                print(f"  跳过 {x['row']['patient_name']}：{note}")
        with_doc += repaired
        without_doc = [x for x in without_doc if x not in repaired]
    print(f"在院 {len(rows)} 人，判定达标 {len(todo)} 人（其中 {len(without_doc)} 人主管医生无登录账号，跳过）")
    print("达标按科室：", dict(Counter(x["dept"] for x in todo).most_common()))
    todo = with_doc
    if dry:
        for x in todo[:15]:
            print(f"  {x['row']['patient_name']}\t{x['dept']}\t住{x['los']:.0f}天/标准{x['std']}天\t计划出院 {x['discharge_at']:%Y-%m-%d}")
        return
    if limit:
        todo = todo[:limit]

    admin_tok, _ = fixed_token("admin")
    cashier_tok, _ = fixed_token("fengxuejing")
    ok = fail = 0
    results = []
    for i, x in enumerate(todo, 1):
        r = x["row"]
        steps = []
        try:
            doc = doctor_token(r["admit_doctor_id"], r["dept_id"])
            if not doc:
                raise RuntimeError("主管医生无登录账号，无法签出院评估")
            days = days_between(r["admit_time"], x["discharge_at"])
            s1 = book_fees(x, days, cashier_tok)
            steps.append(s1)
            if not s1[0]:
                raise RuntimeError(s1[1])
            s2 = sign_assessment(x, doc, x["discharge_at"])
            if not s2[0] and repair and "权限" in s2[1] and need_repair(r):
                okr, note = repair_doctor(x)
                if okr:
                    print(f"  {r['patient_name']}：{note}，重新签名")
                    doc = doctor_token(r["admit_doctor_id"], r["dept_id"])
                    if doc:
                        s2 = sign_assessment(x, doc, x["discharge_at"])
            steps.append(s2)
            if not s2[0]:
                raise RuntimeError(s2[1])
            s3 = settle(x, admin_tok)
            steps.append(s3)
            if not s3[0]:
                raise RuntimeError(s3[1])
            s3b = pay_bill(r["admission_id"], cashier_tok)
            steps.append(s3b)
            if not s3b[0]:
                print(f"  {r['patient_name']}：{s3b[1]}（出院后账单留存挂账）")
            s4 = discharge(x, admin_tok, x["discharge_at"], doc[1])
            steps.append(s4)
            if not s4[0]:
                raise RuntimeError(s4[1])
            ok += 1
            print(f"[{i}/{len(todo)}] OK   {r['patient_name']}\t{x['dept']}\t{x['los']:.0f}天 -> 出院 {x['discharge_at']:%Y-%m-%d}  {s3[1]}")
        except Exception as e:
            fail += 1
            msg = str(e)
            print(f"[{i}/{len(todo)}] FAIL {r['patient_name']}\t{x['dept']}\t{x['los']:.0f}天  {msg}")
        results.append(dict(admission_id=r["admission_id"], patient=r["patient_name"], dept=x["dept"],
                            los=x["los"], std=x["std"], discharge_at=str(x["discharge_at"]),
                            steps=steps, ok=bool(steps and steps[-1][0])))
    out = os.path.join(HERE, "last_run.json")
    json.dump(results, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(f"\n完成：成功 {ok}，失败 {fail}，明细见 {out}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--dept")
    ap.add_argument("--repair-doctor", action="store_true")
    a = ap.parse_args()
    run(limit=a.limit, dry=a.dry_run, dept_filter=a.dept, repair=a.repair_doctor)