import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [c] = await db.query("SHOW COLUMNS FROM sys_employee_post")
console.log("post cols:", c.map(x=>x.Field).join(","))
const [u] = await db.query("SHOW COLUMNS FROM sys_user")
console.log("user cols:", u.map(x=>x.Field).join(","))
await db.end()
