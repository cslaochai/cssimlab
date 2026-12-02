"""影像检查全链路冒烟测试（第 2 步）。

扮演三方：
  1. 影像设备：发 retained 在线状态，并在"扫完"后上报 STUDY_COMPLETE；
  2. HIS：往 his/sim/exam/task 推 ARRIVED 建单；
  3. HIS：订阅 his/sim/exam/result 收报告。

断言：
  A. 收到 STUDY_COMPLETE 的单，报告在"检查完成后"才产生，且带回 StudyUID；
  B. 只到检、没收到检查完成事件的单不出结果（影像单走长兜底，不会提前出）。

用法：python tools/imaging_chain_smoke_test.py --broker 192.168.88.132
"""
import argparse
import json
import time
import uuid

import paho.mqtt.client as mqtt

PREFIX = "his/iot"
TASK_TOPIC = "his/sim/exam/task"
RESULT_TOPIC = "his/sim/exam/result"

DEVICE_ID = "CT-SMOKE"


def arrived(record_id, record_no):
    return {
        "msgId": str(uuid.uuid4()),
        "event": "ARRIVED",
        "ts": int(time.time() * 1000),
        "data": {
            "recordId": record_id,
            "recordNo": record_no,
            "patientId": 9001,
            "patientNo": "MZ000901",
            "patientName": "李*",
            "gender": 1,
            "age": 62,
            "inspectionItemCode": "CT001",
            "inspectionItemName": "胸部CT平扫",
            "inspectionDeptName": "放射科",
            "bodyPart": "胸部",
            "clinicalDiagnosis": "体检发现肺部结节",
            "checkInTime": time.strftime("%Y-%m-%d %H:%M:%S"),
        },
    }


def study_complete(record_no, study_uid, image_count=48, record_id=0):
    t0 = time.strftime("%Y-%m-%d %H:%M:%S")
    return {
        "ts": t0,
        "deviceId": DEVICE_ID,
        "deviceType": "ct",
        "event": "STUDY_COMPLETE",
        "level": 1,
        "detail": f"{record_no} 检查完成，图像已发送",
        "data": {
            "accessionNumber": record_no,
            "manual": False,
            "deviceId": DEVICE_ID,
            "modality": "CT",
            "room": "CT室1",
            "recordId": record_id,
            "patientName": "李*",
            "bodyPart": "胸部",
            "startedAt": t0,
            "endedAt": t0,
            "studyUid": study_uid,
            "imageCount": image_count,
            "series": [{"seriesNumber": 1, "modality": "CT",
                        "sopClass": "CT Image Storage", "instanceCount": image_count}],
            "doseMas": 121.6,
        },
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--broker", default="192.168.88.132")
    args = ap.parse_args()

    results = []

    def on_result(_c, _u, msg):
        raw = json.loads(msg.payload.decode("utf-8"))
        # 结果主题上的报文是 {msgId, ts, data:{...}}，业务字段在 data 里
        results.append(raw.get("data", raw))

    his = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="smoke-chain-his")
    his.on_message = on_result
    his.connect(args.broker, 1883, 30)
    his.subscribe(RESULT_TOPIC, qos=1)
    his.loop_start()

    dev = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="smoke-chain-dev")
    dev.connect(args.broker, 1883, 30)
    dev.loop_start()

    status_topic = f"{PREFIX}/ct/{DEVICE_ID}/status"
    dev.publish(status_topic, json.dumps({
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "deviceId": DEVICE_ID,
        "deviceType": "ct",
        "state": "IDLE",
        "room": "CT室1",
    }, ensure_ascii=False), qos=1, retain=True)

    # 两张单：A001 会收到检查完成事件，A002 只有到检（对照组）。
    # 单号每次唯一，避免上一次跑完的单已经是 DONE 状态、不再出报告。
    suffix = str(int(time.time()))[-6:]
    rec_a, rec_b = 700000 + int(suffix), 710000 + int(suffix)
    no_a, no_b = f"JYCHAIN{suffix}A", f"JYCHAIN{suffix}B"
    his.publish(TASK_TOPIC, json.dumps(arrived(rec_a, no_a), ensure_ascii=False), qos=1)
    his.publish(TASK_TOPIC, json.dumps(arrived(rec_b, no_b), ensure_ascii=False), qos=1)
    print(f"[chain] 两张单已到检：{no_a}（会扫完）/ {no_b}（对照组，不扫）")
    time.sleep(3)

    uid = f"1.2.826.0.1.3680043.10.1.{rec_a}.20261130225000"
    dev.publish(f"{PREFIX}/ct/{DEVICE_ID}/event",
                json.dumps(study_complete(no_a, uid, 48, rec_a), ensure_ascii=False), qos=1)
    print(f"[chain] 设备上报检查完成：{no_a} studyUid={uid}")
    time.sleep(25)

    got_a = [r for r in results if str(r.get("recordId")) == str(rec_a)]
    got_b = [r for r in results if str(r.get("recordId")) == str(rec_b)]

    print(f"\n[chain] 收到报告 {len(results)} 条（A001 {len(got_a)} 条，A002 {len(got_b)} 条）")
    for r in results:
        print(f"  result → recordId={r.get('recordId')} 结论={r.get('resultConclusion')}")
    for r in got_a:
        print(f"           studyUid={r.get('studyUid')} deviceId={r.get('deviceId')} imageCount={r.get('imageCount')}")

    checks = [
        ("扫完的单在检查完成后出报告", len(got_a) == 1),
        ("报告带回 StudyUID", bool(got_a) and got_a[0].get("studyUid") == uid),
        ("报告带回设备与图像数", bool(got_a) and got_a[0].get("deviceId") == DEVICE_ID
         and got_a[0].get("imageCount") == 48),
        ("没扫完的单不出结果", len(got_b) == 0),
    ]
    print("\n[chain] 断言：")
    ok_all = True
    for name, ok in checks:
        ok_all = ok_all and ok
        print(f"  {'PASS' if ok else 'FAIL'}  {name}")

    # 收尾：把测试设备置为离线（直接发空报文会让消费端看到"状态为空"）
    dev.publish(status_topic, json.dumps({
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "deviceId": DEVICE_ID,
        "deviceType": "ct",
        "state": "OFFLINE",
    }, ensure_ascii=False), qos=1, retain=True)
    time.sleep(1)
    his.loop_stop()
    his.disconnect()
    dev.loop_stop()
    dev.disconnect()
    print(f"\n[chain] 结果：{'通过' if ok_all else '未通过'}")
    return 0 if ok_all else 1


if __name__ == "__main__":
    raise SystemExit(main())
