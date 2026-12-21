import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [rows] = await db.query(`
  SELECT a.admission_id, a.diagnosis, a.dept_id
  FROM biz_admission a
  WHERE a.admit_status = 1 AND a.dept_id IN (19580013,19580087,19580088)
    AND NOT EXISTS (SELECT 1 FROM biz_operation_apply o WHERE o.admission_id = a.admission_id AND o.operation_status IN (0,1,2))
  LIMIT 30`)
for (const r of rows) console.log(r.admission_id, r.dept_id, r.diagnosis)
await db.end()
