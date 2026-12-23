import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

const [rows] = await db.query(`
  SELECT org_id, org_name, COUNT(DISTINCT employee_id) ppl, COUNT(*) n,
         MIN(schedule_date) d1, MAX(schedule_date) d2, create_by
  FROM biz_schedule WHERE del_flag=0 AND schedule_date BETWEEN '2026-12-21' AND '2027-01-03'
  GROUP BY org_id, org_name, create_by ORDER BY n DESC`)
console.log("本周+下周 排班分布（org, 人数, 行数, 起, 止, 写入人）：")
for (const x of rows) console.log(`${x.org_name}(${x.org_id})\t${x.ppl}人\t${x.n}行\t${x.d1}~${x.d2}\tby ${x.create_by}`)

const [or_] = await db.query(`SELECT COUNT(*) n FROM biz_schedule WHERE del_flag=0 AND schedule_date BETWEEN '2026-12-21' AND '2027-01-03' AND org_id='19580109'`)
console.log("\n手术部 本周+下周 行数:", or_[0].n)
await db.end()
