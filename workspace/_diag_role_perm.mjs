import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [rows] = await db.query(
  `SELECT r.role_code, r.role_name, GROUP_CONCAT(DISTINCT m.permission ORDER BY m.permission) perms
     FROM sys_role_menu rm JOIN sys_menu m ON m.id = rm.menu_id JOIN sys_role r ON r.id = rm.role_id
    WHERE r.del_flag = 0 AND (m.permission LIKE '%schedule%' OR m.permission LIKE '%clinic:source%' OR m.permission LIKE 'duty%' OR m.permission LIKE '%roster%')
    GROUP BY r.role_code, r.role_name ORDER BY CAST(r.role_code AS UNSIGNED)`)
for (const r of rows) console.log(`${r.role_code} ${r.role_name}: ${r.perms}`)

console.log("---- 无排班类权限的角色 ----")
const [none] = await db.query(
  `SELECT r.role_code, r.role_name FROM sys_role r WHERE r.del_flag = 0 AND r.role_code REGEXP '^[0-9]+$'
     AND NOT EXISTS (SELECT 1 FROM sys_role_menu rm JOIN sys_menu m ON m.id = rm.menu_id
                      WHERE rm.role_id = r.id AND (m.permission LIKE '%schedule%' OR m.permission LIKE '%clinic:source%' OR m.permission LIKE 'duty%' OR m.permission LIKE '%roster%'))
    ORDER BY CAST(r.role_code AS UNSIGNED)`)
console.log(none.map(r => `${r.role_code} ${r.role_name}`).join("；"))

console.log("---- 手术室护士/麻醉 覆盖 ----")
const [op] = await db.query(
  `SELECT '手术室护士' k, COUNT(DISTINCT e.id) staff,
          COUNT(DISTINCT CASE WHEN bs.employee_id IS NOT NULL THEN e.id END) scheduled
     FROM sys_employee e JOIN sys_employee_post p ON p.employee_id = e.id JOIN sys_role r ON r.id = p.role_id
     LEFT JOIN (SELECT DISTINCT employee_id FROM biz_schedule WHERE schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0) bs ON bs.employee_id = e.id
    WHERE r.role_code = '10042' AND e.del_flag = 0 AND e.status = 1`)
console.log(JSON.stringify(op))

await db.end()
