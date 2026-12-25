import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 菜单 2960 / 2939 附近 ===")
for (const r of await q(`SELECT id, parent_id, menu_name, path, permission, menu_type, is_visible, del_flag FROM sys_menu WHERE id IN ('2960','29394','29395','29396')`)) console.log(r)
console.log("\n=== 2939 全量（含已删）===")
for (const r of await q(`SELECT id, menu_name, permission, del_flag FROM sys_menu WHERE parent_id='2939'`)) console.log(r)
console.log("\n=== 是否有任何 opd:station 权限码记录（含删除）===")
console.log(await q(`SELECT id, menu_name, permission, del_flag FROM sys_menu WHERE permission LIKE 'opd:station%'`))
console.log("\n=== 角色 25(门诊办管理员) / 26(医务科) 现有菜单数 ===")
console.log(await q(`SELECT role_id, COUNT(*) n FROM sys_role_menu WHERE role_id IN (1,25,26) GROUP BY role_id`))
await db.end()
