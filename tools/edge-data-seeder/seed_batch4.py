# -*- coding: utf-8 -*-
"""第四批：医保结算清单编码明细 / 合规台账 / 慢特病备案 / 扣款飞检（真实接口）"""
import sys, os, json, random, datetime
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pymysql
import sessions as S

random.seed(41213)
DB = dict(host="192.168.88.132", user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)
TODAY = datetime.date(2026, 12, 13)
res = {"coding": 0, "audit": 0, "chronic": 0, "chronicCancel": 0, "chronicReject": 0,
       "deduct": 0, "deductAppeal": 0, "deductPaid": 0, "errors": []}


def db():
    return pymysql.connect(**DB)


def ok(r):
    return r.get("code") == 200


YB = ("gujufen", 10027, 19580080)

# 科室 -> (次要诊断, 手术)
SECOND = {
    19580013: [("K80.101", "胆囊结石伴慢性胆囊炎"), ("K40.901", "腹股沟斜疝")],
    19580020: [("K80.001", "胆囊结石"), ("K83.001", "胆管炎")],
    19580014: [("M17.901", "膝关节骨性关节炎"), ("S72.001", "股骨颈骨折")],
    19580015: [("I67.201", "脑动脉瘤"), ("G93.501", "脑积水")],
    19580016: [("I25.101", "冠心病"), ("I33.001", "感染性心内膜炎")],
}
OPS = {
    19580013: ("51.2300", "腹腔镜胆囊切除术", 3),
    19580020: ("51.2300", "腹腔镜胆囊切除术", 3),
    19580014: ("81.5400", "全膝关节置换术", 4),
    19580015: ("01.3900", "开颅动脉瘤夹闭术", 4),
    19580016: ("36.1000", "冠状动脉旁路移植术", 4),
}


def seed_coding():
    c = db(); cur = c.cursor()
    cur.execute("""select id,patient_id,patient_name,dept_id,dept_name,diagnosis_code,diagnosis_name,
                   drg_code,drg_weight,create_time from biz_yb_settlement where del_flag=0 order by id""")
    rows = cur.fetchall()
    cur.execute("select settlement_id,count(*) n from biz_yb_settlement_diagnosis where del_flag=0 group by settlement_id")
    has = {r["settlement_id"]: r["n"] for r in cur.fetchall()}
    c.close()
    t = S.session(*YB)
    for i, s in enumerate(rows):
        if has.get(s["id"]):
            continue
        main_code = s["diagnosis_code"] or "J18.901"
        main_name = s["diagnosis_name"] or "肺炎"
        diags = [{"seqNo": 1, "diagType": 1, "icdCode": main_code, "icdName": main_name,
                  "admitCondition": 1 if i % 3 else 2, "ccLevel": "CC" if i % 4 == 0 else None,
                  "remark": "主要诊断"}]
        secs = SECOND.get(s["dept_id"], [])
        for j, (code, name) in enumerate(secs[: 1 + i % 2]):
            diags.append({"seqNo": j + 2, "diagType": 2, "icdCode": code, "icdName": name,
                          "admitCondition": 3, "remark": "次要诊断"})
        ops = []
        if s["dept_id"] in OPS:
            code, name, level = OPS[s["dept_id"]]
            ops.append({"seqNo": 1, "operCode": code, "operName": name,
                        "operDate": (s["create_time"].date() - datetime.timedelta(days=2)).isoformat(),
                        "operLevel": level, "isMain": 1, "remark": "主要手术操作"})
        body = {"settlementId": s["id"], "diagnoses": diags, "operations": ops, "remark": "医保结算清单编码补录"}
        r = S.call("/charge/compliance/coding", body, token=t)
        if ok(r):
            res["coding"] += 1
        else:
            res["errors"].append(f"coding {s['id']}: {r.get('message')}")


def seed_audit():
    c = db(); cur = c.cursor()
    cur.execute("""select distinct settlement_id from biz_yb_settlement_diagnosis where del_flag=0
                   order by settlement_id limit 30""")
    ids = [r["settlement_id"] for r in cur.fetchall()]; c.close()
    t = S.session(*YB)
    for k in range(0, len(ids), 10):
        part = ids[k:k + 10]
        r = S.call("/charge/compliance/batchAudit", {"settlementIds": part, "auditType": 1 if k % 20 == 0 else 2,
                                                     "remark": "月度医保合规集中筛查"}, token=t)
        if ok(r):
            res["audit"] += len(r["data"] or [])
        else:
            res["errors"].append(f"batchAudit: {r.get('message')}")


def seed_chronic():
    c = db(); cur = c.cursor()
    cur.execute("select id,disease_code,disease_name,disease_type,default_valid_months from biz_yb_chronic_catalog where status=1 and (disease_code like 'MZ%' or disease_code like 'MT%')")
    cats = [r for r in cur.fetchall() if not r["disease_code"].startswith("VFY") and r["disease_name"].find("夹具") < 0]
    cur.execute("""select p.id,p.patient_no,p.patient_name,p.medical_insurance_no from biz_patient p
                   where p.del_flag=0 and p.medical_insurance_no is not null and p.medical_insurance_no<>''
                   and p.id not in (select patient_id from biz_yb_chronic_reg where del_flag=0)
                   order by rand() limit 30""")
    pats = cur.fetchall(); c.close()
    t = S.session(*YB)
    made = []
    for i, p in enumerate(pats[:20]):
        cat = cats[i % len(cats)]
        months = cat["default_valid_months"] or 24
        start = TODAY - datetime.timedelta(days=30 + (i * 17) % 300)
        body = {"patientId": p["id"], "patientName": p["patient_name"], "patientNo": p["patient_no"],
                "medicalInsuranceNo": p["medical_insurance_no"], "catalogId": cat["id"],
                "certifyDeptId": 19580007 if cat["disease_type"] == 1 else 19580009,
                "certifyDeptName": "内分泌科" if cat["disease_type"] == 1 else "血液内科",
                "certifyDoctorName": "杨章祥" if cat["disease_type"] == 1 else "苏源",
                "certifyDate": (start - datetime.timedelta(days=7)).isoformat(),
                "certifyBasis": "符合国家门诊慢特病认定标准，附住院病历及检查报告",
                "registerDeptId": 19580080, "registerDeptName": "医保科",
                "registerEmpName": "顾菊芬", "registerDate": start.isoformat(),
                "validStart": start.isoformat(),
                "validEnd": (start + datetime.timedelta(days=months * 30)).isoformat(),
                "remark": "窗口受理并完成备案"}
        r = S.call("/charge/ybChronic/regUpsert", body, token=t)
        if not ok(r):
            res["errors"].append(f"chronic {p['patient_name']}: {r.get('message')}"); continue
        res["chronic"] += 1
        made.append((r["data"]["id"], p["patient_name"]))
    for k, (rid, name) in enumerate(made):
        if k % 7 == 5:
            r = S.call("/charge/ybChronic/regCancel", {"id": rid, "reason": "参保人转异地就医，本地待遇终止"}, token=t)
            if ok(r):
                res["chronicCancel"] += 1
            else:
                res["errors"].append(f"cancel {name}: {r.get('message')}")
        elif k % 7 == 6:
            r = S.call("/charge/ybChronic/regReject", {"id": rid, "reason": "诊断依据材料不完整，需补充病理报告"}, token=t)
            if ok(r):
                res["chronicReject"] += 1
            else:
                res["errors"].append(f"reject {name}: {r.get('message')}")


def seed_deduct():
    c = db(); cur = c.cursor()
    cur.execute("""select id,settlement_no,patient_id,patient_name,patient_no,dept_id,dept_name,doctor_name,total_amount
                   from biz_yb_settlement where del_flag=0 order by id desc limit 30""")
    sts = cur.fetchall(); c.close()
    t = S.session(*YB)
    # 飞检批次
    insp = []
    for name, st, en, dt in (("国家医保局飞行检查（2026 第二批）", "2026-09-01", "2026-11-30", "2026-12-02"),
                             ("省医保局专项审核（DRG 高套）", "2026-10-01", "2026-11-30", "2026-12-08")):
        r = S.call("/charge/ybInspection/upsert", {"inspectType": 1, "fundOrg": name,
                   "inspectStartDate": st, "inspectEndDate": en, "inspectDate": dt,
                   "inspectTeam": "医保局检查组", "ourReceiver": "顾菊芬", "remark": "现场调阅病历与费用明细"}, token=t)
        if ok(r):
            insp.append(r["data"]["id"])
        else:
            res["errors"].append(f"inspection: {r.get('message')}")
    vio = [(1, "同一日重复收取一级护理费"), (2, "超医保限定支付标准收取耗材费"), (3, "将一次治疗分解为多次收费"),
           (4, "串换药品目录内品种结算"), (5, "挂床住院期间仍计收床位费")]
    made = []
    for i in range(15):
        s = sts[i % len(sts)]
        vt, desc = vio[i % len(vio)]
        amount = round(120 + (i * 137) % 3800, 2)
        body = {"sourceType": 1 if i % 3 == 0 else 2, "settlementId": s["id"],
                "inspectionId": insp[i % len(insp)] if (i % 3 == 0 and insp) else None,
                "encounterType": 1, "encounterId": s["id"], "patientId": s["patient_id"],
                "patientName": s["patient_name"], "patientNo": s["patient_no"],
                "deptId": s["dept_id"], "deptName": s["dept_name"], "doctorName": s["doctor_name"],
                "violationType": vt, "violationDesc": desc, "deductAmount": amount,
                "noticeDate": (TODAY - datetime.timedelta(days=i)).isoformat(),
                "handleDeadline": (TODAY + datetime.timedelta(days=15 - i % 10)).isoformat(),
                "remark": "医保局扣款通知登记"}
        r = S.call("/charge/ybDeduct/upsert", body, token=t)
        if not ok(r):
            res["errors"].append(f"deduct {i}: {r.get('message')}"); continue
        res["deduct"] += 1
        made.append((r["data"]["id"], amount, s["dept_id"], s["dept_name"], i))
    for rid, amount, dept, dname, i in made:
        if i % 5 == 1:
            S.call("/charge/ybDeduct/appeal", {"id": rid, "appealReason": "诊疗行为符合规范，收费有医嘱及执行记录佐证，申请复核",
                                               "appealMaterial": "医嘱单、执行单、费用明细"}, token=t)
            res["deductAppeal"] += 1
        if i % 5 == 2:
            S.call("/charge/ybDeduct/appeal", {"id": rid, "appealReason": "已与医保经办沟通，申请撤销扣款"}, token=t)
            r = S.call("/charge/ybDeduct/appealResult", {"id": rid, "appealResult": 1,
                       "appealResultRemark": "医保局复核后认可申诉理由，撤销扣款"}, token=t)
            if ok(r):
                res["deductAppeal"] += 1
        if i % 5 == 3:
            r = S.call("/charge/ybDeduct/confirm", {"id": rid, "liableDeptId": dept, "liableDeptName": dname,
                       "liableEmpName": "责任医师", "lossBearType": 2, "bearDeptAmount": amount}, token=t)
            if not ok(r):
                res["errors"].append(f"confirm {rid}: {r.get('message')}")
        if i % 5 == 4:
            S.call("/charge/ybDeduct/confirm", {"id": rid, "liableDeptId": dept, "liableDeptName": dname,
                   "lossBearType": 1}, token=t)
            r = S.call("/charge/ybDeduct/payback", {"id": rid, "paidAmount": amount,
                       "paybackDate": TODAY.isoformat(), "paybackVoucher": f"YB-JH-2026-{1000 + i}"}, token=t)
            if ok(r):
                res["deductPaid"] += 1
            else:
                res["errors"].append(f"payback {rid}: {r.get('message')}")


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("all", "coding"):
        seed_coding()
    if what in ("all", "audit"):
        seed_audit()
    if what in ("all", "chronic"):
        seed_chronic()
    if what in ("all", "deduct"):
        seed_deduct()
    print(json.dumps(res, ensure_ascii=False, indent=2))
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "seed_batch4_result.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)