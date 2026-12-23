import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- 护士长(role 10) 中与护理排班相关的菜单/按钮 ----")
const [m] = await db.query(
  `SELECT m.menu_name, m.menu_type, m.permission, m.path
     FROM sys_role_menu rm JOIN sys_menu m ON m.id = rm.menu_id
    WHERE rm.role_id = 10 AND (m.permission LIKE '%schedule%' OR m.menu_name LIKE '%排班%' OR m.path LIKE '%schedule%')
    ORDER BY m.permission`)
console.log(JSON.stringify(m, null, 1))

console.log("---- 护理排班相关按钮权限在全院的定义 ----")
const [def] = await db.query(
  `SELECT menu_name, menu_type, permission FROM sys_menu
    WHERE (permission LIKE 'nursing:schedule%' OR permission LIKE 'nursing%schedule%') AND del_flag = 0
    ORDER BY permission`)
console.log(JSON.stringify(def, null, 1))

console.log("---- 哪些角色挂了 nursing:schedule 按钮 ----")
const [who] = await db.query(
  `SELECT r.role_code, r.role_name, GROUP_CONCAT(m.permission ORDER BY m.permission) perms
     FROM sys_role_menu rm JOIN sys_menu m ON m.id = rm.menu_id JOIN sys_role r ON r.id = rm.role_id
    WHERE m.permission LIKE 'nursing:schedule%'
    GROUP BY r.role_code, r.role_name`)
console.log(JSON.stringify(who, null, 1))

console.log("---- 排班单元 19580114/19580115 是谁写的 ----")
const [s] = await db.query(
  `SELECT org_id, create_by, update_by, COUNT(*) c, MIN(create_time) f, MAX(create_time) l
     FROM biz_schedule WHERE org_type = 1 AND org_id IN ('19580114','19580115') AND schedule_date >= '2026-12-14' AND del_flag = 0
    GROUP BY org_id, create_by, update_by`)
console.log(JSON.stringify(s, null, 1))

console.log("---- 护士长账号 ----")
const [u] = await db.query(`SELECT u.user_name, u.real_name, u.status, u.last_login_time, u.login_count FROM sys_user u WHERE u.user_name IN ('shiqiyun','luruo','shenxiuying','chenmengyu')`)
console.log(JSON.stringify(u, null, 1))

console.log("---- 沈秀莹岗位 ----")
const [sp] = await db.query(
  `SELECT e.emp_code, e.emp_name, r.role_code, r.role_name, p.dept_id, p.effective_date, p.expire_date
     FROM sys_user u JOIN sys_employee e ON e.id = u.emp_id
     JOIN sys_employee_post p ON p.employee_id = e.id JOIN sys_role r ON r.id = p.role_id
    WHERE u.user_name = 'shenxiuying'`)
console.log(JSON.stringify(sp, null, 1))

await db.end()
