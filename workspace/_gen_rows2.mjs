import fs from "fs"
import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")

const java = fs.readFileSync("E:/work_source/his_cslk/cssimlab/source/back_end/simlab-web/src/main/java/com/cs/simlab/web/OperationTheatreService.java", "utf8")
const tplRe = /new Template\("([^"]+)",\s*"([^"]+)",\s*(\d+),/g
const tpl = []; let m
while ((m = tplRe.exec(java)) !== null) tpl.push({ code: m[1], name: m[2], level: Number(m[3]) })

const yml = fs.readFileSync("E:/work_source/his_cslk/cssimlab/source/back_end/simlab-web/src/main/resources/application.yml", "utf8")
const teamsPart = yml.slice(yml.indexOf("    teams:"))
const opDepts = new Map()   // 术式名 -> [{id,name}]
const blocks = teamsPart.split(/\n      - dept-id:/).slice(1)
for (const b of blocks) {
  const deptId = b.match(/^\s*(\d+)/)?.[1]
  const deptName = b.match(/dept-name:\s*([^\n]+)/)?.[1]?.trim()
  const ops = b.match(/ops:\s*([^\n]+)/)?.[1]?.trim().split(",").map(s => s.trim()).filter(Boolean) || []
  for (const op of ops) {
    if (!opDepts.has(op)) opDepts.set(op, [])
    if (!opDepts.get(op).some(d => d.id === deptId)) opDepts.get(op).push({ id: deptId, name: deptName })
  }
}

const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [depts] = await db.query("SELECT id, dept_name FROM sys_department")
const deptNameById = new Map(depts.map(d => [String(d.id), d.dept_name]))
const [hist] = await db.query(`SELECT planned_operation_code code, MAX(operation_level) lv,
   SUBSTRING_INDEX(GROUP_CONCAT(planned_operation_name), ',', 1) nm,
   GROUP_CONCAT(DISTINCT apply_dept_id) depts
   FROM biz_operation_apply WHERE planned_operation_code<>'' GROUP BY planned_operation_code`)
const [ds] = await db.query("SELECT item_code code, item_name nm, operation_level lv, dept_id, dept_name FROM biz_day_surgery_item")
await db.end()

const rows = new Map()
for (const t of tpl) {
  const d = opDepts.get(t.name) || []
  rows.set(t.code, {
    code: t.code, name: t.name, level: t.level,
    deptId: d[0]?.id ?? null, deptName: d[0]?.name ?? null,
    deptScope: d.map(x => x.id).join(","), src: "仿真术式目录"
  })
}
for (const h of hist) {
  if (rows.has(h.code)) continue
  const ids = String(h.depts || "").split(",").filter(Boolean)
  rows.set(h.code, { code: h.code, name: h.nm, level: Number(h.lv), deptId: ids[0] ?? null,
    deptName: ids[0] ? (deptNameById.get(ids[0]) || null) : null, deptScope: ids.join(","), src: "历史手术申请归集" })
}
for (const d of ds) {
  if (rows.has(d.code)) continue
  rows.set(d.code, { code: d.code, name: d.nm, level: Number(d.lv), deptId: d.dept_id || null,
    deptName: d.dept_name || null, deptScope: d.dept_id ? String(d.dept_id) : "", src: "日间手术准入目录" })
}
const items = [...rows.values()].sort((a, b) => a.level - b.level || a.code.localeCompare(b.code))
console.log("合计 " + items.length + " 级别分布 " + JSON.stringify(items.reduce((o,i)=>(o[i.level]=(o[i.level]||0)+1,o),{})))
// 每科室最高档：按 科室 × level<=4 的可开展术式数（回填长度核算）
const perDept = new Map()
for (const i of items) {
  const ids = i.deptScope ? i.deptScope.split(",") : []
  for (const id of ids) {
    if (!perDept.has(id)) perDept.set(id, [])
    perDept.get(id).push(i.code)
  }
}
let maxLen = 0, maxDept = ""
for (const [id, codes] of perDept) {
  const len = codes.join(",").length
  if (len > maxLen) { maxLen = len; maxDept = deptNameById.get(id) + "(" + codes.length + "个)" }
}
console.log("单科室回填最长字符数：" + maxLen + " 科室：" + maxDept + "（item_scope 上限 500）")
fs.writeFileSync("_catalog_rows.json", JSON.stringify(items, null, 1))
