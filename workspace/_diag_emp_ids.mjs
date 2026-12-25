import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const r = (await db.query(`SELECT id, emp_code, emp_name FROM sys_employee WHERE emp_code IN ('E99500065','E610001') OR emp_name IN ('张清汐','张敏晴')`))[0]
console.log(r)
await db.end()
