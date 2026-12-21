import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [r] = await db.query("SELECT role_code, role_name, role_type, data_scope FROM sys_role WHERE role_code IN ('10041','10042','10055','10036','10037','10013')")
for (const x of r) console.log(x.role_code, x.role_name, "type=" + x.role_type, "data_scope=" + x.data_scope)
await db.end()
