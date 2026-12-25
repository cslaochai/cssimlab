// 门诊慢特病备案演示数据生成器（外部仿真脚本，走 HIS 真实备案接口）。
//
// 口径：
//   1. 病种取 biz_yb_chronic_catalog 官方目录（排除 VFY* 自动化夹具）；
//   2. 患者优先取有对应 ICD 住院诊断、住院科室和主管医师的人；
//   3. 备案通过 POST /charge/ybChronic/regUpsert 提交，由 HIS 生成单号、校验有效期重叠和状态；
//   4. 已存在有效备案的患者+病种自动跳过，重复执行不会造重复单。
//
// 用法：
//   node tools/seed_chronic_reg.mjs --count 30
//   node tools/seed_chronic_reg.mjs --count 10 --expiring-rate 0.2 --long-rate 0.15
//   node tools/seed_chronic_reg.mjs --dry-run
//   node tools/seed_chronic_reg.mjs --base http://localhost:18200/api --token <JWT>
//
// 仅用于开发/演示库。数据库连接沿用 cssimlab/tools 既有开发库配置。

import crypto from 'node:crypto';
import mysql from 'file:///C:/Users/10431/.workbuddy/binaries/node/workspace/node_modules/mysql2/promise.js';

const args = process.argv.slice(2);
const arg = (key, fallback) => {
  const i = args.indexOf(`--${key}`);
  return i < 0 ? fallback : args[i + 1];
};
const has = (key) => args.includes(`--${key}`);

const BASE = arg('base', 'http://localhost:8080/api').replace(/\/$/, '');
const COUNT = Number(arg('count', 30));
const DRY_RUN = has('dry-run');
const EXPIRING_RATE = Number(arg('expiring-rate', 0.2));
const LONG_RATE = Number(arg('long-rate', 0.15));
const MARK = 'SIM_SEED:chronic-reg-seed';
const JWT_SECRET = 'his-system-jwt-secret-key-2026-very-long-secret-key-for-security';

const conn = await mysql.createConnection({
  host: '192.168.88.132',
  port: 3306,
  user: 'xz_feng',
  password: 'Feng123456!',
  database: 'hn_biz_his',
  supportBigNumbers: true,
  bigNumberStrings: true,
  dateStrings: true,
});
const q = async (sql, params = []) => (await conn.query(sql, params))[0];

// 默认用 admin；传 --username gujufen --role-code 10027 时以医保结算员本人身份提交，
// 备案经办人落「顾菊芬」而不是系统管理员。
async function jwtFor(username, roleCode) {
  const b64 = (obj) => Buffer.from(JSON.stringify(obj)).toString('base64url');
  const now = Math.floor(Date.now() / 1000);
  const header = b64({ alg: 'HS256', typ: 'JWT' });
  const [u] = await q('SELECT id FROM sys_user WHERE user_name = ? LIMIT 1', [username]);
  const payload = b64({
    userId: String(u?.id || '1'),
    username,
    currentRole: roleCode,
    sub: username,
    iat: now,
    exp: now + 3600,
  });
  const data = `${header}.${payload}`;
  const sign = crypto.createHmac('sha256', JWT_SECRET).update(data).digest('base64url');
  return `${data}.${sign}`;
}

const TOKEN = arg('token', process.env.HIS_TOKEN)
  || await jwtFor(arg('username', 'admin'), arg('role-code', '10012'));

function icdPredicate(column, rawCode) {
  const code = String(rawCode || '').trim().toUpperCase();
  if (!code) return { sql: '1=0', params: [] };

  if (code.includes('-')) {
    const [start, end] = code.split('-').map((x) => x.trim());
    const sm = start.match(/^([A-Z])(\d+)/);
    const em = end.match(/^([A-Z])(\d+)/);
    if (sm && em && sm[1] === em[1]) {
      const width = em[2].length;
      const nextNum = Number(em[2]) + 1;
      const upper = `${em[1]}${String(nextNum).padStart(width, '0')}`;
      return { sql: `${column} >= ? AND ${column} < ?`, params: [start, upper] };
    }
  }

  const prefix = code.includes('.') ? code.split('.')[0] : code;
  return { sql: `${column} LIKE ?`, params: [`${prefix}%`] };
}

function addDays(date, days) {
  const d = new Date(`${date}T00:00:00`);
  d.setDate(d.getDate() + days);
  return d.toISOString().slice(0, 10);
}

function addMonths(date, months) {
  const d = new Date(`${date}T00:00:00`);
  const day = d.getDate();
  d.setMonth(d.getMonth() + months);
  if (d.getDate() < day) d.setDate(0);
  return d.toISOString().slice(0, 10);
}

function daysAgo(n) {
  return addDays(new Date().toISOString().slice(0, 10), -n);
}

function pick(arr) {
  return arr[Math.floor(Math.random() * arr.length)];
}

async function loadCatalogs() {
  return q(`
    SELECT id, disease_code, disease_name, disease_type, icd_code, default_valid_months
    FROM biz_yb_chronic_catalog
    WHERE del_flag = 0 AND status = 1
      AND disease_code NOT LIKE 'VFY%'
      AND icd_code IS NOT NULL AND icd_code <> ''
    ORDER BY disease_type, disease_code
  `);
}

async function findCandidate(catalog) {
  const icd = icdPredicate('d.icd_code', catalog.icd_code);
  const rows = await q(`
    SELECT
      p.id AS patient_id,
      p.patient_no,
      p.patient_name,
      p.medical_insurance_no,
      MAX(d.icd_code) AS icd_code,
      MAX(d.icd_name) AS icd_name,
      a.dept_id,
      MAX(dep.dept_name) AS dept_name,
      e.id AS doctor_id,
      MAX(e.emp_name) AS doctor_name,
      MAX(COALESCE(a.discharge_time, a.admit_time)) AS last_visit_time
    FROM biz_inpatient_diagnosis d
    JOIN biz_admission a ON a.admission_id = d.admission_id
    JOIN biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
    LEFT JOIN sys_department dep ON dep.id = a.dept_id AND dep.del_flag = 0
    LEFT JOIN sys_employee e ON e.id = a.admit_doctor_id AND e.del_flag = 0
    WHERE d.del_flag = 0
      AND a.dept_id IS NOT NULL
      AND ${icd.sql}
      AND NOT EXISTS (
        SELECT 1 FROM biz_yb_chronic_reg r
        WHERE r.del_flag = 0
          AND r.patient_id = p.id
          AND r.disease_code = ?
          AND r.reg_status = 1
          AND (r.valid_end IS NULL OR r.valid_end >= CURDATE())
      )
    GROUP BY p.id, p.patient_no, p.patient_name, p.medical_insurance_no,
             a.dept_id, e.id
    ORDER BY (p.medical_insurance_no IS NOT NULL AND p.medical_insurance_no <> '') DESC,
             last_visit_time DESC
    LIMIT 30
  `, [...icd.params, catalog.disease_code]);

  if (rows.length) return pick(rows);

  // 住院诊断没匹配上时，用对应科室近期就诊患者兜底；诊断依据仍写明按该病种目录审核。
  const deptKeywords = {
    I: '心血管', E: '内分泌', J: '呼吸', M: '风湿', B: '感染', A: '感染',
    G: '神经', N: '肾内', C: '肿瘤', D: '血液', T: '移植',
  };
  const letter = catalog.icd_code.trim()[0]?.toUpperCase();
  const keyword = deptKeywords[letter];
  if (!keyword) return null;

  const fallback = await q(`
    SELECT p.id AS patient_id, p.patient_no, p.patient_name, p.medical_insurance_no,
           ? AS icd_code, ? AS icd_name, dep.id AS dept_id, dep.dept_name,
           e.id AS doctor_id, e.emp_name AS doctor_name, NOW() AS last_visit_time
    FROM biz_patient p
    JOIN biz_fee_record f ON f.patient_id = p.id AND f.del_flag = 0
    JOIN sys_department dep ON dep.id = f.dept_id AND dep.del_flag = 0 AND dep.dept_name LIKE ?
    LEFT JOIN sys_employee e ON e.emp_name = f.doctor_name AND e.del_flag = 0
    WHERE p.del_flag = 0
      AND NOT EXISTS (
        SELECT 1 FROM biz_yb_chronic_reg r
        WHERE r.del_flag = 0 AND r.patient_id = p.id AND r.disease_code = ?
          AND r.reg_status = 1 AND (r.valid_end IS NULL OR r.valid_end >= CURDATE())
      )
    GROUP BY p.id, dep.id, e.id
    ORDER BY MAX(f.create_time) DESC
    LIMIT 30
  `, [catalog.icd_code, catalog.disease_name, `%${keyword}%`, catalog.disease_code]);
  return fallback.length ? pick(fallback) : null;
}

function buildPayload(catalog, patient) {
  const months = Number(catalog.default_valid_months || 24);
  const longTerm = catalog.default_valid_months == null || Math.random() < LONG_RATE;
  const expiring = !longTerm && Math.random() < EXPIRING_RATE;

  let certifyDate;
  let registerDate;
  let validStart;
  let validEnd = null;

  if (expiring) {
    // 待续备样本：有效期快到期，备案日期在过去
    validEnd = addDays(new Date().toISOString().slice(0, 10), 10 + Math.floor(Math.random() * 21));
    validStart = addMonths(validEnd, -months);
    certifyDate = addDays(validStart, -Math.floor(Math.random() * 14));
    registerDate = validStart;
  } else {
    // 当天窗口受理：今天备案、今天生效，诊断日期在前几天
    certifyDate = daysAgo(Math.floor(Math.random() * 11));
    registerDate = new Date().toISOString().slice(0, 10);
    validStart = registerDate;
    if (!longTerm) validEnd = addMonths(validStart, months);
  }

  const diagnosisText = patient.icd_name
    ? `${patient.icd_name}（${patient.icd_code || catalog.icd_code}）`
    : `${catalog.disease_name}（目录编码 ${catalog.icd_code}）`;

  return {
    patientId: String(patient.patient_id),
    patientName: patient.patient_name,
    patientNo: patient.patient_no,
    medicalInsuranceNo: patient.medical_insurance_no || undefined,
    catalogId: String(catalog.id),
    certifyDeptId: patient.dept_id ? String(patient.dept_id) : undefined,
    certifyDeptName: patient.dept_name || undefined,
    certifyDoctorName: patient.doctor_name || undefined,
    certifyDate,
    certifyBasis: `${diagnosisText}诊断明确，结合住院/门诊病历及检查结果，符合${catalog.disease_name}门诊慢特病备案条件。`,
    registerDeptName: '医保科',
    registerDate,
    validStart,
    validEnd,
    remark: MARK,
  };
}

async function submit(payload) {
  const res = await fetch(`${BASE}/charge/ybChronic/regUpsert`, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${TOKEN}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(payload),
  });
  const text = await res.text();
  let body;
  try { body = JSON.parse(text); } catch { body = { raw: text.slice(0, 300) }; }
  return { http: res.status, ...body };
}

const catalogs = await loadCatalogs();
if (!catalogs.length) throw new Error('没有可用的官方慢特病病种目录');

// 高血压、糖尿病、冠心病、慢阻肺在真实门特备案中占比最高，加权抽取。
const weighted = [];
for (const c of catalogs) {
  const common = ['MZ001', 'MZ002', 'MZ003', 'MZ004'].includes(c.disease_code);
  for (let i = 0; i < (common ? 4 : 1); i++) weighted.push(c);
}

console.log(`目标 ${COUNT} 条；病种池 ${catalogs.length}；base=${BASE}；dryRun=${DRY_RUN}`);
let created = 0;
let skipped = 0;
let failed = 0;
const used = new Set();

for (let i = 0; i < COUNT; i++) {
  let catalog = null;
  let patient = null;

  for (let attempt = 0; attempt < 12 && !patient; attempt++) {
    catalog = pick(weighted);
    patient = await findCandidate(catalog);
    const key = `${patient?.patient_id}:${catalog.disease_code}`;
    if (patient && used.has(key)) patient = null;
    if (patient) used.add(`${patient.patient_id}:${catalog.disease_code}`);
  }

  if (!catalog || !patient) {
    skipped++;
    console.log(`[skip] 第 ${i + 1} 条未找到无有效备案的匹配患者`);
    continue;
  }

  const payload = buildPayload(catalog, patient);
  if (DRY_RUN) {
    console.log(`[dry-run] ${catalog.disease_code} ${patient.patient_name}`, payload);
    created++;
    continue;
  }

  const result = await submit(payload);
  if (result.http === 200 && result.code === 200) {
    created++;
    console.log(`[ok] ${result.data?.regNo || ''} ${catalog.disease_name} / ${patient.patient_name}`);
  } else {
    failed++;
    console.log(`[fail] ${catalog.disease_code} / ${patient.patient_name}: HTTP${result.http} code=${result.code} ${result.message || result.raw || ''}`);
  }
}

console.log(`完成：${DRY_RUN ? '计划' : '成功'} ${created}，跳过 ${skipped}，失败 ${failed}`);
await conn.end();
process.exit(failed > 0 ? 1 : 0);
