import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

for (const u of ["19580114", "19580115"]) {
  const [[d]] = await db.query("SELECT dept_name FROM sys_department WHERE id = ?", [u])
  const [all] = await db.query(
    `SELECT e.emp_name, e.status, e.employment_status, e.ward_id, e.del_flag,
            GROUP_CONCAT(DISTINCT r.role_code ORDER BY r.role_code) roles,
            (SELECT u2.user_name FROM sys_user u2 WHERE u2.emp_id = e.id AND u2.del_flag = 0 LIMIT 1) acct,
            (SELECT u2.status FROM sys_user u2 WHERE u2.emp_id = e.id AND u2.del_flag = 0 LIMIT 1) acct_status
       FROM sys_employee e LEFT JOIN sys_employee_post p ON p.employee_id = e.id LEFT JOIN sys_role r ON r.id = p.role_id
      WHERE e.dept_id = ? GROUP BY e.id, e.emp_name, e.status, e.employment_status, e.ward_id, e.del_flag
      ORDER BY e.emp_code`, [u])
  console.log("=====", d.dept_name, u, "员工行数(含离职/停用):", all.length)
  for (const a of all) console.log(` ${a.emp_name} 状态=${a.status}/${a.employment_status} ward=${a.ward_id || "-"} del=${a.del_flag} 角色=${a.roles} 账号=${a.acct || "无"}/${a.acct_status ?? "-"}`)
  const [[sch]] = await db.query(
    `SELECT COUNT(DISTINCT employee_id) people FROM biz_schedule WHERE org_type = 1 AND org_id = ? AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND del_flag = 0`, [u])
  console.log("本周矩阵覆盖人数:", sch.people)
}
await db.end()
