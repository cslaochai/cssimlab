# 仿真实验室（SimLab）

给 HIS 造真实形状数据的仿真环境。单个 Spring Boot 进程里同时跑两套引擎：

- **设备仿真**：冷柜、输液泵、监护仪、透析机等 12 类设备，通过 MQTT 持续上报遥测与告警，扮演设备/厂商网关；
- **业务仿真**：用真实岗位账号调 HIS 接口，造建档、挂号、收费、退号、排班等门诊流水，以及门诊全链路就诊。

进程起来后两套引擎都在后台自己跑，浏览器打开 `http://localhost:18082` 是造数看板与实时指标。

```
[设备仿真] --MQTT--> [EMQX] --MQTT--> [HIS 消费端]
[业务仿真] --HTTP--> [HIS 后端 /api]
```

## 技术栈

| 项 | 取值 |
|---|---|
| Spring Boot | 3.2.5（与 HIS 后端 `cslk/source/back_end` 同版本线） |
| JDK | 21 |
| 构建 | Maven（父工程 `simlab-backend`，版本 1.1.0） |
| MQTT | Eclipse Paho |
| 口令加密 | BouncyCastle（登录走 SM2，后端拒收明文） |

## 模块

```
source/back_end/
├─ pom.xml                 父 POM：聚合四个模块
├─ simlab-common/          仿真内核：随机分布、门诊日内曲线、虚拟线程 HTTP、指标、YAML 场景 DSL
├─ simlab-biz/             HIS 业务仿真：登录切岗、门诊/收费/排班剧本与调度引擎
│  └─ src/main/resources/scenarios/   8 个剧本
├─ simlab-device/          设备仿真：设备模型、调度引擎、MQTT 收发、HIS 视角消费端
└─ simlab-web/             唯一可执行模块：启动类 + application.yml + 看板与接口
   └─ src/main/resources/static/index.html
```

Java 包名 `com.cs.simlab.{common,biz,device,web}`，启动类 `com.cs.simlab.SimLabApplication` 在根包下，四个模块都是它的子包。

## 构建与运行

前置：JDK 21、Maven；EMQX 可访问（默认 `192.168.88.132:1883`）；业务仿真需要 HIS 后端在线（默认 `http://localhost:8080/api`）。

```bash
cd source/back_end
mvn clean package
java -jar simlab-web/target/simlab-web-1.1.0.jar
```

业务仿真的登录口令直接配在 `application.yml` 的 `cs-sim.password`（本环境所有账号统一固定 `123456`，并已屏蔽 HIS 侧改密入口），启动即可自动登录；口令留空会因 SM2 加密空串失败，业务引擎按 60 秒间隔重试（设备侧不受影响）。

```bash
java -jar simlab-web/target/simlab-web-1.1.0.jar
```

只想看 HIS 视角的 MQTT 消息、不造数：`--cs-platform.role=consumer --server.port=0`。

## 设备仿真

### 设备类型

设备清单只认 HIS 台账：启动时调 `POST /iot/device/selectList` 拉取 `biz_iot_device` 启用档案，按真实编号/类型/名称/位置建运行时；绑定巡检每 10 秒双向对账——台账新增设备补上线，台账停用/删除的设备下线停报。**台账拉取失败时默认一台设备都不造**（HIS 里没有的设备，仿真也不给它出数）；只有脱离 HIS 单独排练设备层时才把 `cs-platform.fallback-devices` 打开走 yml 兜底规模。当前 dev 台账 61 台。

| deviceType | 设备 | 默认数量 | 周期 | 上报指标 | 主要告警 |
|---|---|---|---|---|---|
| `coldchain` | 医用冷藏柜 | 6 | 5s | 温度、湿度、柜门、供电 | `ALARM`（连续 2 点 >8℃）、`DOOR_OPEN` |
| `infusion` | 输液泵 | 10 | 1s | 速率、余量、电池、阻塞 | `OCCLUSION`、`NEAR_EMPTY`、`INFUSION_DONE`、`OFFLINE` |
| `asset` | 资产定位信标 | 12 | 15s | 区域、电量、RSSI | `OUT_OF_AREA`、`RETURNED`、`LOW_BATTERY` |
| `env` | 手术室/ICU 环境 | 4 | 10s | 温度、湿度、压差、层流风速、门 | `PRESSURE_LOW`、`PRESSURE_RECOVER` |
| `gas` | 医用气体终端 | 6 | 10s | O₂/负压/压缩空气压力、流量 | `PRESSURE_LOW` |
| `bed` | 智能床垫 | 8 | 5s | 在床/离床、心率、呼吸、体动 | `BED_EXIT_LONG`、`VITAL_ABNORMAL` |
| `monitor` | 床旁监护仪 | 6 | 5s | 心率、血氧、无创血压、呼吸、体温、心律判读；ECG(II)/呼吸/脉搏波走独立 `/wave` 高频通道 | `HYPERTENSION`、`HYPOTENSION`、`TACHYCARDIA`、`LOW_SPO2`、`APNEA`、`CARDIAC_ARREST`、`FEVER`、`AFIB`、`BRADYCARDIA`、`PVC`、`TACHYPNEA`、`VFIB` |
| `dialysis` | 透析机 | 4 | 5s | 血流量、透析液温度、电导、跨膜压、进度 | `TMP_HIGH`、`TREATMENT_DONE` |
| `cabinet` | 智能药柜 | 3 | 10s | 柜门、取药明细、柜温、库存 | `CABINET_OPEN`、`DRUG_PICKED`、`STOCK_LOW` |
| `uv` | 空气消毒机 | 4 | 30s | 运行状态、灯管小时、滤网、房间有人 | `CYCLE_ABORTED`、`LAMP_NEED_REPLACE`、`FILTER_LOW` |
| `robot` | 送药机器人 | 2 | 3s | 任务状态、位置节点、电量、载重 | `ELEVATOR_WAIT`、`TASK_COMPLETE`、`BATTERY_LOW` |
| `baby` | 婴儿防盗腕带 | 0（代码已实现） | 20s | 母亲配对、区域、RSSI、电量、防拆 | `OUT_OF_AREA`、`TAG_TAMPER`、`MATCH_LOST` |

输液泵可接收 `SET_RATE` / `STOP` / `RESUME` 指令并回执；机器人的位置是真实节点串（药房 → 住院部大厅 → 1 号电梯 → 12 楼走廊 → 护士站）。

### 供配电方式与换电/换机

设备不是都会"充电"：冷柜、监护仪、透析机、药柜、消毒机、床垫、气体终端、环境监测都是**插电款**；
资产信标、婴儿腕带是**换电池**；送药机器人是唯一**回桩充电**的设备。完整分类见
[`docs/设备供配电方式.md`](docs/设备供配电方式.md)。

台账上每台设备标了 `power_type`（`mains` / `mains_backup` / `battery` / `battery_dock`，411 号 SQL），
设备监控页有「供电」列；实时电量走遥测 `battery`，台账不存快照值。

**换电是主流程，换机是例外**：泵/信标/腕带电量低，系统出告警提醒人，人现场换电池，设备继续用、绑定不动；
只有患者出院/停用、设备报废/送修替换才解绑换设备。

- 提醒：设备报 `LOW_BATTERY` / `BATTERY_EMPTY`（detail 写明"请更换电池"）→ 告警中心待处理；有患者绑定的走护士站大屏，
  信标/机器人没有科室归属，只进设备科列表；
- 换电：`POST /api/sim/device/battery/replace?device=BEACON-01&operator=李金信` → `BATTERY_REPLACED`、电量复位；
- 演练造电：`POST /api/sim/device/battery/force?device=BEACON-01&pct=12`；电池款清单 `GET /api/sim/device/battery`。

HIS 侧的提醒已经做成"不只响一声"：桌面端顶栏订阅科室设备告警流，二级以上事件在右上角弹框，
内容包含设备编号、床号、事件与详情；**点弹框直接跳到设备监控页并自动打开该设备的趋势**（
`/iot-devices?deviceNo=PUMP-01&trend=1`，电量曲线就在趋势里）。提示音增益同时调高
（info 0.32→0.45、warning 0.40→0.65、critical 0.50→0.85），静音开关与"点击解锁声音"逻辑不变。
病区监护大屏自己保留告警音与 15/60 秒重响，顶栏在那页不重复发声，避免双音。

输液泵是"插电 + 后备电池"，所以仿真是这样跑的：

- 接着市电：电池常满，正常输液中**不会**掉电；
- 拔掉电源（转运/插座松脱/停电）：`POWER_LOST` 转后备电池，按 `cs-platform.infusion-battery-drain-per-hour`
  （默认 30%/h）放电；20% 报 `BATTERY_LOW`，0 报 `BATTERY_EMPTY` 并停机；
- 接回市电：`POWER_BACK`，电池回充、停机解除；
- 换下来的泵送设备科**插电待用**（`IDLE`），不是"送充电桩"。

设备侧跟着 HIS 的发放走，不是台账改个号就完事：

- 设备科发放一台泵 → 仿真器按返回的 `PUMP-xx` 现场起一台运行时，沿用旧泵的速率和余量继续输（`DevicePlatformEngine.adoptInfusion`）；
- 旧泵解绑/归还 → 下机进 `IDLE`、电量回充（`DevicePlatformEngine.swapOutInfusion`）；
- `BindWatcher` 每 10 秒对比一次 HIS 在用绑定，护士在页面上手工换绑也会触发同样动作，不用等剧本。

换机剧本一键跑，六步全部走真实接口：

```
POST /api/sim/device/swap/run?pump=PUMP-01&battery=15
拔电源(转后备电池) → 电量压到 15% → 病区护士申请 → 护士长审批 → 设备科发放(绑新泵) → 旧泵下机 / 新泵接管
```

只想演"插座被拔了"：`POST /api/sim/device/power?device=PUMP-01&mains=false`，接回去把 `mains` 改成 `true`。

前置（HIS 侧，`cslk/docs/03-增量SQL变更/408-设备换机仿真铺底（输液泵挂共享池·补备用泵）.sql`）：病区泵登记到「输液泵（共享池）EQ091」台账下，并补 PUMP-11/12 两台备用泵；不铺底时发放只能写台账编码、不产生 IoT 绑定。HIS 发放时若该患者同类型设备还在用，会自动解绑旧机（换机规则），所以一床只会挂一台泵。

### 主题与报文

| 主题 | QoS | retained | 方向 |
|---|---|---|---|
| `his/iot/{type}/{id}/telemetry` | 0 | 否 | 设备 → HIS |
| `his/iot/{type}/{id}/status` | 1 | 是 | 设备 → HIS（遗嘱同此） |
| `his/iot/{type}/{id}/event` | 1 | 否 | 设备 → HIS |
| `his/iot/{type}/{id}/cmd` | 1 | 否 | HIS → 设备 |
| `his/iot/{type}/{id}/cmd/ack` | 1 | 否 | 设备 → HIS |

clientId 前缀 `his-simlab`，避免与真机冲突。

```json
{"ts":"2026-11-24 19:45:29","seq":143,"deviceId":"FRIDGE-03","deviceType":"coldchain",
 "state":"RUNNING","metrics":{"temp":4.1,"humidity":51,"door":"OPEN","power":"NORMAL"}}
```

```json
{"ts":"2026-11-26 09:58:21","seq":1,"deviceId":"MON-02","deviceType":"monitor","state":"ALARM",
 "metrics":{"heartRate":0,"spo2":0,"sbp":0,"dbp":0,"respRate":0,"tempC":36.7},
 "alarm":{"code":"CARDIAC_ARREST","level":3}}
```

## 配置

### 设备侧 `cs-platform.*`

| 键 | 默认 | 说明 |
|---|---|---|
| `broker` | `tcp://192.168.88.132:1883` | EMQX 地址 |
| `topic-prefix` / `client-id-prefix` | `his/iot` / `his-simlab` | 主题与 clientId 前缀 |
| `role` | `producer` | `producer` 造数 / `consumer` 只订阅打印 |
| `seed` | `0` | 正数可复现同一场事故序列 |
| `coldchain-count` / `infusion-count` / `asset-count` | 6 / 10 / 12 | 设备规模 |
| `*-interval-ms` | 5000 / 1000 / 15000 | 采样周期 |
| `event-scale` | 1 | 高频事件强度倍数 |
| `fault-scale` | 60 | 罕见故障强度倍数（演示用） |
| `coldchain-door-per-hour` 等 | 见 yml | 事件强度按「每小时/每天几次」配置，与采样周期解耦 |
| `monitor-vital-abnormal-per-hour` / `bed-vital-abnormal-per-hour` | 0.6 / 0.5 | 体征异常发生频率 |
| `extra-devices.{type}.count` / `.interval-ms` | 见 yml | 扩展设备规模与周期 |

参数可用命令行覆盖：

```bash
--cs-platform.infusion-count=30 --cs-platform.seed=42 --cs-platform.extra-devices.bed.count=20
```

### 业务侧 `cs-sim.*`

| 键 | 说明 |
|---|---|
| `base-url` | HIS 地址，必须带 context-path（`http://localhost:8080/api`） |
| `username` / `password` | 造数账号，口令取环境变量 `HIS_SIM_PASSWORD` |
| `posts` | 要扮演的岗位；留空则自动读取该账号全部生效岗位 |
| `pools` | 变量池，剧本里的 `${patientId}` / `${scheduleId}` 等从测试库真实主键取，留空则该步骤跳过 |
| `scenario-dir` | 外部剧本目录，留空用 jar 内 `scenarios/*.yaml` |
| `accounts` | 门诊链路各岗位账号（收费员、分诊护士、医生、药剂师、检验/检查技师等） |
| `journey.*` | 门诊全链路：科室/医生/诊室、号源、费用、节奏、签名 PIN、备药水位 |
| `infusion.*` | 门诊输液室：到院间隔、输液时长/倍速、巡视间隔、皮试/反应比例、药品池、归口科室与护士 |
| `auto-start` / `auto-mode` / `auto-concurrency` / `auto-minutes` | 随进程自动起流量：`loop` 常驻造数 / `steady` 日内曲线 / `burst` 压测 |

## 业务仿真

### 与 HIS 的职责边界

判据：真实医院里由某个岗位人员在 HIS 页面点出来的动作，仿真就模拟这次点击；动作背后的业务规则（校验、落账、闭环、联动）写在 HIS，仿真不替代、不绕过。

| 落在 HIS（业务职责） | 落在 simlab（模拟人与调度） |
|---|---|
| 催办扫描、发站内信 | 按岗位登录切岗、拿本人 token |
| 办理校验、必填门槛、质控否决项判定 | 决定何时处理（节奏、间隔、单轮预算、失败冷却） |
| 病历/文书日志落账、签名锚点、病历正文入库 | 拉取待办，以本人身份调 HIS 既有办理接口 |
| 待办状态闭环、挂号/队列/记账/归档收尾联动 | 补仿真文案（模拟医生书写）、仿真留痕与看板展示 |
| 患者在院与否、医嘱/账单/文书状态（业务正本，回读只读接口） | 编排上下文：挂的哪张 admissionId/床位/人设/走到哪个阶段，落仿真留痕库 |
| 出院门禁（已结算/重复出院拦截/死亡一致性）、结算记账、床位释放、病案回写、价格收费标准 | 出院触发节奏（时长/阶段间隔/单轮预算/失败冷却）、仿真医嘱与文书文案、单价造数口径 |

纪律：仿真只调 HIS 既有 HTTP 接口，不直连 HIS 库、不改 HIS 表结构；需要"放宽校验"的动作只能走 HIS 既有入参（如 `forceSubmit` 对应前端「仍要结诊」确认），不在仿真侧另开口子。HIS 自身两条链路口径不一致的缺口（如某类单据办结后待办没闭环），补在 HIS 对应 service 收尾，不放到仿真里兜底。

### 剧本

`simlab-biz/src/main/resources/scenarios/` 下 8 个 YAML，`method/path/body/save/requires/allowCodes/check` 七个字段即可加场景，不改代码。

| 剧本 | 场景 | 权重 |
|---|---|---|
| `07-patient-create` | 患者建档（随机人设：姓名/性别/生日/身份证/手机号） | 30 |
| `08-patient-journey` | 建档 → 挂号（需排班池） | 45 |
| `01-auth-switch` | 切换岗位、重拉权限 | 8 |
| `02-opd-regist` | 老患者门诊挂号 | 25 |
| `03-charge-settle` | 待结算 → 出账 → 收款 → 回查 | 12 |
| `04-opd-cancel` | 退号 | 4 |
| `05-nurse-schedule` | 护理排班点格与整周提交 | 8 |
| `06-nurse-audit` | 排班审核备案 | 6 |

### 造人规则

`simlab-biz/persona/PersonaFactory` 每次运行造一个新患者，各字段按真实人口分布抽：

- 姓名：姓氏 240 个按全国人口占比加权（王李张刘陈在前，含欧阳复姓）；名字用字按出生年代分池——五六十岁是建国、秀英，八九十年代是伟、强、丽、娟，00 后才是子轩、梓涵；单字名比例按年代递减（40% / 28% / 15%），双字名由前缀字 + 后缀字组合，单一年代单性别的名字空间在千级。进程内最近 8000 个姓名做 LRU 去重，同一轮仿真里不会并排出现两个「张伟」；真重名由身份证号区分。
- 身份证：18 位按 GB 11643 算 mod 11-2 校验位，第 17 位男奇女偶；前 6 位取自 `RegionTable` 的区县码表，共 760 个区县——湖南全部市县、湖北全部市州、广东/浙江/江苏主要城市、其余各省会。
- 住址：与身份证前 6 位落在同一个区县；市区到「路 + 号 + 小区 + 栋单元室」，县城一半走「镇 + 村 + 组 + 号」。本地患者占比最高，跨省就医的也有，不集中在长沙。
- 其他：民族按湖南实际构成（汉族为主，土家/苗/侗/瑶等）、血型按 O 34%/A 28%/B 29%/AB 9%、职业按年龄给（儿童/学生/在职/退休）。

### 门诊全链路

一条动线走完一次完整就诊，每步用对应岗位的 token 调 HIS 真实接口：

```
建档(收费员) → 挂号 → 缴挂号费 → 签到 → 分诊 → 叫号接诊 → 病历+处方+申请 → 结诊
→ 缴诊疗费 → 审方 → 发药 → 检验（采样→接收→录结果→审核） / 检查（报到→开始→拍片→写报告→审核→发布）
```

默认按门诊节奏跑（相邻患者间隔 180~600 秒，08:00–17:00 接诊），要压容量再显式调 `concurrency`。当天号源不足时自动补排班、加号；签名证书与 PIN 在启动时统一处理（`CertSeeder`）。

药房补货分两层，别混：

- **链路备药**（`JourneyRunner.ensureDrugStock`）：只认这张处方要用的一味药，可用低于 `stock-min` 就入库一批，保证链路不被「开方库存不足」卡住；
- **水位巡检**（`PharmacyStockSweeper`，默认每 5 分钟）：把药房在架品种按品种扫一遍，可用量低于安全线（默认 20，可按品种覆盖）就从药库调拨——建单、确认发出、确认接收三步都走真实接口，两边库存与两行流水都是 HIS 自己的账，最后回读药房可用量核对。药库不够时给该品种药库已有批次加量（`stockInbound`）；药库压根没有这个品种的批次就记一笔「需走采购入库」，不替采购做主。一轮最多处置 5 个品种、同品种 30 分钟冷却，结果落留痕里的 `PHARMACY_STOCK` 实例，观察台直接看得到。
- **超时催办办理**（`DraftOverdueSweeper`，默认每 5 分钟）：HIS 定时任务只发催办站内信（`emr-draft-overdue` / `inpat-draft-overdue`），草稿还挂在书写人名下。巡检用池内医生本人 token 拉各自收件箱的待办消息：门诊病历回读草稿、把空着的主诉/现病史/过敏史等必填项补上仿真文案后调 `/medicalRecord/recordSubmitDirect` 结诊，住院文书调 `/patient/inpatient/record/submit` 提交。病历日志、签名锚点由 HIS 自己落账，仿真不碰库、不改 HIS 代码；每轮回读单据状态核对，已办结的不会重复提交。办理痕迹落 `DRAFT_OVERDUE` 留痕实例，观察台按类型回看。一轮最多办 5 份、同一份失败冷却 30 分钟；池子里没有对应医生会话的待办不拿别人顶，记一笔跳过。

  两个已知的 HIS 侧坑：`/pharmacy/stockUpsert`（建新批次）稳定 500，`/pharmacy/drugTransfer/confirmIn`（确认接收）也稳定 500，两边报的是 `NoClassDefFoundError: com/his/common/enums/StockStatusEnum`——运行中的 HIS 进程拿的还是旧的 `his-core-common`，jar 里已经有这个类，重启 HIS 就好。接收失败时药库已经扣了账、单据停在「待接收」，留痕里会写明，别当成凭空少了货。

HIS 侧的 `stock_status` 只在开方锁库/发药扣减时顺手刷（可用归零才变缺货），没有按品种的安全线概念，所以「掉到 5 片还没人管」这种状态在预警清单里根本不存在，这也是巡检要单独存在的原因。

### 门诊输液室（M10）

门诊输液不是「一条请求」，是一次持续在院的护理过程。这里按真实输液室的节奏常驻：

```
建档(收费员) → 挂号(前台导诊) → 缴挂号费 → 开治疗单(护士，静脉输液每组) → 入座(占实体座位)
→ [皮试 15 分钟观察窗] → 开始输注 → 每 15~30 分钟巡视 → 结束/不良反应/中途取消
→ 治疗打卡计费 → 缴治疗费 → 座位释放给下一位
```

- **到达节奏**：默认 7~14 分钟来一个（20 张座位、单次输 1~3 小时，稳态刚好坐满）；输液室没有空座就不再收人，不把患者堆在内存里。业务时段 08:00–21:00。
- **座位**：直接用 HIS 台账里的 20 张（成人区 12 / 儿童区 4 / 隔离区 4），成人先占成人区，儿童先占儿童区；隔离区只留给隔离患者。
- **时间**：`cs-sim.infusion.time-scale=1` 是真实时间；演示周转调到 10，1~3 小时压成 6~18 分钟。皮试观察窗是 HIS 服务端按真实时钟卡的，压不了——倍速 >2 时自动跳过皮试。
- **号源**：治疗单必须挂在开单护士所在科室（10014 是本科室数据范围），默认心血管内科。这个科天天满号，门诊链路的号源缓存里根本看不到它，所以输液室直接查排班主表并按科室加号 50 个，再取最近一段。
- **计费**：治疗费不是开单时收，而是「打卡即记账」——输完执行打卡后出账，再由收费员收款；中途取消/皮试阳性会把未执行的治疗次数一并取消。

启动/演示：

```bash
# 跑一位（1 分钟输完，带完整治疗单与收费），看每一步耗时与返回码
curl -X POST 'http://localhost:18082/api/sim/infusion/once?durationMinutes=1&treatment=true'
# 常驻：按配置节奏一直收人（minutes=0 表示不设结束时间）
curl -X POST 'http://localhost:18082/api/sim/infusion/start'
curl 'http://localhost:18082/api/sim/infusion/status'
curl -X POST 'http://localhost:18082/api/sim/infusion/stop'
```

### 边角用例

除正链外提供三组异常分支用例，每组可反复跑：

| 接口 | 覆盖 |
|---|---|
| `POST /api/sim/journey/edge` | 未缴费签到被拒、重复签到、零元结诊、未接诊结诊、重复发药、重复审方、挂号后退号、退号释放号源、库存压线补货（9 条） |
| `POST /api/sim/journey/edge/finance` | 同幂等号重放、换号二次收款、超额收款、账单作废、退费与重退、发票作废重开、自费单走医保被拒、医保正链、日结试算（10 条） |
| `POST /api/sim/journey/edge/money` | 混合支付、行级数量退费、院内余额不足、收款码生命周期、欠费看板、退费申请闸门（6 条） |
| `POST /api/sim/journey/edge/pharmacy` | 过期批次不参与发药、发药账面自洽、药库下拨一单两行、供应商退货只能退药库批次、盘点过账（5 条） |
| `POST /api/sim/journey/edge/medtech` | 未接收标本禁录结果、已审核报告禁改结果、报告禁重复审核、发布报告验签、检查未拍完禁出报告（6 条） |
| `POST /api/sim/death/cert/run` | 死亡证明开证→审核→签发→打印→死因上报→作废→重开（20 条闸门） |
| `POST /api/sim/death/run` | 住院死亡登记簿正链与闸门（18 条） |

医保链路需要先起 csmis（8090，context `/mss`）与 csmig（8091，context `/mig`）。

钱域两条口径，写用例时容易踩：

- **结诊即出账**：`recordSubmitDirect` 返回时账单已生成（记账行 2-已锁定），此时再 `settle` 会报
  「有记账行已被其他结算占用或已结算」。要拿诊间账单，直接按 `billType=2` 从 `listPage` 捞。
- **欠费管控权限码是 `charge:arrearsControl:*`**，库里只授了「医保结算员 10027 / 系统管理员」，
  收费员调 `/charge/inpatient/arrears/policy` 是 403。收费处看不到自己的欠费名单，这条分配值得确认。

药事与医技域跑出来的三条：

- **过期批次必须被 FEFO 排除**（已修 `BizDrugStockMapper.selectFefoBatchesForUpdate` /
  `selectBatchesByDrugForUpdate` 加 `expiry_date >= CURDATE()`）。修前实测过期批次被优先扣减：10 → 8，
  等于把过期药先发给患者。锁库查询同样排掉过期货，否则过期批次占着「已锁定」不可用也不该被开方锁。
- **检查报告不能重复审核**（已修 `MedicalTechServiceImpl.auditInspection`）。修前对已审核报告再点一次
  audit 会重新签名、重生成 PDF，把已交付报告的证据链改掉。现返回「检查报告已审核，不能重复审核」。
- **供应商退货无人可用**：`pharmacy:supplierReturn:*` 只授给「药库管理员 10047」，而该角色在
  `sys_employee_post` 里一个账号都没配，功能实际是死的。用例记 SKIP，属铺底数据缺口。

另外，药房库存被历史处方锁满是 dev 库常态（维生素C片 药房可用 0、锁 500+），门诊链路会卡在
「开方库存不足」。`EdgeScenarios.ensurePharmacyStock()` 在每个用例包开跑前自愈一次：
药房可用 < 10 就从药库调拨，药库也不足就补一笔采购入库。这是环境自愈，不是业务逻辑。

### 住院一日

住院边角用例只证明「闸门没坏」，不证明「在院期间会发生什么」。`InpatientDayScenarios` 补这一段：
一个患者建档入院，按护士真实班次把一天走完，最后结算出院、释放床位，可反复跑。

> 口径提醒：**D1 固定出院是演示口径，不是真实规则。** 真实出院要 HIS 出院评估已签且结论符合，
> 住院天数由科室 LOS 驱动；「1 天」只属于日间手术/日间化疗这类分支。
> 判定与门禁在 HIS、仿真只造数据的方案见 [`docs/住院仿真设计.md`](docs/住院仿真设计.md) §5.0。

```
POST /api/sim/journey/inpatient/day
```

业务时间轴（全部压在过去 30 小时，接口即时完成）：

| 业务时点 | 动作 |
|---|---|
| D0 09:10 | 建档 + 入院分床（`ipd:inpatient:edit` 只授护士/护士长，住院医生没有） |
| D0 09:30 / 09:40 | 医生开长期医嘱（护理/饮食/吸氧）+ 临时医嘱（血常规/CT/心电图/输液），各一次软签 |
| D0 09:50 | 护士批量校对（未校对不能执行，校对即签） |
| D0 10:00 | 入院护理评估五类：Braden / Morse / NRS / Caprini / 管路滑脱 |
| D0 10:20 起 | 三测 5 个时点（白班/小夜/大夜）+ 护理记录单 3 条 |
| D0 12:00 | 护士执行 7 条待执行医嘱 → 计费 |
| D1 08:00 | Braden 高危复评（11 分 → 13 分，风险变化可见） |
| D1 10:00 | 结算 → 出院 → 床位释放 |

实测（dev 库，连跑两次）：评估 6 张、文书 8 条、执行 7 条、日清单 527.00 元、床位 08 两次复用。
527 = 长期（40+12+25）+ 临时（25+350+30+45），账与医嘱明细能对上。
护理评估与护理文书不需要电子签名，医生/护士证书不可用时医嘱段记 SKIP，护理段照常造。

设计、时点口径与已知边界见 [`docs/住院一日仿真.md`](docs/住院一日仿真.md)。

### 住院在院状态机（跨轮次推进）

`InpatientDayScenarios` 是一次性把一天压过去的演示链路；真实住院是跨班次、跨天陆续推进的。`InpatientWardService` + `InpatientWardActor` 把在院过程做成状态机，由 `InpatientWardWatch` 定时巡检：

- **准入**：在途实例未超 `max-in-ward` 时按 `new-admit-per-round` 新收，建档占床后落一条 `INPATIENT` 留痕实例，`detailJson` 存 admissionId/床位/人设/阶段计数快照。
- **对账**：每轮按 admissionId 回读 `/patient/inpatient/listPage`（在院/已出院两个口径）。HIS 已出院就把实例对账收尾，不重复办出院；连续多轮查不到按失联兜底收尾；回读失败本轮跳过，不单次判死。
- **推进**：按实例当前阶段与 `min-stage-gap-minutes` 间隔，调对应岗位 token 执行下一个动作——开嘱 → 校对 → 入院评估 → 首班护理 → 执行计费 → 账单核对；满 `discharge-after-hours` 才结算出院，之前只补巡视三测/护理记录。阶段进度、快照回写实例，重启后按 admissionId 恢复在途状态。

> 口径提醒：`discharge-after-hours` 只是「什么时候去点出院」的节奏，不是出院门禁。能不能出院由 HIS 出院接口校验（未结算拦截、重复出院拦截、死亡一致性、床位释放、病案回写都在 HIS）；被 HIS 拒了记失败冷却，不在仿真侧强行放行。仿真医嘱的单价是造数简化，真实价表口径以 HIS 为准。

状态正本在 HIS：在不在院、医嘱/账单/文书状态都以回读为准，仿真库只存编排上下文，不记「在院名单」这种业务事实。启动恢复对短链路 30 分钟超时回收，住院是跨天长流程，单独给 72 小时阈值，避免重启后把仍在院的患者误判中断。

配置在 `cs-sim.inpatient-ward`（默认 `enabled: false`，确认门诊/岗位就绪再开）；手动触发一轮走 `POST /api/sim/journey/inpatient/ward/sweep`，观察台只读展示在院患者与阶段，不放开嘱/出院按钮。

## 接口

| 方法 | 路径 | 用途 |
|---|---|---|
| `GET` | `/api/sim/status` | 通用造数引擎状态与指标 |
| `POST` | `/api/sim/start` | 启动通用造数（`mode`、`tps`、`concurrency`、`minutes`） |
| `POST` | `/api/sim/stop` | 停止通用造数 |
| `POST` | `/api/sim/journey/once` | 跑一次门诊全链路，返回每一站结果 |
| `POST` | `/api/sim/journey/inpatient/day` | 跑一次住院一日：入院→医嘱→校对→护理评估/文书→执行计费→结算出院（`count=1~10`） |
| `POST` | `/api/sim/journey/inpatient/ward/sweep` | 住院状态机手动跑一轮：准入新收 + 在途患者对账推进（定时巡检之外的手动触发） |
| `POST` | `/api/sim/journey/start` / `stop` | 门诊链路常驻起停 |
| `GET` | `/api/sim/journey/status` | 门诊链路运行状态 |
| `POST` | `/api/sim/infusion/once` | 跑一位门诊输液患者（`skinTest`、`durationMinutes`、`treatment`） |
| `POST` | `/api/sim/infusion/start` / `stop` | 输液室常驻起停（stop 只停收人，在院患者继续走完） |
| `GET` | `/api/sim/infusion/status` | 输液室状态：配置、指标、HIS 座位占用、最近患者与失败步骤 |
| `GET` | `/api/sim/infusion/room` | 只看输液室实时占用（座位/皮试待判/候座/在输/已结束） |
| `POST` | `/api/sim/device/swap/run` | 换泵动线（`pump` 指定、`battery` 压电量）：拔电源→申请→审批→发放→旧泵下机 |
| `POST` | `/api/sim/device/power` | 拔掉/接回市电（`device`、`mains`），插电款设备演示转备用电池 |
| `GET` | `/api/sim/device/list` | 设备实时快照（`type` 过滤），含 `powerType` 与 `battery` |
| `GET` | `/api/sim/device/battery` | 电池款清单：供电方式、实时电量、是否靠换电恢复 |
| `POST` | `/api/sim/device/battery/force` | 把电池款电量压到指定值（`device`、`pct`），触发换电提醒 |
| `POST` | `/api/sim/device/battery/replace` | 现场换电（`device`、`operator`），电量复位、`BATTERY_REPLACED` |
| `POST` | `/api/sim/device/adopt` | 手工让一台泵上电出数（`device`/`bed`/`rate`/`remaining`） |
| `POST` | `/api/sim/device/bind/sync` | 立即按 HIS 在用绑定同步一次（等价 10 秒巡检） |

看板在 `/`，提供起停与指标查看。

## 文档

- [`docs/门诊全链路仿真规划.md`](docs/门诊全链路仿真规划.md)：就诊动线各站点的接口、字段与前置条件
- [`docs/住院一日仿真.md`](docs/住院一日仿真.md)：护理评估的触发时点、医嘱/执行/计费链路与实测数据
- [`docs/HIS全场景覆盖矩阵.md`](docs/HIS全场景覆盖矩阵.md)：按模块归并的 HIS 业务场景与自动化覆盖情况
- [`docs/设备供配电方式.md`](docs/设备供配电方式.md)：哪些设备是插电款、哪些是电池款，断电/低电时的真实行为

## 已知限制

- 只核 HTTP 出参（如 `payableAmount == paidAmount`），不做表级数据库断言。
- 每次运行都新建患者，不复用历史人设；造出的数据不会自动清理，靠基线 dump 还原。
- 通用剧本模板依赖 `cs-sim.pools` 里的真实主键，池空则对应剧本不产生流量（门诊全链路自成一套，不受此限）。
- 造的是「当天此刻」的数据，不回填历史、不跨账期。
- 设备侧只暴露 MQTT，进程内唯一的 HTTP 入口是看板与上述接口。
- 共享调配发放按 `device_no` 升序挑空闲设备，不按电量/健康度排序：换机时可能发到一台同样不新的泵。
  根因是设备台账没有遥测电量字段，要按电量挑机得让发放读 TDengine 最新值，属 HIS 侧改造。
- 被换下的旧泵不单独建归还单，只有解绑记录（`biz_iot_device_bind.unbind_reason`）；
  设备科的「回收/充电」在 HIS 里目前没有单据承载。
