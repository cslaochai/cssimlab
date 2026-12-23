import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [r] = await db.query("SHOW COLUMNS FROM sys_menu")
console.log("sys_menu:", r.map(x => x.Field).join(","))
const [q] = await db.query("SHOW COLUMNS FROM sys_role_menu")
console.log("sys_role_menu:", q.map(x => x.Field).join(","))
await db.end()
