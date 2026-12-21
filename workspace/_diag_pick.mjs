import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [rows] = await db.query(`
  SELECT a.admission_id, a.patient_id, a.patient_id, a.diagnosis, a.dept_id
  FROM biz_admission a
  WHERE a.admit_status = 1 AND a.dept_id = 19580013
    AND a.diagnosis LIKE '%疝%'
    AND NOT EXISTS (SELECT 1 FROM biz_operation_apply o WHERE o.admission_id = a.admission_id AND o.operation_status IN (0,1,2))
  LIMIT 5`)
console.log(JSON.stringify(rows, null, 1))

// 顺带看今日已排 + 待排
const [c] = await db.query(`SELECT operation_status s, COUNT(*) c FROM biz_operation_apply GROUP BY operation_status ORDER BY operation_status`)
console.log("全部状态分布：", c.map(r => "s" + r.s + "=" + r.c).join(" "))
await db.end()


