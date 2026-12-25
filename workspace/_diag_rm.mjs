import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [c] = await db.query("SHOW COLUMNS FROM sys_role_menu")
console.log("sys_role_menu 列：" + c.map(x=>x.Field).join(", "))
const [r] = await db.query("SELECT * FROM sys_role_menu WHERE menu_id=805 LIMIT 3")
for (const x of r) console.log(JSON.stringify(x))
await db.end()
