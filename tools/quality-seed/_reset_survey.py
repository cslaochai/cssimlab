# -*- coding: utf-8 -*-
"""清掉本轮第一次满意度造数（120 份答卷 + 发放单 + 自动投诉单），重跑一遍更贴近真实分布的数据。

只删本脚本今天新造的行：答卷/发放单按 last_run.json 的主键；投诉单按 remark 的自动登记标记。
"""
import json
import os
import pymysql

HERE = os.path.dirname(os.path.abspath(__file__))
DB = dict(host='192.168.88.132', port=3306, user='xz_feng', password='Feng123456!',
          database='hn_biz_his', charset='utf8mb4', cursorclass=pymysql.cursors.DictCursor)

with open(r"E:\work_source\his_cslk\cssimlab\tools\quality-seed\last_run.json", encoding="utf-8") as f:
    data = json.load(f)
surveys = data["survey"]
ans_ids = [int(s["answerId"]) for s in surveys]
dsp_ids = [int(s["dispatchId"]) for s in surveys]

con = pymysql.connect(**DB)
cur = con.cursor()
cur.execute("DELETE FROM biz_survey_answer_item WHERE answer_id IN %s", (tuple(ans_ids),))
print("answer_item", cur.rowcount)
cur.execute("DELETE FROM biz_survey_answer WHERE id IN %s", (tuple(ans_ids),))
print("answer", cur.rowcount)
cur.execute("DELETE FROM biz_survey_dispatch WHERE id IN %s", (tuple(dsp_ids),))
print("dispatch", cur.rowcount)
# 第一次失败留下的孤儿发放单（未回收、今天创建）
cur.execute("""DELETE FROM biz_survey_dispatch WHERE del_flag=0 AND answer_id IS NULL
               AND create_time >= '2026-12-16 17:00:00'""")
print("orphan dispatch", cur.rowcount)
# 自动登记的投诉单
cur.execute("""SELECT id, case_no, patient_name, create_time, remark FROM biz_dispute_case
               WHERE create_time >= '2026-12-16 00:00:00' AND remark LIKE '%由满意度答卷自动登记%'""")
print("待删投诉单", cur.fetchall())
cur.execute("""DELETE FROM biz_dispute_case WHERE create_time >= '2026-12-16 00:00:00'
               AND remark LIKE '%由满意度答卷自动登记%'""")
print("dispute", cur.rowcount)
con.commit()
con.close()
