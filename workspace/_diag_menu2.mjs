import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [m] = await db.query("SELECT id, menu_name, path, component, permission FROM sys_menu WHERE id IN (9190000000000000001,9190000000000000002)")
console.log("菜单：", JSON.stringify(m))
const [rm] = await db.query("SELECT role_id, menu_id FROM sys_role_menu WHERE menu_id IN (9190000000000000001,9190000000000000002) ORDER BY role_id, menu_id")
console.log("角色授权：", JSON.stringify(rm))
await db.end()
