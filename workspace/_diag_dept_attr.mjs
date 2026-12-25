import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== sys_department 列 ===")
const cols = await q(`SHOW COLUMNS FROM sys_department`)
for (const c of cols) console.log(`${c.Field}\t${c.Type}\t${c.Comment || ""}`)

console.log("\n=== dept_type 取值分布 ===")
try {
  const rows = await q(`SELECT dept_type, COUNT(*) n FROM sys_department WHERE del_flag=0 GROUP BY dept_type ORDER BY n DESC`)
  for (const r of rows) console.log(`${r.dept_type}\t${r.n}`)
} catch (e) { console.log("无 dept_type:", e.message) }

console.log("\n=== biz_shift.use_scope 分布（班次适用范围）===")
const sc = await q(`SELECT use_scope, COUNT(*) n, GROUP_CONCAT(shift_name SEPARATOR ' / ') names FROM biz_shift WHERE del_flag=0 GROUP BY use_scope`)
for (const r of sc) console.log(`use_scope=${r.use_scope}\t${r.n} 个\t${r.names.slice(0, 160)}`)

console.log("\n=== sys_role.staff_type 分布（岗位类别）===")
const st = await q(`SELECT staff_type, COUNT(*) n FROM sys_role WHERE del_flag=0 GROUP BY staff_type ORDER BY staff_type`)
for (const r of st) console.log(`staff_type=${r.staff_type}\t${r.n} 个角色`)

console.log("\n=== biz_schedule.org_type ===")
const ot = await q(`SELECT org_type, COUNT(*) n FROM biz_schedule WHERE del_flag=0 GROUP BY org_type`)
for (const r of ot) console.log(`org_type=${r.org_type}\t${r.n} 行`)
await db.end()
