import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [d] = await db.query(`SELECT operation_date, COUNT(*) n, COUNT(DISTINCT surgeon_id) surgeons
  FROM biz_inpatient_operation WHERE del_flag=0 AND operation_date BETWEEN '2026-12-14' AND '2026-12-27'
  GROUP BY operation_date ORDER BY operation_date`)
console.log("每日手术台次:")
for (const x of d) console.log(`${String(x.operation_date).slice(0, 15)}  台次=${x.n}  术者=${x.surgeons}`)

const [[all]] = await db.query(`SELECT COUNT(*) n FROM biz_inpatient_operation WHERE del_flag=0`)
console.log("累计台次:", all.n)
await db.end()
