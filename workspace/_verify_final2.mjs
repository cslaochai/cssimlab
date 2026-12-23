import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const DEPTS = ["手术部","麻醉医学中心","放射科","超声医学科","医学检验科","输血科","核医学科","功能科","内镜中心","病理科","高压氧科","门诊西药房","门诊中药房","住院药房","静脉配液中心","财务部","门诊部","客户服务中心","体检科","特需体检中心","门诊治疗室","门诊输液室"]
const ph = DEPTS.map(() => "?").join(",")
// 本次范围内 周工时>48h 名单
const [h] = await db.query(`SELECT b.org_name, b.employee_name, SUM(b.work_minutes) m
  FROM biz_schedule b WHERE b.del_flag=0 AND b.duty_status=1 AND b.org_name IN (${ph})
   AND b.schedule_date BETWEEN '2026-12-21' AND '2027-01-03'
  GROUP BY b.org_name, b.employee_name, YEARWEEK(b.schedule_date,1) HAVING m>2880 ORDER BY m DESC`, DEPTS)
console.log(`本次铺排范围 周工时>48h：${h.length} 人次`)
for (const x of h) console.log(`  ${x.org_name} ${x.employee_name} ${(x.m/60).toFixed(0)}h`)
// 门诊治疗室 逐人明细（本周）
const [c] = await db.query(`SELECT employee_name, GROUP_CONCAT(DATE_FORMAT(schedule_date,'%m-%d') ORDER BY schedule_date) d, COUNT(*) n, SUM(work_minutes) m
  FROM biz_schedule WHERE del_flag=0 AND duty_status=1 AND org_name='门诊治疗室' AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27'
  GROUP BY employee_name ORDER BY n DESC`)
console.log("\n门诊治疗室 本周逐人：")
for (const x of c) console.log(`  ${x.employee_name} ${x.n}班 ${(x.m/60).toFixed(1)}h  ${x.d}`)
await db.end()
