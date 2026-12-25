import fs from "fs"
const items = JSON.parse(fs.readFileSync("_catalog_rows.json", "utf8"))
const ddl = fs.readFileSync("E:/work_source/his_cslk/cslk/docs/01-初始化DDL/14A-手术分级管理目录.sql", "utf8")
const createSql = ddl.slice(ddl.indexOf("-- ----------------------------\n-- sys_operation_catalog"))
const esc = (s) => String(s).replace(/'/g, "''")
const limited = new Set(["00.6600"])
const lines = items.map((it, i) => {
  const id = 9400000000000000000n + BigInt(i + 1)
  const lv = it.level
  const filing = lv >= 3 ? 1 : 0
  const isLimited = limited.has(it.code) ? 1 : 0
  const remark = isLimited ? "国家限制类技术（心血管疾病介入诊疗），按四级管理并逐例备案" : it.src
  return `SELECT ${id}, '${esc(it.code)}', '${esc(it.name)}', ${lv}, ${it.deptId ? "'" + it.deptId + "'" : "NULL"}, ${it.deptName ? "'" + esc(it.deptName) + "'" : "NULL"}, ${it.deptScope ? "'" + it.deptScope + "'" : "NULL"}, ${isLimited}, ${filing}, 1, '2026Q4', 1, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1, 0, '${esc(remark)}'\nFROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_operation_catalog\` WHERE \`item_code\` = '${esc(it.code)}');`
})
const header = `-- =====================================================================
-- 656 手术分级管理目录（术式级）落库 + 逐项授权入口菜单
-- ---------------------------------------------------------------------
-- 背景：《医疗机构手术分级管理办法》（国卫医政发〔2022〕18 号）要求三、四级手术
--       「逐项授予术者手术权限」，而原系统只有 sys_employee_tech_auth.tech_level（级别上限），
--       item_scope（限定术式编码白名单）列虽在，全院 148 条授权一条都没填过 —— 等于按级别一刀切。
--       逐项授权要先有「可授的对象」：全院统一的手术分级管理目录。本脚本建这张目录表并铺底，
--       同时把「手术分级目录」入口挂到菜单（医务科可维护、病案质控只读）。
-- 目录底数：128 条术式（一级 22 / 二级 68 / 三级 26 / 四级 12），来源三处：
--       ① 在跑的三甲仿真术式表 57 条（编码·名称·级别与 ICD-9-CM-3 对齐）；
--       ② 历史手术申请里出现过的编码（补齐仿真没覆盖的专科术式）；
--       ③ 日间手术准入目录 biz_day_surgery_item（同一编码不重复建）。
-- 级别口径：同一编码历史申请出现过不同级别时取**高**（51.2300 曾有二级/三级两种开单，目录定为三级）。
-- 科室口径：dept_scope 存「可开展科室」，一个术式可在多科室开展（如腹腔镜下胆囊切除术
--       普通外科与肝胆外科都在做）；dept_id 只记主责科室用于统计。
-- 备案/公示：三、四级 filing_status=1（已报卫健备案）、全院 publish_status=1（已院内公示）。
-- 幂等：按 item_code 判存在再插，重复执行不撞 uk_opcat_code。
-- =====================================================================

${createSql}

-- ----------------------------
-- 1) 目录铺底（128 条）
-- ----------------------------
`
fs.writeFileSync("_656_part1.sql", header + lines.join("\n") + "\n\nCOMMIT;\n")
console.log("已生成 part1，行数 " + lines.length)
