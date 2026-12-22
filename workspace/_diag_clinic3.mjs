import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

for (const dept of [19580115, 19580114]) {
  console.log("======== dept", dept)
  const [rows] = await db.query(
    `SELECT DATE(schedule_date) d, employee_name, shift_id, start_time, end_time, duty_status, publish_status, work_minutes
       FROM biz_schedule
      WHERE org_type = 1 AND org_id = ? AND schedule_date BETWEEN '2026-12-14' AND '2027-01-10' AND del_flag = 0
      ORDER BY d, employee_name`, [String(dept)])
  console.log("rows:", rows.length)
  const agg = new Map()
  for (const r of rows) {
    const d = String(r.d).slice(0, 10)
    console.log(d, r.employee_name, "shift=" + r.shift_id, r.start_time + "-" + r.end_time, "duty=" + r.duty_status, "pub=" + r.publish_status, "min=" + r.work_minutes)
    if (d >= "2026-12-21" && d <= "2026-12-27" && Number(r.duty_status) === 1) {
      const a = agg.get(r.employee_name) || { days: 0, min: 0 }
      a.days++; a.min += Number(r.work_minutes || 0)
      agg.set(r.employee_name, a)
    }
  }
  console.log("-- 本周每人（12-21~12-27 上班）--")
  for (const [k, v] of agg) console.log(k, v.days + "天", (v.min / 60) + "h")

  const [nurses] = await db.query(
    `SELECT e.id, e.emp_name, r.role_code, r.role_name, p.dept_id, p.effective_date, p.expire_date
       FROM sys_employee e
       JOIN sys_employee_post p ON p.employee_id = e.id
       JOIN sys_role r ON r.id = p.role_id
      WHERE p.dept_id = ? AND e.del_flag = 0
      ORDER BY r.role_code, e.emp_name`, [dept])
  console.log("-- 岗位 --")
  for (const n of nurses) console.log(n.emp_name, n.role_code, n.role_name, n.effective_date, "~", n.expire_date)
}
await db.end()
