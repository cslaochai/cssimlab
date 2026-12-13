# -*- coding: utf-8 -*-
"""第五批：传染病报卡 / 单病种 / 病理 / CSSD / 静配 / 检查预约 造数（真实接口）"""
import sys, os, json, random, datetime
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pymysql
import sessions as S

random.seed(51213)
DB = dict(host="192.168.88.132", user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)
TODAY = datetime.date(2026, 12, 13)
res = {"infect": 0, "infectAudit": 0, "infectReport": 0, "sdDisease": 0, "sdCase": 0, "sdQc": 0,
       "pathology": 0, "cssd": 0, "pivas": 0, "exam": 0, "errors": []}


def db():
    return pymysql.connect(**DB)


def ok(r):
    return r.get("code") == 200


def pick_patients(limit=40):
    c = db(); cur = c.cursor()
    cur.execute("""select id,patient_no,patient_name,gender,age from biz_patient where del_flag=0
                   and patient_name not like '%%验证%%' and patient_name not like '%%测试%%'
                   order by rand() limit %s""", (limit,))
    rows = [r for r in cur.fetchall() if 2 <= len(r["patient_name"]) <= 4]
    c.close(); return rows


# ---------- 传染病报卡 ----------
def seed_infect():
    t = S.session("xuexiaowei", 10032, 19580072)
    ds = S.call("/emr/infectious/disease/selectList", token=t)["data"]
    ds = [d for d in ds if d["infectiousClass"] in (2, 3)][:8]
    pats = pick_patients(20)
    c = db(); cur = c.cursor()
    cur.execute("""select a.admission_id,a.patient_id,p.patient_name,p.patient_no from biz_admission a
                   join biz_patient p on p.id=a.patient_id
                   where a.admit_status=1 and a.del_flag=0 and p.patient_name not like '%%验证%%'
                   order by rand() limit 12""")
    inps = cur.fetchall(); c.close()
    made = []
    for i, p in enumerate(inps[:10]):
        d = ds[i % len(ds)]
        body = {"patientId": p["patient_id"], "inpId": p["admission_id"], "diseaseId": int(d["id"]),
                "clinicalDesc": f"发热 3 天，伴乏力，实验室检查提示{d['diseaseName']}可能，已采血送检",
                "visitDeptName": "发热门诊", "reportByName": "薛晓薇"}
        r = S.call("/emr/infectious/upsert", body, token=t)
        if not ok(r):
            res["errors"].append(f"infect {p['patient_name']}: {r.get('message')}"); continue
        res["infect"] += 1
        made.append(r["data"]["id"])
    for i, rid in enumerate(made):
        if i % 2 == 0:
            r = S.call("/emr/infectious/audit", {"id": rid, "opinion": "填报完整，同意直报", "auditByName": "薛晓薇"}, token=t)
            if ok(r):
                res["infectAudit"] += 1
            if i % 4 == 0:
                rr = S.call(f"/emr/infectious/directReport?id={rid}", {}, token=t)
                if ok(rr):
                    res["infectReport"] += 1
                else:
                    res["errors"].append(f"direct {rid}: {rr.get('message')}")


# ---------- 单病种 ----------
def seed_single_disease():
    t = S.session("kangfangxin", 10026, 19580077)
    catalog = [("SD-J18", "社区获得性肺炎（住院）", "J18", "呼吸内科"),
               ("SD-I60", "蛛网膜下腔出血（住院）", "I60", "神经外科"),
               ("SD-S06", "颅脑损伤（住院）", "S06", "神经外科"),
               ("SD-A04", "细菌性肠道感染（住院）", "A04", "消化内科")]
    for code, name, prefix, dept in catalog:
        r = S.call("/qc/singleDisease/diseaseUpsert",
                   {"diseaseCode": code, "diseaseName": name, "icd10Prefix": prefix,
                    "remark": f"{dept}常见单病种质控病种"}, token=t)
        if ok(r):
            res["sdDisease"] += 1
        else:
            res["errors"].append(f"sd disease {code}: {r.get('message')}")
    for code, name, prefix, dept in catalog:
        r = S.call("/qc/singleDisease/autoEnroll",
                   {"diseaseId": next((d["id"] for d in (S.call("/qc/singleDisease/diseaseList", token=t)["data"] or []) if d["diseaseCode"] == code), None),
                    "startDate": "2026-09-01", "endDate": "2026-12-13"}, token=t)
        if ok(r):
            res["sdCase"] += r["data"].get("enrolledCount", 0)
        else:
            res["errors"].append(f"autoEnroll {code}: {r.get('message')}")
    q = S.call("/qc/singleDisease/caseListPage", {"pageNum": 1, "pageSize": 50}, token=t)
    cases = ((q.get("data") or {}).get("records") or [])
    for i, c in enumerate(cases[:12]):
        r = S.call("/qc/singleDisease/qc", {"id": c["id"], "curativeEffect": 1 if i % 5 else 4,
                   "remark": "首页信息完整，诊疗过程符合临床路径"}, token=t)
        if ok(r):
            res["sdQc"] += 1
            if i % 3 == 0:
                S.call(f"/qc/singleDisease/report/{c['id']}", {}, token=t)


# ---------- 病理 ----------
def seed_pathology():
    t = S.session("mayujuan", 10017, 19580038)
    pats = pick_patients(30)
    depts = [(19580013, "普通外科"), (19580014, "骨科"), (19580004, "消化内科"), (19580015, "神经外科")]
    make = []
    for i, p in enumerate(pats[:8]):
        dept, dname = depts[i % 4]
        body = {"patientId": p["id"], "patientNo": p["patient_no"], "patientName": p["patient_name"],
                "gender": p["gender"], "age": p["age"], "visitDate": (TODAY - datetime.timedelta(days=i)).isoformat(),
                "applyDeptId": dept, "applyDeptName": dname, "applyDoctorName": "送检医师",
                "clinicalDiagnosis": "占位性病变性质待查", "examType": 1 if i % 4 else 2,
                "specimenType": "手术切除标本" if i % 2 else "内镜活检标本",
                "specimenPart": ["胃窦", "乳腺", "甲状腺", "结肠"][i % 4], "isFrozen": 1 if i % 4 == 0 else 0,
                "remark": "术中送检，明确病变性质"}
        r = S.call("/medicaltech/pathology/orderUpsert", body, token=t)
        if not ok(r):
            res["errors"].append(f"path {p['patient_name']}: {r.get('message')}"); continue
        res["pathology"] += 1
        make.append((r["data"]["orderId"], i))
        S.call("/medicaltech/pathology/blockUpsert",
               {"orderId": r["data"]["orderId"], "blockNo": "A1", "partDesc": body["specimenPart"],
                "blockCount": 1, "sliceCount": 2, "slideNo": "A1-1"}, token=t)
    for oid, i in make:
        S.call("/medicaltech/pathology/receive", {"orderId": oid, "specimenType": "手术切除标本", "specimenPart": "胃窦"}, token=t)
        if i % 3 == 0:
            continue
        S.call("/medicaltech/pathology/process", {"orderId": oid, "targetStatus": 3}, token=t)
        if i % 3 == 1:
            continue
        S.call("/medicaltech/pathology/process", {"orderId": oid, "targetStatus": 4}, token=t)
        S.call("/medicaltech/pathology/report", {"orderId": oid,
               "grossFindings": "送检组织 3×2×1cm，切面灰白质中", "microscopyFindings": "腺体结构紊乱，细胞异型性明显",
               "diagnosis": "（胃窦）腺癌，中分化" if i % 2 else "（乳腺）纤维腺瘤", "suggestion": "建议结合免疫组化进一步评估"}, token=t)
        if i % 2 == 0:
            S.call("/medicaltech/pathology/audit", {"orderId": oid, "auditOpinion": "诊断明确，同意发布"}, token=t)
            S.call("/medicaltech/pathology/publish", {"orderId": oid}, token=t)


# ---------- CSSD ----------
def seed_cssd():
    t = S.session("mengyuni", 10042, 19580003)
    packs = [("腹腔镜器械包", 1), ("剖腹探查包", 1), ("骨科动力器械包", 2), ("换药包", 1), ("气管切开包", 1)]
    ids = []
    for i in range(10):
        name, method = packs[i % len(packs)]
        r = S.call("/cssd/pack/apply", {"packName": name, "deptId": 19580003, "deptName": "呼吸内科",
                   "sterilizeMethod": method, "remark": "病区器械周转"}, token=t)
        if ok(r):
            res["cssd"] += 1
            ids.append(r["data"]["id"] if isinstance(r["data"], dict) else r["data"])
        else:
            res["errors"].append(f"cssd apply: {r.get('message')}")
    for i, pid in enumerate(ids):
        S.call("/cssd/pack/receiveConfirm", {"packId": pid}, token=t)
        steps = 4 if i % 3 == 0 else (2 if i % 3 == 1 else 1)
        for s in range(steps):
            S.call("/cssd/pack/advance", {"packId": pid, "result": 1, "sterilizerNo": "1号锅 A3",
                   "batchNo": f"CSSD20261213{i:02d}", "remark": "节点合格"}, token=t)


# ---------- 静配 ----------
def seed_pivas():
    t = S.session("xiaojinyun", 10016, 19580045)
    for ward in (8600000000000000001, 8600000000000000002, 8600000000000000003):
        r = S.call("/pharmacy/pivas/generate", {"wardId": ward, "admixDate": TODAY.isoformat()}, token=t)
        if ok(r):
            res["pivas"] += r["data"].get("generatedCount", 0) if isinstance(r["data"], dict) else 1
        else:
            res["errors"].append(f"pivas {ward}: {r.get('message')}")


# ---------- 检查预约 ----------
def seed_exam():
    t = S.session("wanghuijun", 10023, 19580036)
    dev = S.call("/medicaltech/examDevice/selectList", token=t)["data"]
    ct = next(d for d in dev if d["deviceCode"] == "EX-CT01")
    S.call("/medicaltech/examDevice/itemSave", {"deviceId": ct["id"], "items": [
        {"itemId": 6, "examMinutes": 30}, {"itemId": 7, "examMinutes": 30}, {"itemId": 8, "examMinutes": 30}]}, token=t)
    r = S.call("/medicaltech/examDevice/slotGenerate",
               {"deviceId": ct["id"], "startDate": "2026-12-14", "days": 7}, token=t)
    if not ok(r):
        res["errors"].append(f"slotGenerate: {r.get('message')}")
    pend = S.call("/medicaltech/examAppoint/pendingListPage", {"pageNum": 1, "pageSize": 100}, token=t)
    recs = [x for x in ((pend.get("data") or {}).get("records") or []) if str(x["itemId"]) in ("6", "7", "8")]
    for i, a in enumerate(recs[:18]):
        d = TODAY + datetime.timedelta(days=1 + i % 5)
        body = {"applyId": int(a["applyId"]), "deviceId": int(ct["id"]), "examDate": d.isoformat(),
                "startTime": f"{8 + (i // 3) % 3:02d}:{(i % 3) * 30:02d}" if i % 3 else f"{8 + (i // 3) % 3:02d}:00",
                "remark": "预约中心受理"}
        r = S.call("/medicaltech/examAppoint/book", body, token=t)
        if not ok(r):
            res["errors"].append(f"book {a['applyNo']}: {r.get('message')}"); continue
        res["exam"] += 1
        aid = r["data"]["apptId"] if isinstance(r["data"], dict) and "apptId" in r["data"] else None
        if aid and i % 3 == 0:
            S.call("/medicaltech/examAppoint/arrive", {"apptId": int(aid)}, token=t)
        if aid and i % 4 == 0:
            S.call("/medicaltech/examAppoint/finish", {"apptId": int(aid)}, token=t)


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    for k, fn in (("infect", seed_infect), ("sd", seed_single_disease), ("path", seed_pathology),
                  ("cssd", seed_cssd), ("pivas", seed_pivas), ("exam", seed_exam)):
        if what in ("all", k):
            fn()
    print(json.dumps(res, ensure_ascii=False, indent=2))
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "seed_batch5_result.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)