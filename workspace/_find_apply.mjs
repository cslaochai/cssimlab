import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [r] = await db.query("SELECT a.id, a.apply_no, a.patient_name, a.apply_dept_id, a.apply_dept_name, a.planned_operation_name, a.operation_status, ad.admit_status FROM biz_operation_apply a LEFT JOIN biz_admission ad ON ad.admission_id = a.admission_id WHERE a.del_flag=0 AND a.operation_status=0 AND a.apply_dept_id=19580013 ORDER BY a.id DESC LIMIT 5")
for (const x of r) console.log(x.id, x.apply_no, x.patient_name, x.apply_dept_name, x.planned_operation_name, "st=" + x.operation_status, "admit=" + x.admit_status)
await db.end()
