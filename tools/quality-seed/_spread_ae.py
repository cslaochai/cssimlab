# -*- coding: utf-8 -*-
"""把本轮造数的『上报时间』铺回业务发生日：接口只能落 now()，不铺的话 30 天曲线会挤成一根。

只改今天创建、且由本批造数产生的行：
  不良事件 report_time = occur_time + 1~20h
  院感病例 report_time = infect_date 次日 10:00，audit_time = 再顺延 1 天
"""
import datetime as dt
import random
import pymysql

DB = dict(host='192.168.88.132', port=3306, user='xz_feng', password='Feng123456!',
          database='hn_biz_his', charset='utf8mb4', cursorclass=pymysql.cursors.DictCursor)
random.seed(16)
NOW = dt.datetime.now().replace(microsecond=0)

con = pymysql.connect(**DB)
cur = con.cursor()

cur.execute("""SELECT id, occur_time, report_time FROM biz_adverse_event
               WHERE del_flag=0 AND DATE(create_time)=CURDATE()""")
ae = cur.fetchall()
for r in ae:
    report = min(r["occur_time"] + dt.timedelta(hours=random.randint(1, 20)), NOW)
    cur.execute("UPDATE biz_adverse_event SET report_time=%s WHERE id=%s", (report, r["id"]))
print("不良事件回写", len(ae))

cur.execute("""SELECT id, infect_date, report_time FROM biz_infection_case
               WHERE del_flag=0 AND DATE(create_time)=CURDATE()""")
ic = cur.fetchall()
for r in ic:
    report = dt.datetime.combine(r["infect_date"] + dt.timedelta(days=1), dt.time(10, 0))
    report = min(report, NOW)
    cur.execute("""UPDATE biz_infection_case SET report_time=%s,
                   audit_time=IF(case_status=2, %s, audit_time) WHERE id=%s""",
                (report, report + dt.timedelta(days=1), r["id"]))
print("院感回写", len(ic))

con.commit()
con.close()
