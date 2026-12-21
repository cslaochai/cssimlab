import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [c] = await db.query("SHOW COLUMNS FROM sys_audit_log")
console.log(c.map(x => x.Field).join(", "))
const [r] = await db.query("SELECT * FROM sys_audit_log WHERE create_time >= '2026-12-21 16:05:00' ORDER BY id DESC LIMIT 30")
for (const x of r) console.log(x.create_time, "|", x.operator_name || x.oper_name || x.user_name, "|", x.oper_type, "|", (x.content || "").slice(0, 120), "| ok=" + x.success)
await db.end()
