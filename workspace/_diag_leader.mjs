import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const ids = "'19580109','19580039','19580036','19580037','19580035','19580043','19580044','19580045','19580072','19580073','19580095','19580096'"

console.log("---- sys_department 负责人相关列 ----")
const [cols] = await db.query("SHOW COLUMNS FROM sys_department")
console.log(cols.filter(c => /leader|auditor|director|head|manager|master|principal/i.test(c.Field)).map(c => `${c.Field}:${c.Type}`).join("\n"))

console.log("\n---- 12 个平台科室的负责人/审核人 ----")
const [a] = await db.query(`SELECT d.id, d.dept_name, d.dept_leader_id, d.nursing_auditor_id, d.schedule_auditor_id,
    (SELECT emp_name FROM sys_employee WHERE id=d.dept_leader_id) leader_name,
    (SELECT emp_name FROM sys_employee WHERE id=d.nursing_auditor_id) nur_name,
    (SELECT emp_name FROM sys_employee WHERE id=d.schedule_auditor_id) sch_name
  FROM sys_department d WHERE d.id IN (${ids}) ORDER BY d.id`)
console.log(JSON.stringify(a, null, 1))

console.log("\n---- 全院的科主任 10037 挂在哪些科室（前 20） ----")
const [b] = await db.query(`SELECT d.dept_name, e.emp_name, e.emp_code, COUNT(*) OVER () total
  FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id AND r.role_code='10037'
  JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
  JOIN sys_department d ON d.id=p.dept_id GROUP BY d.dept_name, e.emp_name, e.emp_code LIMIT 20`)
console.log(JSON.stringify(b.slice(0, 20), null, 1))

await db.end()
