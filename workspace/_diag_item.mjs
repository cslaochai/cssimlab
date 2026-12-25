import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [t] = await db.query("SHOW TABLES LIKE '%item%'")
console.log("item 表：", t.map(r=>Object.values(r)[0]).join(", "))
const [t2] = await db.query("SHOW TABLES LIKE '%charge%'")
console.log("charge 表：", t2.map(r=>Object.values(r)[0]).join(", "))
const [m] = await db.query(`SELECT planned_operation_code code, MIN(planned_operation_name) nm, COUNT(*) n, MIN(operation_level) minL, MAX(operation_level) maxL,
  GROUP_CONCAT(DISTINCT operation_level ORDER BY operation_level) levels, COUNT(DISTINCT apply_dept_id) depts
  FROM biz_operation_apply WHERE planned_operation_code<>'' GROUP BY planned_operation_code HAVING COUNT(DISTINCT operation_level)>1`)
console.log("跨级码：", JSON.stringify(m,null,0))
await db.end()
