import fs from "fs"
import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")

const java = fs.readFileSync("E:/work_source/his_cslk/cssimlab/source/back_end/simlab-web/src/main/java/com/cs/simlab/web/OperationTheatreService.java", "utf8")
const tplRe = /new Template\("([^"]+)",\s*"([^"]+)",\s*(\d+),/g
const tpl = []
let m
while ((m = tplRe.exec(java)) !== null) tpl.push({ code: m[1], name: m[2], level: Number(m[3]) })
console.log("模板术式：" + tpl.length)

// teams: 术式名 → 科室
const yml = fs.readFileSync("E:/work_source/his_cslk/cssimlab/source/back_end/simlab-web/src/main/resources/application.yml", "utf8")
const teamsPart = yml.slice(yml.indexOf("    teams:"))
const opDept = new Map()
const blocks = teamsPart.split(/\n      - dept-id:/).slice(1)
for (const b of blocks) {
  const deptId = b.match(/^\s*(\d+)/)?.[1]
  const deptName = b.match(/dept-name:\s*([^\n]+)/)?.[1]?.trim()
  const ops = b.match(/ops:\s*([^\n]+)/)?.[1]?.trim().split(",").map(s => s.trim()).filter(Boolean) || []
  for (const op of ops) if (!opDept.has(op)) opDept.set(op, { deptId, deptName })
}
console.log("teams 术式映射：" + opDept.size)

const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [depts] = await db.query("SELECT id, dept_name FROM sys_department")
const deptNameById = new Map(depts.map(d => [String(d.id), d.dept_name]))
// 历史申请里出现过的编码（用于补模板之外的术式）
const [hist] = await db.query(`SELECT planned_operation_code code, MAX(operation_level) lv, SUBSTRING_INDEX(GROUP_CONCAT(planned_operation_name), ',', 1) nm FROM biz_operation_apply WHERE planned_operation_code<>'' GROUP BY planned_operation_code`)
const [ds] = await db.query("SELECT item_code code, item_name nm, operation_level lv, dept_id, dept_name FROM biz_day_surgery_item")
await db.end()

const rows = new Map()
for (const t of tpl) {
  const d = opDept.get(t.name)
  rows.set(t.code, { code: t.code, name: t.name, level: t.level, deptId: d?.deptId ?? null, deptName: d?.deptName ?? null, src: "仿真术式目录" })
}
for (const h of hist) {
  if (rows.has(h.code)) continue
  rows.set(h.code, { code: h.code, name: h.nm, level: Number(h.lv), deptId: null, deptName: null, src: "历史手术申请归集" })
}
for (const d of ds) {
  if (rows.has(d.code)) continue
  rows.set(d.code, { code: d.code, name: d.nm, level: Number(d.lv), deptId: d.dept_id, deptName: d.dept_name, src: "日间手术准入目录" })
}
const items = [...rows.values()].sort((a, b) => a.level - b.level || a.code.localeCompare(b.code))
console.log("合计：" + items.length + " 级别分布：" + JSON.stringify(items.reduce((o, i) => (o[i.level] = (o[i.level] || 0) + 1, o), {})))
fs.writeFileSync("_catalog_rows.json", JSON.stringify(items, null, 1))
for (const i of items.slice(0, 5)) console.log(JSON.stringify(i))
