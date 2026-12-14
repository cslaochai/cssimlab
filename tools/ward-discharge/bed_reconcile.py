# -*- coding: utf-8 -*-
"""床位一致性修复：出院不回床、在院不占床这两类脏状态，按 releaseBed/占用口径对齐。"""
import pymysql

c = pymysql.connect(host='192.168.88.132', port=3306, user='xz_feng', password='Feng123456!',
                    database='hn_biz_his', charset='utf8mb4', cursorclass=pymysql.cursors.DictCursor)
cur = c.cursor()

# 1) 床位仍挂着已出院患者 -> 释放
cur.execute("""select b.bed_id, b.patient_id from sys_bed b
 where b.del_flag=0 and b.bed_status=2 and b.patient_id is not null
 and not exists (select 1 from biz_admission a
                 where a.patient_id=b.patient_id and a.del_flag=0 and a.admit_status=1)""")
stale = cur.fetchall()
for b in stale:
    cur.execute("update sys_bed set bed_status=1, patient_id=null, update_time=now() where bed_id=%s",
                (b["bed_id"],))
print("释放空挂床位:", len(stale))

# 2) 在院患者但床位状态不是占用 -> 占用并挂人
cur.execute("""select a.admission_id, a.bed_id, a.patient_id from biz_admission a
 join sys_bed b on b.bed_id=a.bed_id
 where a.del_flag=0 and a.admit_status=1 and b.bed_status<>2""")
loose = cur.fetchall()
for a in loose:
    cur.execute("update sys_bed set bed_status=2, patient_id=%s, update_time=now() where bed_id=%s",
                (a["patient_id"], a["bed_id"]))
print("补占床位:", len(loose))

# 3) 病区占用数按床位实际占用重算
cur.execute("""update sys_ward w set occupied_beds=(
   select count(*) from sys_bed b where b.ward_id=w.ward_id and b.del_flag=0 and b.bed_status=2)""")
print("重算病区占用:", cur.rowcount)
c.commit()

cur.execute("select bed_status, count(*) c from sys_bed where del_flag=0 group by bed_status")
print("床位状态:", cur.fetchall())
cur.execute("select count(*) c from biz_admission where del_flag=0 and admit_status=1")
print("在院:", cur.fetchone()["c"])
c.close()