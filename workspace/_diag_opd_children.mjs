import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }
console.log("=== 门诊部 19580096 的子节点 ===")
for (const r of await q(`SELECT id, dept_code, dept_name, node_type, dept_type, sort_order, is_open, status FROM sys_department WHERE parent_id='19580096'`)) console.log(r)
console.log("\n=== 是否已存在收费处/导诊台类节点 ===")
for (const r of await q(`SELECT id, dept_code, dept_name, node_type, dept_type, parent_id FROM sys_department WHERE dept_name LIKE '%收费%' OR dept_name LIKE '%挂号%' OR dept_name LIKE '%导诊%' OR dept_name LIKE '%服务台%'`)) console.log(r)
console.log("\n=== 门诊部 dept_code 前缀 ===")
console.log(await q(`SELECT id, dept_code, dept_name FROM sys_department WHERE dept_code LIKE '10001412%' ORDER BY dept_code`))
await db.end()
