import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const units = [19580003, 19580024, 19580030, 19580031, 19580032, 19580033, 19580039, 19580041, 19580061, 19580064, 19580066, 19580068, 19580069, 19580072, 19580074, 19580089, 19580090, 19580091, 19580114, 19580115]
const rows = []
for (const u of units) {
  const [[d]] = await db.query("SELECT dept_name FROM sys_department WHERE id = ?", [String(u)])
  const [[emp]] = await db.query("SELECT COUNT(*) c FROM sys_employee WHERE dept_id = ? AND del_flag = 0 AND status = 1", [String(u)])
  const [heads] = await db.query(
    `SELECT e.emp_name, u.user_name, u.status us, GROUP_CONCAT(DISTINCT r2.role_code) roles
       FROM sys_employee_post p
       JOIN sys_employee e ON e.id = p.employee_id
       JOIN sys_role r ON r.id = p.role_id AND r.role_code = '10021'
       LEFT JOIN sys_user u ON u.emp_id = e.id AND u.del_flag = 0
       LEFT JOIN sys_employee_post p2 ON p2.employee_id = e.id
       LEFT JOIN sys_role r2 ON r2.id = p2.role_id
      WHERE p.dept_id = ? AND e.del_flag = 0 AND (p.expire_date IS NULL OR p.expire_date > NOW())
      GROUP BY e.emp_name, u.user_name, u.status`, [String(u)])
  const [sched] = await db.query(
    `SELECT employee_name, COUNT(*) days, SUM(work_minutes) mins
       FROM biz_schedule WHERE org_type = 1 AND org_id = ? AND del_flag = 0
        AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' AND duty_status = 1
      GROUP BY employee_name`, [String(u)])
  rows.push({
    dept: d ? d.dept_name : u,
    id: u,
    emp: emp.c,
    head: heads.map(h => `${h.emp_name}(${h.user_name || "无账号"}${h.us == 1 ? "" : ",停用"})`).join(" / ") || "—",
    headRoles: heads.map(h => h.roles).join(" | "),
    schedNurses: sched.length,
    schedShifts: sched.reduce((a, b) => a + Number(b.days), 0),
    avgDays: sched.length ? (sched.reduce((a, b) => a + Number(b.days), 0) / sched.length).toFixed(2) : "-",
    minDays: sched.length ? Math.min(...sched.map(s => Number(s.days))) : "-",
    maxDays: sched.length ? Math.max(...sched.map(s => Number(s.days))) : "-",
  })
}
console.table(rows)
await db.end()
