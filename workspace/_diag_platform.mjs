import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- biz_shift 按 use_scope ----")
const [a] = await db.query(`SELECT use_scope, COUNT(*) n, GROUP_CONCAT(DISTINCT shift_name ORDER BY shift_name SEPARATOR '|') names FROM biz_shift WHERE del_flag=0 GROUP BY use_scope`)
console.log(JSON.stringify(a, null, 1))

console.log("---- biz_shift apply_staff_type 分布 ----")
const [a2] = await db.query(`SELECT use_scope, apply_staff_type, COUNT(*) n FROM biz_shift WHERE del_flag=0 GROUP BY use_scope, apply_staff_type`)
console.log(JSON.stringify(a2, null, 1))

console.log("---- biz_schedule 全量按 staff_type ----")
const [b] = await db.query(`SELECT staff_type, org_type, COUNT(*) rows_, COUNT(DISTINCT employee_id) people, MIN(schedule_date) d1, MAX(schedule_date) d2 FROM biz_schedule WHERE del_flag=0 GROUP BY staff_type, org_type ORDER BY staff_type`)
console.log(JSON.stringify(b, null, 1))

console.log("---- 排班类权限码 ----")
const [c] = await db.query(`SELECT id, menu_name, permission, menu_type, parent_id FROM sys_menu WHERE permission LIKE '%schedule%' OR permission LIKE '%duty%' OR permission LIKE '%shift%' ORDER BY permission`)
console.log(JSON.stringify(c, null, 1))

console.log("---- 持有 staff:schedule:* 的角色 ----")
const [d] = await db.query(`SELECT m.permission, r.role_code, r.role_name, r.data_scope, COUNT(DISTINCT p.employee_id) ppl
   FROM sys_menu m JOIN sys_role_menu rm ON rm.menu_id=m.id JOIN sys_role r ON r.id=rm.role_id
   LEFT JOIN sys_employee_post p ON p.role_id=r.id
  WHERE m.permission LIKE 'staff:schedule%' GROUP BY m.permission, r.role_code, r.role_name, r.data_scope ORDER BY m.permission`)
console.log(JSON.stringify(d, null, 1))

console.log("---- biz_staff_plan_rule 概况 ----")
const [e] = await db.query(`SELECT * FROM biz_staff_plan_rule WHERE del_flag=0 LIMIT 5`)
console.log(JSON.stringify(e, null, 1))
const [e2] = await db.query(`SELECT COUNT(*) n, COUNT(DISTINCT dept_id) depts FROM biz_staff_plan_rule WHERE del_flag=0`)
console.log(JSON.stringify(e2, null, 1))

console.log("---- sys_department 列 ----")
const [f] = await db.query(`SHOW COLUMNS FROM sys_department`)
console.log(f.map(x => x.Field).join(", "))

await db.end()
