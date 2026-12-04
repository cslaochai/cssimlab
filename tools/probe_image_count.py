"""验证：imageCount 与序列求和不一致时，按求和值回填（不是盲信汇总字段）。"""
import json, time, requests, paho.mqtt.client as mqtt

SIM = "http://localhost:18099/api/sim/inspectionSim"
rec = {"event": "ARRIVED", "recordId": 990005, "recordNo": "METAPROBE-D",
       "patientId": 9900005, "patientNo": "PA990005", "patientName": "校验患者",
       "gender": 1, "age": 45, "visitDate": "2026-12-04",
       "applyDeptName": "呼吸内科", "applyDoctorName": "沈春国",
       "inspectionItemCode": "CT001", "inspectionItemName": "胸部CT平扫",
       "inspectionDeptName": "放射科", "bodyPart": "胸部",
       "clinicalDiagnosis": "待查", "checkInTime": "2026-12-04 12:32:00"}

cli = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="meta-count")
cli.connect("192.168.88.132", 1883, 30)
cli.loop_start()

env = {"msgId": "meta-count-" + str(int(time.time())), "event": "ARRIVED",
       "ts": int(time.time() * 1000), "data": rec}
cli.publish("his/sim/exam/task", json.dumps(env, ensure_ascii=False), qos=1)
time.sleep(4)

before = requests.get(SIM + "/status", timeout=8).json()["data"]["metrics"]
print("建单后：", before)

body = {"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "deviceId": "CT-01", "deviceType": "ct",
        "event": "STUDY_COMPLETE", "level": 1, "detail": "METAPROBE-D 检查完成",
        "data": {"accessionNumber": "METAPROBE-D", "manual": False, "deviceId": "CT-01",
                 "modality": "CT",
                 "studyUid": "1.2.826.0.1.3680043.10.1.990005.20261204123200",
                 "imageCount": 99,
                 "series": [{"seriesNumber": 1, "sopClass": "CT Image Storage", "instanceCount": 2}]}}
cli.publish("his/iot/ct/CT-01/event", json.dumps(body, ensure_ascii=False), qos=1)
time.sleep(5)

after = requests.get(SIM + "/status", timeout=8).json()["data"]["metrics"]
print("完成后：", after)
print(f"badMetadata +{after['badMetadata'] - before['badMetadata']}（应 1）")
cli.loop_stop()
cli.disconnect()
