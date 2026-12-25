import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 新增菜单 ===")
for (const r of await q(`SELECT id, menu_name, permission, menu_type, is_visible FROM sys_menu WHERE id IN ('29394','29395','29396')`)) console.log(`${r.id}\t${r.menu_name}\t${r.permission}\ttype=${r.menu_type}\tvis=${r.is_visible}`)

console.log("\n=== 各角色在公共工位上的权限码 ===")
for (const r of await q(`SELECT r.role_code, r.role_name, GROUP_CONCAT(m.permission ORDER BY m.permission) perms
  FROM sys_role r JOIN sys_role_menu rm ON rm.role_id=r.id JOIN sys_menu m ON m.id=rm.menu_id
  WHERE m.permission LIKE 'opd:station%' GROUP BY r.id, r.role_code, r.role_name`)) console.log(`${r.role_name}(${r.role_code}): ${r.perms}`)

console.log("\n=== 系统管理员用户 ===")
for (const r of await q(`SELECT u.id, u.username, u.real_name, r.role_code, r.role_name FROM sys_user u
  JOIN sys_user_role ur ON ur.user_id=u.id JOIN sys_role r ON r.id=ur.role_id
  WHERE r.id=1 AND u.del_flag=0 LIMIT 5`)) console.log(`${r.username}\t${r.real_name}\t${r.role_name}`)
await db.end()
