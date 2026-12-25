import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

const [tabs] = await db.query(`SHOW TABLES`)
const dictTabs = tabs.map((t) => Object.values(t)[0]).filter((t) => /dict/i.test(t))
console.log("字典相关表:", dictTabs)
for (const t of dictTabs) {
  try {
    const rows = await q(`SELECT * FROM ${t} WHERE dict_type IN ('his_dept_type','his_dept_node_type') ORDER BY dict_type, dict_value`)
    if (rows.length) { console.log(`\n=== ${t} ===`); for (const r of rows) console.log(`${r.dict_type}\t${r.dict_value}\t${r.dict_label}`) }
  } catch (e) { /* 表结构不同，忽略 */ }
}
await db.end()
