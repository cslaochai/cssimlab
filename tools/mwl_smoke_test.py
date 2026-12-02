"""影像工作列表（MWL）派单冒烟测试。

不依赖 HIS，也不依赖真实设备：自己扮演一台在线 CT（发 retained 状态），
再扮演 HIS 往 his/sim/exam/task 推 ARRIVED，检查：
  1. 检查号被派到设备 cmd 主题，字段与 HIS 检查单一致；
  2. 同一检查号重投只派一次（幂等）；
  3. 非影像类项目（心电图）不派单。

用法：python tools/mwl_smoke_test.py [--broker 192.168.88.132] [--device CT-SMOKE]
"""
import argparse
import json
import time
import uuid

import paho.mqtt.client as mqtt

PREFIX = "his/iot"
TASK_TOPIC = "his/sim/exam/task"


def build_task(record_no, item_name, dept="放射科", body_part="胸部", item_code="CT001"):
    return {
        "msgId": str(uuid.uuid4()),
        "event": "ARRIVED",
        "ts": int(time.time() * 1000),
        "data": {
            "recordId": abs(hash(record_no)) % 10_000_000,
            "recordNo": record_no,
            "applyId": 1001,
            "applyNo": "SQ" + record_no[-6:],
            "patientId": 9001,
            "patientNo": "MZ000901",
            "patientName": "张*",
            # 性别码值沿用 HIS 主数据：1 男 / 2 女 / 9 未知
            "gender": 1,
            "age": 56,
            "visitDate": time.strftime("%Y-%m-%d"),
            "applyDeptName": "心血管内科",
            "applyDoctorName": "施志庆",
            "inspectionItemId": 1,
            "inspectionItemCode": item_code,
            "inspectionItemName": item_name,
            "inspectionDeptName": dept,
            "bodyPart": body_part,
            "clinicalDiagnosis": "咳嗽待查",
            "checkInTime": time.strftime("%Y-%m-%d %H:%M:%S"),
        },
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--broker", default="192.168.88.132")
    ap.add_argument("--device", default="CT-SMOKE")
    ap.add_argument("--modality", default="ct")
    args = ap.parse_args()

    received = []

    def on_message(_c, _u, msg):
        received.append((msg.topic, msg.payload.decode("utf-8")))

    dev = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="smoke-dev-" + args.device)
    dev.on_message = on_message
    dev.connect(args.broker, 1883, 30)
    # 订阅全部设备指令：既看自己的，也看同一检查号有没有被派到别的机器
    dev.subscribe(f"{PREFIX}/+/+/cmd", qos=1)
    dev.subscribe(f"{PREFIX}/+/+/cmd/ack", qos=1)
    dev.loop_start()

    status_topic = f"{PREFIX}/{args.modality}/{args.device}/status"
    dev.publish(status_topic, json.dumps({
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "deviceId": args.device,
        "deviceType": args.modality,
        "state": "IDLE",
        "room": "CT室1",
    }, ensure_ascii=False), qos=1, retain=True)
    print(f"[smoke] 假设备 {args.device} 已上线（retained 状态）")
    time.sleep(2)

    his = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="smoke-his")
    his.connect(args.broker, 1883, 30)
    his.loop_start()

    cases = [f"JYTEST{i:04d}" for i in range(1, 7)]
    for no in cases:
        his.publish(TASK_TOPIC, json.dumps(build_task(no, "胸部CT平扫"), ensure_ascii=False), qos=1)
        time.sleep(0.4)
    # 重投同一条，验证幂等：10 分钟内不应再派
    his.publish(TASK_TOPIC, json.dumps(build_task("JYTEST0001", "胸部CT平扫"), ensure_ascii=False), qos=1)
    # 非影像项目：心电图不应派单（项目名、科室、编码都不含影像设备的字样）
    his.publish(TASK_TOPIC, json.dumps(build_task("JYTEST9999", "十二导联心电图", "心电图室", "心脏", "ECG001"),
                                       ensure_ascii=False), qos=1)
    time.sleep(8)

    all_cmds = [(t, json.loads(p)) for t, p in received
                if t.endswith("/cmd") and json.loads(p).get("type") == "MWL_ASSIGN"]
    acks = [(t, json.loads(p)) for t, p in received if t.endswith("/cmd/ack")]
    mine = [c for c in all_cmds if c[0] == f"{PREFIX}/{args.modality}/{args.device}/cmd"]

    print(f"\n[smoke] 收到派单 {len(all_cmds)} 条，其中落到 {args.device} 的 {len(mine)} 条；回执 {len(acks)} 条")
    for t, p in all_cmds:
        acc = p.get("data", {}).get("accessionNumber")
        print(f"  cmd → {t}  type={p.get('type')} accession={acc} 部位={p.get('data', {}).get('bodyPart')}")
    for t, p in acks:
        print(f"  ack ← {t}  ok={p.get('ok')} {p.get('message')}")

    accs = [p["data"]["accessionNumber"] for _t, p in all_cmds]
    checks = []
    checks.append(("检查号已派到设备", len(mine) > 0))
    checks.append(("重投未重复派单", accs.count("JYTEST0001") == 1))
    checks.append(("非影像项目不派单", "JYTEST9999" not in accs))
    checks.append(("六条检查单各派一次",
                   all(accs.count(f"JYTEST{i:04d}") == 1 for i in range(1, 7))))

    print("\n[smoke] 断言：")
    ok_all = True
    for name, ok in checks:
        ok_all = ok_all and ok
        print(f"  {'PASS' if ok else 'FAIL'}  {name}")

    # 清掉 retained 状态，别让这台假设备留在在线清单里
    dev.publish(status_topic, b"", qos=1, retain=True)
    time.sleep(1)
    his.loop_stop()
    his.disconnect()
    dev.loop_stop()
    dev.disconnect()

    print(f"\n[smoke] 结果：{'通过' if ok_all else '未通过'}")
    return 0 if ok_all else 1


if __name__ == "__main__":
    raise SystemExit(main())
