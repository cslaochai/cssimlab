import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

for (const dept of ["19580030", "19580115"]) {
  console.log("=========", dept)
  const [rows] = await db.query(
    `SELECT DATE(s.schedule_date) d, s.employee_name, f.shift_name, s.start_time, s.end_time, s.work_minutes, s.duty_status, s.create_by
       FROM biz_schedule s LEFT JOIN biz_shift f ON f.id = s.shift_id
      WHERE s.org_type = 1 AND s.org_id = ? AND s.del_flag = 0 AND s.schedule_date BETWEEN '2026-12-21' AND '2026-12-27'
      ORDER BY d, f.shift_name, s.employee_name`, [dept])
  for (const r of rows) console.log(String(r.d).slice(5, 10), r.employee_name, r.shift_name || "-", r.start_time + "-" + r.end_time, r.work_minutes + "min", "duty=" + r.duty_status, "by=" + r.create_by)
  const [sum] = await db.query(
    `SELECT COUNT(*) rows_, SUM(duty_status = 1) on_, MIN(create_time) f, MAX(create_time) l
       FROM biz_schedule WHERE org_type = 1 AND org_id = ? AND del_flag = 0 AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27'`, [dept])
  console.log("summary", JSON.stringify(sum[0]))
}
await db.end()
