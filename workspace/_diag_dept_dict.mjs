import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== node_type 分布 ===")
for (const r of await q(`SELECT node_type, COUNT(*) n FROM sys_department WHERE del_flag=0 GROUP BY node_type`)) console.log(`${JSON.stringify(r.node_type)}\t${r.n}`)

console.log("\n=== 字典表清单 ===")
const [tabs] = await q(`SHOW TABLES LIKE '%dict%'`)
console.log(tabs)

console.log("\n=== dept_type 字典项 ===")
try {
  const rows = await q(`SELECT dict_type, item_value, item_label FROM sys_dict_item WHERE dict_type LIKE '%dept%' OR dict_type LIKE '%科室%' LIMIT 60`)
  for (const r of rows) console.log(`${r.dict_type}\t${r.item_value}\t${r.item_label}`)
} catch (e) { console.log("err", e.message) }

console.log("\n=== 抽查：不同类型科室的 dept_type ===")
const rows = await q(`SELECT dept_name, dept_type, node_type, is_open FROM sys_department WHERE del_flag=0 AND dept_name IN ('手术部','麻醉医学中心','医学检验科','财务部','门诊治疗室','门诊西药房','院办','信息科','病理科','体检科','行政后勤部')`)
for (const r of rows) console.log(`${r.dept_name}\tdept_type=${r.dept_type}\tnode_type=${r.node_type}\tis_open=${r.is_open}`)
await db.end()
