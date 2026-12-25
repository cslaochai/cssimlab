import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 带 工位/station 的菜单 ===")
for (const r of await q(`SELECT id, parent_id, menu_name, path, permission, menu_type, is_visible FROM sys_menu WHERE del_flag=0 AND (permission LIKE '%station%' OR menu_name LIKE '%工位%')`)) console.log(r)

console.log("\n=== 全部角色（找超管）===")
for (const r of await q(`SELECT id, role_code, role_name, data_scope, status FROM sys_role WHERE del_flag=0 ORDER BY id LIMIT 60`)) console.log(`${r.id}\t${r.role_code}\t${r.role_name}\tscope=${r.data_scope}\tstatus=${r.status}`)

console.log("\n=== 哪些角色挂了 opd:station:list ===")
for (const r of await q(`SELECT r.id, r.role_code, r.role_name FROM sys_role r JOIN sys_role_menu rm ON rm.role_id=r.id JOIN sys_menu m ON m.id=rm.menu_id WHERE m.permission LIKE 'opd:station:%' GROUP BY r.id, r.role_code, r.role_name`)) console.log(r)

console.log("\n=== 哪些角色挂了 shift:dict:list / staff:planRule:list ===")
for (const r of await q(`SELECT r.id, r.role_code, r.role_name, m.permission FROM sys_role r JOIN sys_role_menu rm ON rm.role_id=r.id JOIN sys_menu m ON m.id=rm.menu_id WHERE m.permission IN ('shift:dict:list','staff:planRule:list') ORDER BY m.permission`)) console.log(`${r.role_name}(${r.role_code})\t${r.permission}`)
await db.end()
