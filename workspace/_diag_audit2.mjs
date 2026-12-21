import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [n] = await db.query("SELECT COUNT(*) n, MAX(create_time) mx FROM sys_audit_log")
console.log(n)
const [r] = await db.query("SELECT user_name, module, operation, content, status, error_msg, create_time FROM sys_audit_log ORDER BY id DESC LIMIT 15")
for (const x of r) console.log(x.create_time, "|", x.user_name, "|", x.module, x.operation, "|", (x.content || "").slice(0, 100), "| status=" + x.status, x.error_msg || "")
await db.end()
