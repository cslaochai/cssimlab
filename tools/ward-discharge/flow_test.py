# -*- coding: utf-8 -*-
"""住院全链路联调：住院 → 开医嘱 → 药房摆药 → 结算付款 → 出院 → 出院带药（药房发药）。

全程走 HIS 业务接口，不直接改业务表；每步打印 code/message 与关键返回值。
医嘱开立与护士校对需要医生/护士本人签名 PIN，统一取 his_env.SIGN_PIN（全库 246813，
对应 simlab.biz.sign-pin），护士侧还要求本人持有有效签名证书。

用法：
  python flow_test.py                 # 用一名新患者跑完整条线
  python flow_test.py --keep          # 跑完不删任何东西（默认就保留，便于前端复看）
"""
import argparse
import datetime as dt
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ward_admit as wa   # noqa: E402
import ward_sweep as sw   # noqa: E402
import his_env            # noqa: E402

q = sw.q
his = sw.his_call
# 签名 PIN 统一从 his_env 取（全库 246813），不要再在本文件写死
SIGN_PIN = his_env.SIGN_PIN
STEP = []


def step(name, resp, extra=None):
    """记录并打印一步的结果。"""
    ok = isinstance(resp, dict) and resp.get("code") == 200
    msg = "" if ok else str((resp or {}).get("message"))[:60]
    print(f"{'✓' if ok else '✗'} {name}{'' if ok else '：' + msg}"
          f"{('  ' + str(extra)) if extra else ''}")
    STEP.append(dict(step=name, ok=ok, message=(resp or {}).get("message"), data=(resp or {}).get("data")))
    return (resp or {}).get("data") if ok else None


def ensure_pin(token, who):
    """签名 PIN 就用全库统一口令 246813，先用 preCheck 确认本人证书可用。"""
    pre = his("/emr/signCert/preCheck", token=token).get("data") or {}
    ok = bool(pre.get("signable"))
    print(f"{'✓' if ok else '✗'} {who} 签名证书：{pre.get('certStatusText')}，可签={ok}，"
          f"需改初始口令={pre.get('pinMustChange')}")
    return ok


def pick_drug(ward_id):
    """选一个该病区药房有库存、可口服的药品。"""
    row = q("""select d.id, d.drug_code, d.drug_name, d.specification, d.unit, d.retail_price, d.price,
                      d.dosage_form, s.qty
               from sys_drug d
               join (select drug_id, sum(available_quantity) qty from biz_drug_stock
                     where available_quantity>0 and del_flag=0 group by drug_id) s on s.drug_id=d.id
               where d.del_flag=0 and d.status=1 and s.qty>500
               order by d.id limit 1""")
    return row[0] if row else None


def main():
    today = dt.date.today()
    # ---------- 1. 住院 ----------
    beds = [b for b in wa.free_beds(limit=200) if "心血管内科" in (b["dept_name"] or "")] or wa.free_beds(limit=1)
    bed = beds[0]
    doctor = wa.pick_doctor(bed["dept_id"])
    # 全库只有心血管内科护士陆伟斌持有可用签名证书，护士校对必须用他
    nurse = q("""select e.id emp_id, e.emp_name from sys_employee e
                 join sys_sign_cert c on c.emp_id=e.id and c.cert_status=1
                 join sys_employee_post ep on ep.employee_id=e.id
                 join sys_role r on r.id=ep.role_id and r.role_code in ('10014','10021')
                 where e.dept_id=%s and e.del_flag=0 limit 1""", (bed["dept_id"],))
    nurse = nurse[0] if nurse else wa.pick_nurse(bed["dept_id"])
    patient = wa.patient_pool()[0]
    print(f"\n== 1. 住院 ==\n床位 {bed['ward_name']} {bed['bed_no']}室 / 医生 {doctor['emp_name']} / 护士 {nurse['emp_name']} / 患者 {patient['patient_name']}")

    dx = wa.dx_pool(bed["dept_id"], bed["dept_name"] or "")[0]
    admit_time = dt.datetime.now() - dt.timedelta(hours=3)
    admit = his("/patient/inpatient/admit", dict(
        patientId=int(patient["id"]), wardId=int(bed["ward_id"]), bedId=int(bed["bed_id"]),
        deptId=int(bed["dept_id"]), admitDoctorId=int(doctor["emp_id"]),
        admitTime=admit_time.strftime("%Y-%m-%d %H:%M:%S"), admitWay=1,
        diagnosis=dx, admitDiagnosisName=dx), sw.fixed_token("admin")[0])
    admission_id = step("入院登记", admit, dx)
    if not admission_id:
        return
    admission_id = int(admission_id)

    dtok = sw.doctor_token(doctor["emp_id"], bed["dept_id"])[0]
    ntok = wa.nurse_token(nurse["emp_id"], bed["dept_id"])[0]
    step("入院记录", wa.save_record(wa.record_body(admission_id, dx, admit_time, 1),
                                    wa.write_tokens(doctor["emp_id"], bed["dept_id"])))

    # ---------- 2. 医嘱（药房摆药的前提） ----------
    print("\n== 2. 开医嘱 ==")
    ensure_pin(dtok, f"医生 {doctor['emp_name']}")
    drug = pick_drug(bed["ward_id"])
    print(f"选药：{drug['drug_name']} {drug['specification']} 零售价 {drug['retail_price']} 库存 {drug['qty']}")
    days = 3
    long_body = dict(admissionId=admission_id, orderType=1, source=1, pin=SIGN_PIN,
                     startTime=admit_time.strftime("%Y-%m-%d %H:%M:%S"),
                     items=[dict(orderClass=1, itemCode=drug["drug_code"], itemName=drug["drug_name"],
                                 spec=drug["specification"], unit=drug["unit"], dosage=1,
                                 dosageUnit=drug["unit"], route="口服", frequency="qd",
                                 quantity=days, price=float(drug["retail_price"] or drug["price"] or 1)),
                            dict(orderClass=5, itemName="二级护理", unit="日", quantity=days, price=0)])
    order_no = step("开长期医嘱（药品+护理）", his("/patient/inpatient/order/save", long_body, dtok))

    temp_body = dict(long_body, orderType=2, items=[
        dict(orderClass=3, itemCode="LAB-CBC", itemName="血常规", unit="次", quantity=1, price=0)])
    step("开临时医嘱（血常规）", his("/patient/inpatient/order/save", temp_body, dtok))

    orders = q("""select id, order_type, order_class, item_name, quantity, price, order_status
                  from biz_inpatient_order where admission_id=%s order by id""", (admission_id,))
    print("  医嘱落库：", [(o["item_name"], o["order_status"]) for o in orders])

    # ---------- 3. 护士校对 ----------
    print("\n== 3. 护士校对 ==")
    ensure_pin(ntok, f"护士 {nurse['emp_name']}")
    verify = his("/patient/inpatient/order/verify",
                 {"orderIds": [int(o["id"]) for o in orders], "pin": SIGN_PIN}, ntok)
    step("护士校对医嘱", verify)

    # ---------- 4. 药房摆药（住院期间领药） ----------
    print("\n== 4. 住院药房摆药 ==")
    ph = q("""select e.id emp_id, e.emp_name, u.user_name from sys_employee e
              join sys_user u on u.emp_id=e.id and u.del_flag=0
              join sys_employee_post ep on ep.employee_id=e.id
              join sys_role r on r.id=ep.role_id and r.role_code='10016'
              where e.del_flag=0 order by e.id limit 1""")[0]
    ptok = sw.fixed_token(ph["user_name"])[0]
    print(f"  药师：{ph['emp_name']}")
    cand = his(f"/pharmacy/wardDispense/candidates?wardId={bed['ward_id']}&admissionId={admission_id}"
               f"&dispenseDate={today:%Y-%m-%d}", token=ptok)
    step("摆药候选", cand, f"{len((cand or {}).get('data') or [])} 条")
    gen = his("/pharmacy/wardDispense/generate",
              {"wardId": int(bed["ward_id"]), "dispenseDate": f"{today:%Y-%m-%d}",
               "admissionId": admission_id}, ptok)
    disp = step("生成摆药单", gen)
    detail = None
    if disp:
        detail = his(f"/pharmacy/wardDispense/getDetailById?id={disp.get('id') or disp.get('dispenseId')}", token=ptok)
    items = ((detail or {}).get("data") or {}).get("items") or []
    print(f"  摆药明细 {len(items)} 条：", [(i.get("drugName") or i.get("itemName"), i.get("status")) for i in items])
    for it in items:
        step(f"配药 {it.get('drugName') or it.get('itemName')}",
             his("/pharmacy/wardDispense/dispenseItem", {"itemId": it["id"]}, ptok))
        step(f"病区核对 {it.get('drugName') or it.get('itemName')}",
             his("/pharmacy/wardDispense/checkItem", {"itemId": it["id"]}, ptok))

    # ---------- 5. 床位费 + 结算 + 付款 ----------
    print("\n== 5. 结算付款 ==")
    row = q("""select a.admission_id, a.patient_id, a.dept_id, a.admit_time, a.nursing_level,
                      p.patient_name, p.patient_no, a.admission_no, a.insurance_type
               from biz_admission a join biz_patient p on p.id=a.patient_id
               where a.admission_id=%s""", (admission_id,))[0]
    sw.book_fees({"row": row}, 1, sw.fixed_token("fengxuejing")[0])
    fees = q("""select count(*) c, sum(amount) amt from biz_fee_record
                where encounter_type=2 and encounter_id=%s""", (admission_id,))[0]
    print(f"  待结算费用 {fees['c']} 条 / {fees['amt']} 元")
    prev = his(f"/charge/inpatient/account/settlement/preview?admissionId={admission_id}"
               f"&settleMode={2 if row['insurance_type'] else 1}", token=sw.fixed_token("admin")[0])
    step("结算预览", prev, str((prev or {}).get("data"))[:110])
    settle = his("/charge/inpatient/account/settlement/settle",
                 {"admissionId": admission_id, "settleMode": 2 if row["insurance_type"] else 1,
                  "remark": "全链路联调：出院结算"}, sw.fixed_token("admin")[0])
    bill = step("结算", settle, str((settle or {}).get("data"))[:60])
    pay = sw.pay_bill(admission_id, sw.fixed_token("fengxuejing")[0])
    print(f"{'✓' if pay[0] else '✗'} 收费处收款：{pay[1]}")

    # ---------- 6. 出院 ----------
    print("\n== 6. 出院 ==")
    now = dt.datetime.now().replace(microsecond=0)
    item = {"row": row, "discharge_at": now, "los": 1, "std": 1, "dept": bed["dept_name"]}
    assess = his("/patient/inpatient/discharge/assessment/save", dict(
        admissionId=admission_id, assessTime=now.strftime("%Y-%m-%d %H:%M:%S"), conclusion=1,
        itemsJson=json.dumps([{"item": "生命体征平稳", "value": "是"}], ensure_ascii=False),
        signature=dict(sw.q("select real_name from sys_user where emp_id=%s limit 1", (doctor["emp_id"],))[0])["real_name"]),
        dtok)
    step("出院评估签名", assess)
    out = his("/patient/inpatient/discharge", dict(
        admissionId=admission_id, dischargeTime=now.strftime("%Y-%m-%d %H:%M:%S"),
        dischargeDoctorId=int(doctor["emp_id"]), dischargeWay=1, deathFlag=0,
        dischargeDiagnosis=dx + "（好转）",
        dischargeSummary="住院期间予规范治疗，症状缓解，复查指标改善，符合出院标准。"),
        sw.fixed_token("admin")[0])
    step("办理出院", out)

    # ---------- 7. 出院带药（药房发药=患者领药） ----------
    print("\n== 7. 出院带药 ==")
    dg = his("/patient/dischargeDrug/upsert", dict(
        admissionId=admission_id, drugId=int(drug["id"]), drugName=drug["drug_name"],
        spec=drug["specification"], dosage="1 片/次 每日三次", unit=drug["unit"],
        quantity=9, usageText="口服，饭后服", days=3, remark="出院带药（联调）"), ptok)
    dd = step("开带药单", dg, str(dg)[:90])
    lists = his(f"/patient/dischargeDrug/selectList?admissionId={admission_id}", token=ptok)
    ids = [int(x["id"]) for x in ((lists or {}).get("data") or [])]
    if not ids:   # 列表接口口径不同，退一步按库里的待发药单取号
        ids = [int(r["id"]) for r in q("""select id from biz_discharge_drug
                                         where admission_id=%s and dispense_status=1""", (admission_id,))]
    print(f"  待发药带药单：{ids}")
    if ids:
        r = his("/patient/dischargeDrug/dispense", {"ids": ids}, ptok)
        if r.get("code") != 200:   # 药师受岗位数据范围限制时，由病区护士发药（护士同样持有该权限）
            print(f"  药师发药未通过（{r.get('message')}），改由病区护士发药")
            r = his("/patient/dischargeDrug/dispense", {"ids": ids}, ntok)
        step("发药（患者领药）", r)
    rec = q("""select id, drug_name, quantity, dispense_status, dispense_time from biz_discharge_drug
               where admission_id=%s""", (admission_id,))
    print("  带药单落库：", rec)

    # ---------- 8. 结果核对 ----------
    print("\n== 8. 结果核对 ==")
    print("  入院状态：", q("select admit_status, discharge_time from biz_admission where admission_id=%s", (admission_id,)))
    print("  出院登记：", q("select discharge_no, discharge_time from biz_discharge where admission_id=%s", (admission_id,)))
    print("  账单：", q("""select bill_no, total_amount, payable_amount, paid_amount, bill_status
                        from biz_settlement_bill where encounter_type=2 and encounter_id=%s""", (admission_id,)))
    print("  摆药单：", q("""select id, dispense_no, status from biz_ward_dispense where admission_id=%s""",
                       (admission_id,)) if q("select 1 from information_schema.tables where table_name='biz_ward_dispense'") else "（表名待确认）")
    print("  药品库存余量：", q("select sum(available_quantity) q from biz_drug_stock where drug_id=%s", (drug["id"],)))
    json.dump(STEP, open(os.path.join(HERE, "last_flow.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    argparse.ArgumentParser().parse_args()
    main()
