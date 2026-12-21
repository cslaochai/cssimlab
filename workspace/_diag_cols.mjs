import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [c] = await db.query("SHOW COLUMNS FROM sys_user")
console.log("sys_user:", c.map(x => x.Field).join(", "))
const [c2] = await db.query("SHOW COLUMNS FROM sys_employee_post")
console.log("\nsys_employee_post:", c2.map(x => x.Field).join(", "))
const [c3] = await db.query("SHOW COLUMNS FROM sys_employee")
console.log("\nsys_employee:", c3.map(x => x.Field).join(", "))
await db.end()
