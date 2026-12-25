import { createRequire } from "module"
import fs from "fs"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
// 每个编码：取最高级别（从严），名称取众数中最新一条，科室取出现最多的申请科室
const [rows] = await db.query(`
  SELECT p.planned_operation_code code, MAX(p.operation_level) lv,
         SUBSTRING_INDEX(GROUP_CONCAT(p.planned_operation_name ORDER BY p.apply_time DESC), ',', 1) nm,
         SUBSTRING_INDEX(GROUP_CONCAT(p.apply_dept_id ORDER BY c DESC), ',', 1) deptId,
         COUNT(*) c
  FROM biz_operation_apply p
  JOIN (SELECT planned_operation_code k, COUNT(*) c FROM biz_operation_apply WHERE planned_operation_code<>'' GROUP BY planned_operation_code, apply_dept_id) t
  ON t.k = p.planned_operation_code
  WHERE p.planned_operation_code<>''
  GROUP BY p.planned_operation_code HAVING MAX(p.operation_level) IS NOT NULL`)
const seen = new Map()
for (const r of rows) {
  const cur = seen.get(r.code)
  if (!cur || Number(r.c) > Number(cur.c)) seen.set(r.code, r)
}
const deptIds = [...new Set([...seen.values()].map(r => r.deptId).filter(Boolean))]
let deptMap = new Map()
if (deptIds.length) {
  const [ds] = await db.query("SELECT id, dept_name FROM sys_department WHERE id IN (" + deptIds.join(",") + ")")
  deptMap = new Map(ds.map(d => [String(d.id), d.dept_name]))
}
const items = [...seen.values()].map(r => ({ code: r.code, name: r.nm, level: Number(r.lv), deptId: r.deptId, deptName: deptMap.get(String(r.deptId)) || null }))
items.sort((a,b) => a.level - b.level || a.code.localeCompare(b.code))
console.log("术式目录条数：" + items.length)
console.log("级别分布：" + JSON.stringify(items.reduce((m,i)=>{m[i.level]=(m[i.level]||0)+1;return m},{})))
console.log("样例：" + JSON.stringify(items.slice(0,3)))
fs.writeFileSync("_catalog_items.json", JSON.stringify(items, null, 1))
await db.end()
