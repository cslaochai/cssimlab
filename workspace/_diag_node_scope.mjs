import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }
const NODE = { 0: "医疗机构", 1: "片区", 2: "临床科室", 3: "医技科室", 4: "药剂科室", 5: "行政后勤", 6: "医疗辅助", 7: "其他" }
const SCOPE = { 1: "门诊", 2: "医技", 3: "药房", 4: "住院", 5: "其他", 6: "急诊" }
const DEPTS = ["手术部","麻醉医学中心","放射科","超声医学科","医学检验科","输血科","核医学科","功能科","内镜中心","病理科","高压氧科","门诊西药房","门诊中药房","住院药房","静脉配液中心","财务部","门诊部","客户服务中心","体检科","特需体检中心","行政后勤部"]

console.log("科室\tnode_type\tdept_type\t在排班单元内?")
for (const d of DEPTS) {
  const rs = await q(`SELECT node_type, dept_type FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [d])
  const r = rs[0]
  if (!r) { console.log(`${d}\t-`); continue }
  const nt = String(r.node_type || "")
  const inBusiness = ["2", "3", "4", "6", "7"].includes(nt)
  const scope = String(r.dept_type || "").split(",").filter(Boolean).map((x) => SCOPE[x.trim()] || x).join("+") || "无"
  console.log(`${d}\t${nt}=${NODE[nt] || "空"}\t${scope}\t${inBusiness ? "是" : "★否"}`)
}
console.log("\n=== 全库 node_type=5 行政后勤 / 1 片区 的科室 ===")
for (const r of await q(`SELECT dept_name, node_type, dept_type FROM sys_department WHERE del_flag=0 AND node_type IN ('1','5') ORDER BY node_type, dept_name`)) console.log(`${r.dept_name}\tnode=${NODE[r.node_type]}\tscope=${r.dept_type || "无"}`)
await db.end()
