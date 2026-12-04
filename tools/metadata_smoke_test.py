"""元数据校验冒烟：报文本体坏了该被拦，缺单才该算孤儿。

只发检查完成事件、不发签到，避免触发设备派单白扫。
"""
import json, os, time, requests, paho.mqtt.client as mqtt

SIM = os.environ.get("SIM_BASE", "http://localhost:18099") + "/api/sim/inspectionSim"
PREFIX = "his/iot"
DEVICE = "CT-META"


def event(accession, study_uid, image_count, series):
    body = {"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "deviceId": DEVICE, "deviceType": "ct",
            "event": "STUDY_COMPLETE", "level": 1, "detail": f"{accession} 检查完成",
            "data": {"accessionNumber": accession, "manual": False, "deviceId": DEVICE,
                     "modality": "CT", "studyUid": study_uid, "imageCount": image_count}}
    if series is not None:
        body["data"]["series"] = series
    return body


cli = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="meta-smoke")
cli.connect("192.168.88.132", 1883, 30)
cli.loop_start()

before = requests.get(SIM + "/status", timeout=8).json()["data"]["metrics"]
print("基线：", before)

# 1. UID 与序列都合法，但队列里没这张单 → 应该记孤儿，不是元数据异常
cli.publish(f"{PREFIX}/ct/{DEVICE}/event", json.dumps(event(
    "METAPROBE-A", "1.2.826.0.1.3680043.10.1.999001.20261204123000", 3,
    [{"seriesNumber": 1, "sopClass": "CT Image Storage", "instanceCount": 3}]),
    ensure_ascii=False), qos=1)
time.sleep(2)

# 2. StudyUID 非法 → 元数据异常，不回填
cli.publish(f"{PREFIX}/ct/{DEVICE}/event", json.dumps(event(
    "METAPROBE-B", "not-a-uid", 3,
    [{"seriesNumber": 1, "sopClass": "CT Image Storage", "instanceCount": 3}]),
    ensure_ascii=False), qos=1)

# 3. 序列清单缺失 → 元数据异常
cli.publish(f"{PREFIX}/ct/{DEVICE}/event", json.dumps(event(
    "METAPROBE-C", "1.2.826.0.1.3680043.10.1.999003.20261204123010", 3, None),
    ensure_ascii=False), qos=1)

time.sleep(5)
after = requests.get(SIM + "/status", timeout=8).json()["data"]["metrics"]
print("结果：", after)
cli.loop_stop()
cli.disconnect()

delta_orphan = after["orphanStudies"] - before["orphanStudies"]
delta_bad = after["badMetadata"] - before["badMetadata"]
print(f"\n孤儿 +{delta_orphan}（应 1），元数据异常 +{delta_bad}（应 2）")
assert delta_orphan == 1, "缺单应只记 1 个孤儿"
assert delta_bad == 2, "UID 非法与序列缺失应各记 1 次"
print("PASS：非法报文被拦在孤儿统计之外")
