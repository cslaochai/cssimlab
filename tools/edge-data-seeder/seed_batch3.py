# -*- coding: utf-8 -*-
"""第三批：VTE 防控与监测 + 护理质控 造数（真实接口）"""
import sys, os, json, random, datetime
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pymysql
import sessions as S

random.seed(31213)
DB = dict(host="192.168.88.132", user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)
TODAY = datetime.date(2026, 12, 13)
NOW = datetime.datetime(2026, 12, 13, 11, 0)
DEPTS = {
    19580003: ("shangjie", "mengyuni", 8600000000000000001),
    19580004: ("jiangjingjing", "kongxinyu", 8600000000000000002),
    19580005: ("yudong", "caoyaxia", 8600000000000000003),
    19580006: ("jinyingwei", "xusue", 8600000000000000004),
    19580007: ("luojingyu", "xiangmengzhen", 8600000000000000005),
    19580008: ("shenxiaomei", "hongfanglin", 8600000000000000006),
    19580009: ("dongpingyu", "huanglanlin", 8600000000000000007),
    19580011: ("yuyanting", "helinzhen", 8600000000000000009),
    19580013: ("kanghua", "shenmeidan", 8600000000000000011),
    19580014: ("yaorui", "kanglinglan", 8600000000000000012),
    19580015: ("shenhuidan", None, 8600000000000000013),
    19580016: ("xuruiyang", "qiandanqin", 8600000000000000014),
}
res = {"vteAssess": 0, "vtePrevent": 0, "vteEvent": 0, "vteStats": [], "qc": 0, "qcConfirmed": 0, "errors": []}


def db():
    return pymysql.connect(**DB)


def ok(r):
    return r.get("code") == 200


def sess(u, role, dept):
    return S.session(u, str(role), dept)


def adm(dept, n=3):
    c = db(); cur = c.cursor()
    cur.execute("""select admission_id,patient_id,dept_id,ward_id from biz_admission
                   where admit_status=1 and del_flag=0 and dept_id=%s order by admit_time desc limit %s""", (dept, n))
    rows = cur.fetchall(); c.close(); return rows


def caprini(total):
    pool = [("age", "年龄 41~60 岁", 1), ("age60", "年龄≥60 岁", 2), ("surgery", "大手术（>45 分钟）", 2),
            ("cancer", "恶性肿瘤", 2), ("bed", "卧床>72 小时", 2), ("cvc", "中心静脉置管", 2),
            ("obesity", "肥胖（BMI>25）", 1), ("varicose", "下肢静脉曲张", 1), ("sepsis", "脓毒症", 1),
            ("copd", "慢性阻塞性肺疾病", 1)]
    items, left = [], total
    for key, label, sc in pool:
        if left >= sc and len(items) < 4:
            items.append({"key": key, "label": label, "score": sc}); left -= sc
        if left == 0:
            break
    if left > 0:
        items.append({"key": "other", "label": "其他危险因素", "score": left})
    return items


def seed_vte():
    scores = [2, 3, 5, 7]
    i = 0
    for dept, (nurse, head, ward) in DEPTS.items():
        rows = adm(dept, 3)
        if not rows:
            continue
        try:
            tn = sess(nurse, 10014, dept)
        except Exception as e:
            res["errors"].append(f"vte nurse {nurse}: {e}"); continue
        for a in rows:
            i += 1
            total = scores[i % 4]
            items = caprini(total)
            total = sum(x["score"] for x in items)
            body = {"admissionId": a["admission_id"], "assessType": 4, "totalScore": total,
                    "itemsJson": json.dumps(items, ensure_ascii=False),
                    "assessTime": (NOW - datetime.timedelta(hours=i % 8)).strftime("%Y-%m-%d %H:%M:%S"),
                    "remark": "入院 Caprini 静脉血栓风险评估"}
            r = S.call("/patient/inpatient/nursing/assessment/save", body, token=tn)
            if not ok(r):
                res["errors"].append(f"vte assess {a['admission_id']}: {r.get('message')}"); continue
            res["vteAssess"] += 1
            risk = r["data"].get("riskLevel")
            if risk and risk >= 2:
                measures = [("BASIC", 1), ("PHYSICAL", 1)]
                if risk >= 3:
                    measures.append(("DRUG", 1))
                for j, (code, st) in enumerate(measures):
                    st = 1 if (i + j) % 7 else 2
                    pb = {"admissionId": a["admission_id"], "measureCode": code,
                          "planDate": (TODAY - datetime.timedelta(days=1)).isoformat(),
                          "executeStatus": st,
                          "executeTime": (NOW - datetime.timedelta(hours=2 + j)).strftime("%Y-%m-%d %H:%M:%S") if st == 1 else None,
                          "reason": None if st == 1 else "患者有活动性出血，暂缓药物预防",
                          "remark": "按 Caprini 风险等级落实预防措施"}
                    rr = S.call("/patient/inpatient/vte/preventUpsert", pb, token=tn)
                    if ok(rr):
                        res["vtePrevent"] += 1
                    else:
                        res["errors"].append(f"vte prevent {a['admission_id']}: {rr.get('message')}")
    # VTE 事件 10 条
    events = []
    for dept, (nurse, head, ward) in DEPTS.items():
        for a in adm(dept, 1):
            events.append((dept, a))
    random.shuffle(events)
    for k, (dept, a) in enumerate(events[:10]):
        nurse, head, ward = DEPTS[dept]
        try:
            tn = sess(head or nurse, 10021 if head else 10014, dept)
        except Exception:
            continue
        body = {"admissionId": a["admission_id"], "eventType": 1 if k % 3 else 2,
                "onsetType": 1 if k % 2 == 0 else 2,
                "diagnoseDate": (TODAY - datetime.timedelta(days=k % 6)).isoformat(),
                "diagnosisBasis": 1 if k % 2 else 2,
                "thrombusSite": "左下肢腘静脉" if k % 3 else "右肺动脉分支",
                "outcome": 1 if k % 4 else 2,
                "drugPreventFlag": 1 if k % 3 else 0,
                "remark": "院内新发下肢深静脉血栓，已启动抗凝治疗" if k % 2 == 0 else "入院时已存在血栓，非院内新发"}
        r = S.call("/patient/inpatient/vte/eventUpsert", body, token=tn)
        if ok(r):
            res["vteEvent"] += 1
        else:
            res["errors"].append(f"vte event {a['admission_id']}: {r.get('message')}")
    # 月度快照
    th = sess("mengyuni", 10021, 19580003)
    for m in ("2026-09", "2026-10", "2026-11", "2026-12"):
        r = S.call("/patient/inpatient/vte/generateStats", {"statMonth": m, "scopeType": 1}, token=th)
        res["vteStats"].append((m, r.get("code")))
    r = S.call("/patient/inpatient/vte/generateStats", {"statMonth": "2026-12", "scopeType": 2}, token=th)
    res["vteStats"].append(("2026-12-dept", r.get("code")))


def seed_qc():
    c = db(); cur = c.cursor()
    cur.execute("select id,item_name,category from sys_nursing_qc_item where status=1 and del_flag=0 order by category,sort_order,id")
    items = cur.fetchall()
    by_cat = {}
    for it in items:
        by_cat.setdefault(it["category"], []).append(it)
    cur.execute("select distinct ward_id,category from biz_nursing_qc_check where check_month='2026-12' and del_flag=0")
    exist = {(r["ward_id"], r["category"]) for r in cur.fetchall()}
    c.close()
    for dept, (nurse, head, ward) in DEPTS.items():
        if not head:
            continue
        try:
            th = sess(head, 10021, dept)
        except Exception as e:
            res["errors"].append(f"qc head {head}: {e}"); continue
        for cat in (1, 2, 3, 4):
            if (ward, cat) in exist:
                continue
            pool = by_cat.get(cat, [])
            if not pool:
                continue
            picks = pool[: min(5, len(pool))]
            rows = []
            for j, it in enumerate(picks):
                checked = 10 + (j % 4) * 5
                short = 1 if (j + cat) % 5 == 0 else 0
                rows.append({"itemId": it["id"], "checkedNum": checked, "qualifiedNum": checked - short,
                             "problem": "个别病历护理记录签名不及时" if short else None,
                             "causeAnalysis": "责任护士交接班时段集中补记" if short else None,
                             "rectifyMeasure": "班次结束前完成当班记录并双人核对" if short else None})
            body = {"wardId": ward, "checkMonth": "2026-12",
                    "checkDate": (TODAY - datetime.timedelta(days=(dept % 9) + cat)).isoformat(),
                    "category": cat, "summary": "本月护理质量专项检查，问题已现场反馈并限期整改",
                    "items": rows}
            r = S.call("/nursing/qc/checkUpsert", body, token=th)
            if not ok(r):
                res["errors"].append(f"qc {ward}/{cat}: {r.get('message')}"); continue
            res["qc"] += 1
            cid = (r.get("data") or {}).get("id")
            if cid and (cat % 2 == 0):
                rr = S.call("/nursing/qc/checkStatus", {"id": cid, "status": 2}, token=th)
                if ok(rr):
                    res["qcConfirmed"] += 1
    # 月度台账重算
    try:
        th = sess("mengyuni", 10021, 19580003)
        r = S.call("/nursing/qc/recalc", {"statMonth": "2026-12"}, token=th)
        res["qcRecalc"] = r.get("code")
    except Exception as e:
        res["errors"].append(f"qc recalc: {e}")


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("all", "vte"):
        seed_vte()
    if what in ("all", "qc"):
        seed_qc()
    print(json.dumps(res, ensure_ascii=False, indent=2))
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "seed_batch3_result.json"), "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)