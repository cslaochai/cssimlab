import fs from "fs"
const items = JSON.parse(fs.readFileSync("_catalog_rows.json", "utf8"))
const ddl = fs.readFileSync("E:/work_source/his_cslk/cslk/docs/01-初始化DDL/14A-手术分级管理目录.sql", "utf8")
const createSql = ddl.slice(ddl.indexOf("-- ----------------------------\n-- sys_operation_catalog"))
const esc = (s) => String(s).replace(/'/g, "''")
const limited = new Set(["00.6600"])

const insertLines = items.map((it, i) => {
  const id = 9100000000000000000n + BigInt(i + 1)
  const lv = it.level
  const filing = lv >= 3 ? 1 : 0
  const isLimited = limited.has(it.code) ? 1 : 0
  const remark = isLimited ? "国家限制类技术（心血管疾病介入诊疗），按四级管理并逐例备案" : it.src
  return `INSERT INTO \`sys_operation_catalog\` (\`id\`, \`item_code\`, \`item_name\`, \`operation_level\`, \`dept_id\`, \`dept_name\`, \`dept_scope\`, \`is_limited_tech\`, \`filing_status\`, \`publish_status\`, \`adjust_round\`, \`status\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`, \`create_by_id\`, \`update_by_id\`, \`del_flag\`, \`remark\`)\n` +
    `SELECT ${id}, '${esc(it.code)}', '${esc(it.name)}', ${lv}, ` +
    `${it.deptId ? "'" + it.deptId + "'" : "NULL"}, ${it.deptName ? "'" + esc(it.deptName) + "'" : "NULL"}, ` +
    `${it.deptScope ? "'" + it.deptScope + "'" : "NULL"}, ${isLimited}, ${filing}, 1, '2026Q4', 1, ` +
    `'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1, 0, '${esc(remark)}'\n` +
    `FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_operation_catalog\` WHERE \`item_code\` = '${esc(it.code)}');`
})

const header = `-- =====================================================================
-- 656 手术分级管理目录（术式级）落库 + 逐项授权入口菜单 + 存量授权明细回填
-- ---------------------------------------------------------------------
-- 背景：《医疗机构手术分级管理办法》（国卫医政发〔2022〕18 号）要求三、四级手术
--       「逐项授予术者手术权限」。原系统只有 sys_employee_tech_auth.tech_level（级别上限），
--       item_scope（限定术式编码白名单）这列虽然在，全院 148 条生效授权一条都没填过，
--       等于按级别一刀切 —— 三级授权的人能做全院任何三级术式。
--       逐项授权要先有「可授的对象」：全院统一的手术分级管理目录。本脚本建目录、铺底、
--       挂菜单（医务科维护、病案质控只读），并把存量三、四级授权按科室目录回填明细。
-- 目录底数：128 条术式（一级 22 / 二级 68 / 三级 26 / 四级 12），来源三处：
--       ① 在跑的三甲仿真术式表 57 条（编码·名称·级别与 ICD-9-CM-3 对齐）；
--       ② 历史手术申请里出现过的编码（补齐仿真没覆盖的专科术式）；
--       ③ 日间手术准入目录 biz_day_surgery_item（同一编码不重复建）。
-- 级别口径：同一编码历史申请出现过不同级别时取**高**（51.2300 曾有二级/三级两种开单，目录定为三级）。
-- 科室口径：dept_scope 存「可开展科室」，一个术式可在多科室开展（腹腔镜下胆囊切除术普通外科与肝胆外科都在做）；
--       dept_id 只记主责科室用于统计。开单科室不在 dept_scope 内即视为「本科室未备案该术式」。
-- 备案/公示：三、四级 filing_status=1（已报卫健备案）、全院 publish_status=1（已院内公示）。
-- 幂等：目录按 item_code 判存在再插；菜单按 id 判存在；回填只动 item_scope 为空的记录。
-- =====================================================================

${createSql}

-- ----------------------------
-- 1) 目录铺底（128 条）
-- ----------------------------
`

const menuSql = `
-- ----------------------------
-- 2) 菜单与按钮码：手术分级目录（医务科编辑 / 病案质控只读）
--    挂在「组织与资源」下，与技术授权同一个入口层级
-- ----------------------------
INSERT INTO \`sys_menu\` (\`id\`, \`menu_name\`, \`parent_id\`, \`sort_order\`, \`menu_type\`, \`path\`, \`component\`, \`menu_key\`,
                         \`icon\`, \`permission\`, \`is_frame\`, \`is_cache\`, \`open_type\`, \`is_visible\`, \`status\`,
                         \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`, \`del_flag\`, \`remark\`,
                         \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000001, '手术分级目录', 800, 3, 2, '/system/operationCatalog',
       'system/operationCatalog/OperationCatalogView', 'org.operationCatalog', 'List',
       'org:operationCatalog:list', 0, 0, 1, 1, 1,
       'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 0,
       '术式级手术分级目录：级别·可开展科室·限制类技术·备案·公示；三、四级术式是逐项授权的授予对象',
       1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_menu\` WHERE \`id\` = 9190000000000000001);

INSERT INTO \`sys_menu\` (\`id\`, \`menu_name\`, \`parent_id\`, \`sort_order\`, \`menu_type\`, \`path\`, \`component\`, \`menu_key\`,
                         \`icon\`, \`permission\`, \`is_frame\`, \`is_cache\`, \`open_type\`, \`is_visible\`, \`status\`,
                         \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`, \`del_flag\`, \`remark\`,
                         \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000002, '手术分级目录-新增/修改/停用', 9190000000000000001, 1, 3, NULL, NULL,
       'org.operationCatalog.edit', NULL, 'org:operationCatalog:edit', 0, 0, 1, 1, 1,
       'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 0,
       '目录维护归口医务科：增删改术式级别、备案/公示状态；病案质控只读', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_menu\` WHERE \`id\` = 9190000000000000002);

-- 3) 角色授权：超级管理员(1) 与 医务科管理员(26) 可维护；病案质控员(15) 只读
INSERT INTO \`sys_role_menu\` (\`id\`, \`role_id\`, \`menu_id\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`,
                             \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000011, 1, 9190000000000000001, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_role_menu\` WHERE \`role_id\` = 1 AND \`menu_id\` = 9190000000000000001);

INSERT INTO \`sys_role_menu\` (\`id\`, \`role_id\`, \`menu_id\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`,
                             \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000012, 1, 9190000000000000002, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_role_menu\` WHERE \`role_id\` = 1 AND \`menu_id\` = 9190000000000000002);

INSERT INTO \`sys_role_menu\` (\`id\`, \`role_id\`, \`menu_id\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`,
                             \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000021, 26, 9190000000000000001, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_role_menu\` WHERE \`role_id\` = 26 AND \`menu_id\` = 9190000000000000001);

INSERT INTO \`sys_role_menu\` (\`id\`, \`role_id\`, \`menu_id\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`,
                             \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000022, 26, 9190000000000000002, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_role_menu\` WHERE \`role_id\` = 26 AND \`menu_id\` = 9190000000000000002);

INSERT INTO \`sys_role_menu\` (\`id\`, \`role_id\`, \`menu_id\`, \`create_by\`, \`create_time\`, \`update_by\`, \`update_time\`,
                             \`create_by_id\`, \`update_by_id\`)
SELECT 9190000000000000031, 15, 9190000000000000001, 'sql656', '2026-12-24 12:00:00', 'sql656', '2026-12-24 12:00:00', 1, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM \`sys_role_menu\` WHERE \`role_id\` = 15 AND \`menu_id\` = 9190000000000000001);

COMMIT;
`

const backfillSql = `
-- =====================================================================
-- 4) 存量三、四级手术授权回填术式明细（一次性；也可改用
--    POST /system/techAuth/backfillItemScope 由医务科在界面上跑，两种口径一致）
-- ---------------------------------------------------------------------
-- 回填口径：该医师本科室「可开展且级别不超过其授权上限」的术式全集。
--   为什么不是按历史实做回填：全院 40 位三级/四级术者里 27 位一条手术记录都没有（授权是新铺的），
--   按历史回填会留空 → 这批人三、四级台全部被闸门拦死，等于把系统一次打死。
--   按科室目录回填是「科室已备案术式 = 该科室可授范围」的基线，之后由医务科按人加减（页面可多选）。
-- 只动：auth_category=1（手术） + auth_status=2（已授权） + tech_level>=3 + item_scope 为空。
-- 麻醉/介入不按术式授权（麻醉按级别、介入按目录另管），不在本脚本范围。
-- =====================================================================
UPDATE \`sys_employee_tech_auth\` a
JOIN (
  SELECT a2.\`id\` AS auth_id,
         GROUP_CONCAT(c.\`item_code\` ORDER BY c.\`operation_level\`, c.\`item_code\`) AS codes,
         COUNT(*) AS cnt
    FROM \`sys_employee_tech_auth\` a2
    JOIN \`sys_operation_catalog\` c
      ON c.\`status\` = 1
     AND c.\`operation_level\` <= a2.\`tech_level\`
     AND (c.\`dept_scope\` IS NULL OR c.\`dept_scope\` = '' OR FIND_IN_SET(a2.\`dept_id\`, c.\`dept_scope\`) > 0)
   WHERE a2.\`auth_category\` = 1
     AND a2.\`auth_status\` = 2
     AND a2.\`tech_level\` >= 3
     AND (a2.\`item_scope\` IS NULL OR a2.\`item_scope\` = '')
   GROUP BY a2.\`id\`
) t ON t.auth_id = a.\`id\`
SET a.\`item_scope\` = LEFT(t.codes, 500),
    a.\`remark\` = CONCAT(IFNULL(a.\`remark\`, ''), '｜2026Q4 按科室目录回填术式明细（共 ', t.cnt, ' 项，sql656）'),
    a.\`update_by\` = 'sql656',
    a.\`update_time\` = '2026-12-24 12:00:00';

COMMIT;

-- =====================================================================
-- 回查（期望：128 条目录；三、四级授权 item_scope 全部非空）
-- =====================================================================
-- SELECT operation_level, COUNT(*) c FROM sys_operation_catalog GROUP BY operation_level;
-- SELECT a.employee_name, a.tech_level, a.dept_name, LENGTH(a.item_scope) len, a.item_scope
--   FROM sys_employee_tech_auth a
--  WHERE a.auth_category = 1 AND a.auth_status = 2 AND a.tech_level >= 3 ORDER BY a.tech_level DESC;
-- SELECT COUNT(*) 仍未登记明细的 FROM sys_employee_tech_auth
--  WHERE auth_category = 1 AND auth_status = 2 AND tech_level >= 3 AND (item_scope IS NULL OR item_scope = '');
`

fs.writeFileSync("E:/work_source/his_cslk/cslk/docs/03-增量SQL变更/656-手术分级管理目录与逐项授权.sql",
  header + insertLines.join("\n") + "\n\nCOMMIT;\n" + menuSql + backfillSql)
console.log("已写入 656，目录行 " + items.length)

