import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- biz_schedule 列 ----")
const [c] = await db.query("SHOW COLUMNS FROM biz_schedule")
console.log(c.map(x => `${x.Field}:${x.Type}${x.Null === "NO" ? " NN" : ""}`).join("\n"))
const [[m]] = await db.query("SELECT IFNULL(MAX(id),0) m FROM biz_schedule")
console.log("max id =", m.m)

console.log("\n---- 手术间与台次 ----")
const [t] = await db.query("SELECT table_name FROM information_schema.tables WHERE table_schema='hn_biz_his' AND (table_name LIKE '%operation_room%' OR table_name LIKE '%surgery%') ORDER BY table_name")
console.log(t.map(x => x.table_name).join(", "))

try {
  const [[r1]] = await db.query("SELECT COUNT(*) n FROM biz_operation_room WHERE del_flag=0")
  console.log("手术间数:", r1.n)
} catch (e) { console.log("biz_operation_room:", e.message) }

try {
  const [r2] = await db.query(`SELECT surgery_date, COUNT(*) n FROM biz_surgery WHERE del_flag=0 AND surgery_date BETWEEN '2026-12-15' AND '2026-12-27' GROUP BY surgery_date ORDER BY surgery_date`)
  console.log("近两周每日手术台次:", JSON.stringify(r2))
} catch (e) { console.log("biz_surgery:", e.message) }

await db.end()
