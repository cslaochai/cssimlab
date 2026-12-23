import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- biz_schedule 本周(12-21~12-27) 按 staff_type ----")
const [s1] = await db.query(
  `SELECT staff_type, org_type, COUNT(DISTINCT employee_id) people, COUNT(*) rows_, SUM(duty_status = 1) on_
     FROM biz_schedule WHERE schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0
    GROUP BY staff_type, org_type ORDER BY staff_type, org_type`)
console.log(JSON.stringify(s1, null, 1))

console.log("---- biz_clinic_source 本周 按 staff_type ----")
const [s2] = await db.query(
  `SELECT staff_type, COUNT(DISTINCT doctor_id) people, COUNT(*) slots, SUM(status = 1) on_
     FROM biz_clinic_source WHERE schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0
    GROUP BY staff_type`)
console.log(JSON.stringify(s2, null, 1))

console.log("---- biz_duty_roster 本周 按 role_type ----")
const [s3] = await db.query(
  `SELECT role_type, COUNT(DISTINCT employee_id) people, COUNT(*) rows_
     FROM biz_duty_roster WHERE duty_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0
    GROUP BY role_type`)
console.log(JSON.stringify(s3, null, 1))

console.log("---- 本周三套排班各自覆盖的人，按角色归并 ----")
const [cov] = await db.query(
  `SELECT r.role_code, r.role_name, COUNT(DISTINCT e.id) staff,
          COUNT(DISTINCT CASE WHEN bs.employee_id IS NOT NULL THEN e.id END) in_nursing,
          COUNT(DISTINCT CASE WHEN cs.doctor_id IS NOT NULL THEN e.id END) in_clinic,
          COUNT(DISTINCT CASE WHEN dr.employee_id IS NOT NULL THEN e.id END) in_duty
     FROM sys_role r
     JOIN sys_employee_post p ON p.role_id = r.id
     JOIN sys_employee e ON e.id = p.employee_id AND e.del_flag = 0 AND e.status = 1
     LEFT JOIN (SELECT DISTINCT employee_id FROM biz_schedule WHERE schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0) bs ON bs.employee_id = e.id
     LEFT JOIN (SELECT DISTINCT doctor_id FROM biz_clinic_source WHERE schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0) cs ON cs.doctor_id = e.id
     LEFT JOIN (SELECT DISTINCT employee_id FROM biz_duty_roster WHERE duty_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0) dr ON dr.employee_id = e.id
    GROUP BY r.role_code, r.role_name
    ORDER BY CAST(r.role_code AS UNSIGNED)`)
for (const c of cov) console.log(`${c.role_code} ${c.role_name} 在岗${c.staff} 护理排班${c.in_nursing} 门诊排班${c.in_clinic} 值班${c.in_duty}`)

await db.end()
