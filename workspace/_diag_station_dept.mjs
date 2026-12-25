import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

const cols = await q(`SHOW COLUMNS FROM biz_opd_station`)
console.log("biz_opd_station 列:", cols.map((c) => `${c.Field}(${c.Type})`).join(", "))

console.log("\n=== 16 条工位：归属科室 / 类别 ===")
const rows = await q(`SELECT s.station_code, s.station_name, s.station_kind, s.required_staff_type, s.capacity,
    s.dept_id, d.dept_name, d.node_type
  FROM biz_opd_station s LEFT JOIN sys_department d ON d.id=s.dept_id WHERE s.del_flag=0 ORDER BY s.station_kind, s.station_code`)
for (const r of rows) console.log(`${r.station_code}\t${r.station_name}\tkind=${r.station_kind}\t应到=${r.required_staff_type}\tcap=${r.capacity}\t科室=${r.dept_name || "空"}(${r.dept_id || "-"})\tnode=${r.node_type || "-"}`)

console.log("\n=== 派岗表结构 ===")
const t = (await q(`SHOW TABLES LIKE '%station%'`)).map((x) => Object.values(x)[0])
console.log(t)
await db.end()
