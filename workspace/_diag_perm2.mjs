import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [menus] = await db.query("SELECT id, menu_name, permission FROM sys_menu WHERE del_flag=0 AND permission LIKE 'ipd:surgery%' ORDER BY permission")
console.log("手术相关权限项：")
for (const m of menus) console.log("  menu#" + m.id + " " + m.permission + "  (" + m.menu_name + ")")

console.log("\n持有 ipd:surgery:schedule 的角色：")
const [rm] = await db.query("SELECT r.role_code, r.role_name, r.data_scope FROM sys_role_menu rm JOIN sys_role r ON r.id = rm.role_id JOIN sys_menu m ON m.id = rm.menu_id WHERE m.permission = 'ipd:surgery:schedule' AND r.del_flag = 0")
for (const r of rm) console.log("  " + r.role_code + " " + r.role_name + " scope=" + r.data_scope)

console.log("\n持有 ipd:surgery:add 的角色：")
const [rm2] = await db.query("SELECT r.role_code, r.role_name FROM sys_role_menu rm JOIN sys_role r ON r.id = rm.role_id JOIN sys_menu m ON m.id = rm.menu_id WHERE m.permission = 'ipd:surgery:add' AND r.del_flag = 0")
for (const r of rm2) console.log("  " + r.role_code + " " + r.role_name)

await db.end()
