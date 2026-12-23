import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

const DEPTS = ["手术部", "麻醉医学中心", "放射科", "超声医学科", "医学检验科", "输血科", "核医学科", "功能科",
  "内镜中心", "病理科", "高压氧科", "门诊西药房", "门诊中药房", "住院药房", "静脉配液中心", "财务部",
  "门诊部", "客户服务中心", "体检科", "特需体检中心", "门诊治疗室", "门诊输液室"]

const ph = DEPTS.map(() => "?").join(",")
const [rows] = await db.query(`SELECT b.org_name, b.employee_id, b.employee_name, b.schedule_date, b.work_minutes, s.is_night
  FROM biz_schedule b LEFT JOIN biz_shift s ON s.id=b.shift_id
  WHERE b.del_flag=0 AND b.duty_status=1 AND b.org_name IN (${ph}) AND b.schedule_date BETWEEN '2026-12-21' AND '2027-01-03'`, DEPTS)

const byDept = new Map()
for (const r of rows) {
  const o = byDept.get(r.org_name) || { ppl: new Set(), days: new Map(), perWeek: new Map() }
  o.ppl.add(r.employee_id)
  o.days.set(r.schedule_date, (o.days.get(r.schedule_date) || 0) + 1)
  const d = new Date(r.schedule_date + "T00:00:00"); const wd = d.getDay() === 0 ? 7 : d.getDay(); const mon = new Date(d); mon.setDate(d.getDate() - (wd - 1))
  const k = `${r.employee_id}#${mon.getMonth() + 1}/${mon.getDate()}`
  o.perWeek.set(k, (o.perWeek.get(k) || 0) + Number(r.work_minutes))
  byDept.set(r.org_name, o)
}
console.log("科室\t在岗人数\t日均在岗\t每班人均h\t周工时超48h人数")
for (const n of DEPTS) {
  const o = byDept.get(n); if (!o) { console.log(`${n}\t0`); continue }
  const dayCounts = [...o.days.values()]
  const avg = (dayCounts.reduce((a, b) => a + b, 0) / dayCounts.length).toFixed(1)
  const over = [...o.perWeek.values()].filter((m) => m > 2880).length
  console.log(`${n}\t${o.ppl.size}\t${avg}\t${(rows.filter((r) => r.org_name === n).length / o.ppl.size / 2).toFixed(1)}\t${over}`)
}
const tot = rows.length
console.log(`\n合计 ${tot} 个在岗班次，${new Set(rows.map((r) => r.employee_id)).size} 人`)
const [cl] = await db.query(`SELECT org_name, schedule_date, COUNT(*) n FROM biz_schedule WHERE del_flag=0 AND duty_status=1 AND org_name IN ('门诊治疗室','门诊输液室') AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' GROUP BY org_name, schedule_date ORDER BY org_name, schedule_date`)
console.log("\n门诊两科室本周每日在岗人数:", cl.map((x) => `${x.org_name.slice(2)}${x.schedule_date.slice(5)}=${x.n}`).join(" "))
await db.end()
