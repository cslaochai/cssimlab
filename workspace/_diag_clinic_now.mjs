import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

for (const dept of ["门诊治疗室", "门诊输液室"]) {
  const [rows] = await db.query(`SELECT b.employee_name, b.schedule_date, s.shift_name, b.work_minutes
    FROM biz_schedule b LEFT JOIN biz_shift s ON s.id=b.shift_id
    WHERE b.del_flag=0 AND b.org_name=? AND b.schedule_date BETWEEN '2026-12-21' AND '2026-12-27'
    ORDER BY b.schedule_date, b.employee_name`, [dept])
  const byPerson = {}
  for (const r of rows) { (byPerson[r.employee_name] ||= []).push(`${r.schedule_date.slice(5)}(${r.shift_name || "无班次"})`) }
  console.log(`\n【${dept}】本周 ${rows.length} 行，涉及 ${Object.keys(byPerson).length} 人`)
  for (const [n, v] of Object.entries(byPerson)) console.log(`  ${n}: ${v.length} 天 / ${(v.length * 8)}h → ${v.join(" ")}`)
  const byDay = {}
  for (const r of rows) (byDay[r.schedule_date] ||= []).push(r.employee_name)
  console.log("  每日人数: " + Object.keys(byDay).sort().map((d) => `${d.slice(5)}=${byDay[d].length}`).join(" "))
}
await db.end()
