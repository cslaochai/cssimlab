import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const dept = 19580115
const [rows] = await db.query(
  `SELECT schedule_date, employee_id, employee_name, shift_id, start_time, end_time, duty_status, publish_status, work_minutes, org_type, org_id
     FROM biz_schedule
    WHERE org_type = 2 AND org_id = ? AND schedule_date BETWEEN '2026-12-14' AND '2027-01-11' AND del_flag = 0
    ORDER BY schedule_date, employee_name`, [dept])
console.log("rows:", rows.length)
for (const r of rows) {
  console.log(r.schedule_date, r.employee_name, "shift=" + r.shift_id, r.start_time + "-" + r.end_time, "duty=" + r.duty_status, "pub=" + r.publish_status, "min=" + r.work_minutes)
}

console.log("---- 按人汇总（12-21 起本周）----")
const agg = new Map()
for (const r of rows) {
  if (String(r.schedule_date).slice(0, 10) < "2026-12-21" || String(r.schedule_date).slice(0, 10) > "2026-12-27") continue
  if (Number(r.duty_status) !== 1) continue
  const k = r.employee_name
  const a = agg.get(k) || { days: 0, min: 0 }
  a.days++; a.min += Number(r.work_minutes || 0)
  agg.set(k, a)
}
for (const [k, v] of agg) console.log(k, v.days + "天", (v.min / 60) + "h")

console.log("---- 科室护理人员池 ----")
const [nurses] = await db.query(
  `SELECT e.id, e.emp_name, p.role_code, p.dept_id, p.effective_date, p.expire_date
     FROM sys_employee e JOIN sys_employee_post p ON p.employee_id = e.id
    WHERE p.dept_id = ? AND p.role_code IN ('10014','10021','10020','10056','10057','10054') AND e.del_flag = 0
    ORDER BY e.emp_name`, [dept])
console.log("pool:", nurses.length)
for (const n of nurses) console.log(n.emp_name, n.role_code, n.effective_date, "~", n.expire_date)

await db.end()
