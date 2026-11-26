# 仿真实验室（SimLab）

一套「假系统」，用来给 HIS 喂真实形状的数据。**只有一个进程**：起来之后设备按各自周期上报 MQTT、
门诊按日内曲线调 HIS 接口，都在后台自己跑，不需要逐个启动。

| 这个进程里跑什么 | 模块 | 扮演谁 | 造什么 |
|---|---|---|---|
| 设备仿真 | `simlab-device` | 厂商设备接入网关 | 冷柜/输液泵/监护仪等 12 类设备的 MQTT 遥测与告警 |
| 业务仿真 | `simlab-biz` | 门诊窗口/医生站/收费台/护士长 | 建档（随机造人）、挂号、收费、退号、护理排班的真实业务流水 |

启动类在 `simlab-web`（唯一可执行 jar，端口 18082，带造数看板）。后端模块（`source/back_end`）：

```
simlab-common   仿真内核：随机分布、门诊日内曲线、虚拟线程 HTTP、指标、YAML 场景 DSL
simlab-biz      HIS 业务仿真：SM2 登录、切岗、门诊/收费/排班剧本、调度引擎
simlab-device   设备仿真业务：设备模型、调度引擎、MQTT 收发、HIS 视角消费端
simlab-web      唯一启动壳：SimLabApplication + 统一 application.yml + 看板/启停接口
```

Java 包名 `com.cs.simlab.{common,biz,device,web}`；Maven 父工程 `simlab-backend`。
启动类必须放在 `com.cs.simlab` 根包（与 HIS 的 `com.his.HisApplication` 同一套规则），
这样四个模块都是它的子包，`@SpringBootApplication` 走默认扫描即可，不需要 `scanBasePackages`。
配置键沿用 `cs-platform.*` / `cs-sim.*`。

## 一、设备仿真（simlab-web 进程内的 simlab-device）

设备侧没有页面：进程起来后设备就一直在线，按各自周期持续往 MQTT 上报，
长期运行会随机出现超温、阻塞、断电、离位等事件。它不是 HIS 的一部分，扮演“设备 / 厂商网关”。

```
[设备仿真：厂商网关]  --MQTT-->  [EMQX 192.168.88.132:1883]  --MQTT-->  [HIS 消费端]
  常驻在线、持续上报                  只转发                          订阅、校验、落库、展示、下发
```

### 与 HIS 后端对齐

| 项 | 取值 | 说明 |
|---|---|---|
| Spring Boot | **3.2.5** | 与 `cslk/source/back_end/pom.xml` 的 parent 版本一致 |
| Java | **21** | 同上 |
| 构建工具 | **IDEA 自带的 Maven 3.9.9** | `D:\devtools\tool_idea\install\plugins\maven\lib\maven3`，不另装 |
| 依赖仓库 | 本地 `~/.m2` 已有 Boot 3.2.5 与 Paho 1.2.5 | 可 `-o` 离线构建 |

工程保持 Spring Boot Web 形态（Tomcat 随服务启动），但设备侧**不暴露任何接口**：数据只走 MQTT；
进程里唯一的 HTTP 入口是造数看板（`/api/sim/*`），归业务仿真用。

### 厂商的真实做法（行业里这套东西长什么样）

国内智慧病房/物联网厂商（昂科、来邦、全视通、尚信诚等）的链路基本一致，分四层：

1. **感知层**：床旁终端。输液是夹在滴壶上的提示器（红外数滴 / 称重），冷柜是温湿度标签，资产是定位信标。
   共同点：电池供电、低功耗、自己算不出业务结论，只上报原始量。
2. **网络层**：病区基站/网关先扫到终端再回传，协议是 BLE / LoRa / ZigBee 或厂商私有。
3. **平台层**：物联网接入平台，统一收数、标准化、存时序、分发——MQTT/消息队列在这层。
4. **应用层**：护士站大屏、PDA、HIS 对接，业务判断和闭环处置都在这里。

这几条直接决定数据像不像真的：

- **持续超限才报警**：开门十几秒温度必然抬头，瞬时报警会把人训练成“见告警不处理”。
- **算法纠偏**：不同药包材重量不同，按重量直接算余量会误报，厂商要补偿。
- **报警要能收口**：告警必须有人处理并留痕。
- **设备分可控/不可控**：泵能调速，冷柜标签只能看。

### 目录

```
cssimlab/
├─ README.md
└─ source/
   └─ back_end/                                   目录结构与 HIS 的 cslk/source/back_end 一致
      ├─ pom.xml                                 父 POM：Spring Boot 3.2.5 / Java 21，聚合四个模块
      ├─ simlab-common/                            仿真内核（不碰业务）
      ├─ simlab-biz/                               HIS 业务仿真（剧本 + 调度）
      │  └─ src/main/resources/scenarios/          6 条剧本 yaml
      ├─ simlab-device/                            设备仿真业务（17 个类）
      │  └─ src/main/java/com/cs/simlab/device/
      │     ├─ config/DevicePlatformProperties.java   配置类（值在 simlab-web 的 yml）
      │     ├─ device/                          12 类设备模型（各自持一个 MQTT 连接）
      │     ├─ engine/DevicePlatformEngine.java  设备池：创建、错峰调度
      │     └─ consumer/                        HIS 视角消费端 + 报文校验
      └─ simlab-web/                              唯一启动壳
         ├─ pom.xml
         └─ src/main/
            ├─ java/com/cs/simlab/
            │  ├─ SimLabApplication.java         启动类：只有 @SpringBootApplication，注解不带包名
            │  └─ web/
            │     ├─ SimLabConfig.java           登记两个配置类 + 装配业务引擎（剧本来自 scenarios/*.yaml）
            │     ├─ BizAutoStarter.java          开机自动起业务流量（失败 60s 重试）
            │     └─ SimController.java           看板背后的 起/停/看 三个接口
            └─ resources/
               ├─ application.yml                设备与业务的配置合在一份
               └─ static/index.html              造数看板
```

## 二、构建与运行

```powershell
cd E:\work_source\his_cslk\cssimlab\source\back_end

# 构建：用 IDEA 自带 Maven，离线也能过
$mvn = 'D:\devtools\tool_idea\install\plugins\maven\lib\maven3\bin\mvn.cmd'
& $mvn -o -DskipTests clean package

# 启动（常驻，Ctrl+C 才退出）：设备遥测 + 门诊流量 + 看板，全在这一个命令里
$env:HIS_SIM_PASSWORD = '123456'   # HIS 登录口令，后端拒收明文，启动时 SM2 加密
D:\tool_jdks\jdk_21\bin\java.exe -jar simlab-web\target\simlab-web-1.1.0.jar
```

起来就是三种东西同时在动：65 台设备持续上报，业务按日内曲线调接口，浏览器 `http://localhost:18082` 看实时指标。
业务流量的自动档可以用 yml 关掉（`cs-sim.auto-start=false`），退回页面手动点启动。

只想看 HIS 视角的 MQTT（不造数）：`--cs-platform.role=consumer --server.port=0`。

## 三、随机怎么生成

分五层，对应真实系统里不同的不确定性：

1. **开局参数**：每台冷柜设定点 3.5~6℃，每台泵初始速率 30/45/60/80 ml/h、余量 60~500ml，
   初始上报时刻在周期内随机错开——不会所有设备同一秒刷屏。
2. **连续物理量（热噪声）**：温度用一阶惯性逼近目标值 `temp += 0.12*(target-temp) + σ·N(0,1)`，
   泵流量带 ±2% 高斯波动。这是"读数抖动"，不是事件。
3. **离散事件（泊松过程）**：配置里写的是"每小时/每天发生几次"，代码按采样周期换算成概率
   `p = 1 - e^(-λ·dt)`。所以把采样周期从 5 秒改成 1 秒，**告警频率不变**，只变数据密度。
4. **每设备独立随机流**：`new Random(seed + 31*hash(deviceId))`。种子固定时，同一台设备的
   行为序列可复现，便于复盘"昨天那条告警是怎么来的"；种子 0 则每次启动都不同。
5. **临床异常态（患者指标异常）**：ICU 患者会出现一段病情波动——血压升到 165~195/98~115、
   血氧掉到 82~89%、心率 128~152、体温 38.5~39.6、呼吸暂停到 0，极端情况直接心脏停搏：
   心率 / 血压 / 血氧 / 呼吸全部为 0（设备确实测不到通电活动与灌注）。异常持续几分钟后指标
   靠惯性回落，回到正常区间才撤警（回差）。
   **只改数值，不改报文**：字段齐全、时间戳正常、JSON 结构完整——现场真实到医院里不会出现
   "空值 / N/A / -999 / 缺字段"这种报文，网关层有协议校验和补发，造这种数据没有意义。
   0 值同样是合法读数，照常发 MQTT，HIS 侧按危急值规则处理，不能当坏报文丢掉。
   `[异常数据]` 这类日志已经去掉，异常一律走业务事件（`CARDIAC_ARREST`、`HYPERTENSION`、`VITAL_ABNORMAL` 等）。

事件默认强度是真实节奏，另外给了两个加速旋钮：

- `cs-platform.event-scale`：高频事件（开门、位置跳转、阻塞）倍数，默认 1
- `cs-platform.fault-scale`：罕见故障（压缩机故障、断电）倍数，默认 60（真实是几天一次，演示要几分钟一次）

## 四、设备模型

**冷柜（默认 6 台，5s 一次）**

- 开门 12 次/小时，开门期间目标温度 +2.5℃，持续 20~70 秒
- 压缩机故障 0.5 次/天，故障期间目标温度 +9℃，持续 1~4 分钟
- 连续 2 个采样点超 8℃ 才置 ALARM，回落到 7.5℃ 以下才恢复

**输液泵（默认 10 台，1s 一次）**

- 余量按真实速率折算，流量 ±2% 波动
- 阻塞 1.5 次/小时，阻塞 20~90 秒，报 OCCLUSION，解除报 OCCLUSION_CLEARED
- 断电 1 次/天，断电 6~20 秒（遗嘱报 OFFLINE）→ 自动重连
- 余量 ≤20ml 报 NEAR_EMPTY，耗尽报 INFUSION_DONE，20~60 秒后"护士换瓶"继续输
- 可接收 `SET_RATE` / `STOP` / `RESUME`，回执带 requestId

**定位信标（默认 12 台，15s 一次）**

- 位置 3 次/小时在 7 个区域间跳转，离开授权区域报 OUT_OF_AREA，回来报 RETURNED
- 电量缓慢下降，低于 15% 报 LOW_BATTERY

**扩展设备（按 `cs-platform.extra-devices` 配置，加场景只改 yml）**

| 类型 | 默认 | 周期 | 造什么 | 触发什么 |
|---|---|---|---|---|
| `env` 环境 | 4 | 10s | 温度 22.5℃、湿度 50%、正压差（手术室 15Pa / ICU 3Pa）、层流风速、门 | 开门压差掉到 35%；低于 8Pa 报 `PRESSURE_LOW`，恢复报 `PRESSURE_RECOVER` |
| `gas` 医用气体 | 6 | 10s | O2 450kPa、负压 -55kPa、压缩空气 460kPa、流量 | 减压阀故障（2 次/天）掉压，报 `PRESSURE_LOW` |
| `bed` 智能床垫 | 8 | 5s | 在床/离床、心率 72、呼吸 16、体动、翻身次数 | 离床 >2 分钟报 `BED_EXIT_LONG`；心率/呼吸越界报 `VITAL_ABNORMAL`。每床每小时 0.5 次体征波动（心率 122~148、呼吸 26~34），持续 2~6 分钟后回落 |
| `monitor` 床旁监护仪 | 6 | 5s | 心率 72、血氧 97、血压 120/76、呼吸 16、体温 36.7 | 每台每小时 0.6 次病理状态：`HYPERTENSION` 血压 165~195/98~115、`HYPOTENSION` 72~88/42~56、`TACHYCARDIA` 心率 128~152、`LOW_SPO2` 血氧 82~89、`APNEA` 呼吸 0、`CARDIAC_ARREST` 心率/血压/血氧/呼吸全部 0、`FEVER` 体温 38.5~39.6；持续几分钟，指标回落进正常区间才撤警（停搏恢复发 `ROSC`） |
| `dialysis` 透析机 | 4 | 5s | 血流量 260ml/min、透析液 37℃、电导 14.0mS/cm、跨膜压、治疗进度 | 跨膜压 >250mmHg 报 `TMP_HIGH`；疗程结束报 `TREATMENT_DONE` |
| `cabinet` 智能药柜 | 3 | 10s | 柜门、取药明细（药名+数量）、柜内温度、库存水位 | `CABINET_OPEN` + `DRUG_PICKED`（带 `data` 明细）；库存 <20% 报 `STOCK_LOW` |
| `baby` 婴儿腕带 | 4 | 20s | 与母亲腕带配对、所在区域、RSSI、电量、防拆 | 越界报 `OUT_OF_AREA`；拆带报 `TAG_TAMPER` + `MATCH_LOST` |
| `uv` 空气消毒机 | 4 | 30s | 运行/待机、累计灯管小时（寿命 8000h）、滤网剩余、房间有人 | 房间有人强制中断报 `CYCLE_ABORTED`；灯管 90% 寿命报 `LAMP_NEED_REPLACE`；滤网 <20% 报 `FILTER_LOW` |
| `robot` 送药机器人 | 2 | 3s | 任务状态机、位置节点、电量、载重、里程 | 等电梯 `ELEVATOR_WAIT`、完成 `TASK_COMPLETE`、电量 <20 自动返航充电 `BATTERY_LOW` |

机器人的路线是真实节点串：`药房 → 住院部大厅 → 1号电梯 → 12楼走廊 → 护士站`，不是抽象的 0~100 坐标。

实测：**65 台设备常驻**（冷柜 6 / 输液泵 10 / 信标 12 / 环境 4 / 气体 6 / 床垫 8 / 监护仪 6 / 透析 4 / 药柜 3 / 消毒机 4 / 机器人 2），
整体约 **18 条/秒**。婴儿腕带（`BabyTag`）已实现，yml 里 count 写 0 未启用。

## 五、主题与报文

| 主题 | QoS | retained | 方向 |
|---|---|---|---|
| `his/iot/{type}/{id}/telemetry` | 0 | 否 | 设备→HIS |
| `his/iot/{type}/{id}/status` | 1 | 是 | 设备→HIS（遗嘱也走这里） |
| `his/iot/{type}/{id}/event` | 1 | 否 | 设备→HIS |
| `his/iot/{type}/{id}/cmd` | 1 | 否 | HIS→设备 |
| `his/iot/{type}/{id}/cmd/ack` | 1 | 否 | 设备→HIS |

`type`：`coldchain` / `infusion` / `asset` / `env` / `gas` / `bed` / `monitor` / `dialysis` / `cabinet` / `baby` / `uv` / `robot`。
MQTT clientId 前缀 `his-simlab`（避免和真机冲突）。

```json
{"ts":"2026-11-24 19:45:29","seq":143,"deviceId":"FRIDGE-03","deviceType":"coldchain",
 "state":"RUNNING","metrics":{"temp":4.1,"humidity":51,"door":"OPEN","power":"NORMAL"}}
```

```json
{"ts":"...","seq":512,"deviceId":"PUMP-08","deviceType":"infusion","state":"BLOCKED",
 "metrics":{"rate":0,"remainingMl":182.4,"battery":88,"occluded":true},
 "alarm":{"code":"OCCLUSION","level":2}}
```

临床异常的报文长这样——**结构完整、字段齐全、时间戳正常**，只是读数落在病理区间：

```json
{"ts":"2026-11-26 09:31:05","seq":88,"deviceId":"MON-03","deviceType":"monitor","state":"ALARM",
 "metrics":{"heartRate":94,"spo2":96,"sbp":178,"dbp":106,"respRate":20,"tempC":36.8},
 "alarm":{"code":"HYPERTENSION","level":2}}
```

此类报文的处理方式与正常报文完全一样：照常入库，由业务规则判定 `HYPERTENSION` 是否处置，
不存在"报文不可用"这一说。

**心脏停搏**：读数真的归零，报文结构一点没坏——这是急性事件里"设备确实测不到"，不是坏数据：

```json
{"ts":"2026-11-26 09:58:21","seq":1,"deviceId":"MON-02","deviceType":"monitor","state":"ALARM",
 "metrics":{"heartRate":0,"spo2":0,"sbp":0,"dbp":0,"respRate":0,"tempC":36.7},
 "alarm":{"code":"CARDIAC_ARREST","level":3}}
```

网关校验的量程从 0 起（心率 0~260、血氧 0~100、收缩压 0~300），所以这类 0 值能通过。
波形的护栏是"最小/最大"边界，不是"0 即异常"——把 0 当坏报文拦掉，等于把心电停搏这个最需要报警的事件丢掉。

## 六、配置（simlab-web 的 application.yml）

| 键 | 默认 | 说明 |
|---|---|---|
| `cs-platform.broker` | `tcp://192.168.88.132:1883` | broker 地址 |
| `cs-platform.role` | `producer` | `producer` 造数 / `consumer` 只订阅 |
| `cs-platform.seed` | 0 | 固定后可复现同一场事故序列 |
| `cs-platform.*-count` | 6 / 10 / 12 | 设备规模 |
| `cs-platform.*-interval-ms` | 5000 / 1000 / 15000 | 采样周期 |
| `cs-platform.event-scale` | 1 | 高频事件倍数 |
| `cs-platform.fault-scale` | 60 | 罕见故障倍数 |
| `cs-platform.monitor-vital-abnormal-per-hour` | 0.6 | 每台监护仪每小时进入病理状态的次数 |
| `cs-platform.bed-vital-abnormal-per-hour` | 0.5 | 每床每小时体征波动的次数 |
| `cs-platform.coldchain-door-per-hour` | 12 | 开门强度 |
| `cs-platform.coldchain-compressor-fault-per-day` | 0.5 | 压缩机故障强度 |
| `cs-platform.infusion-occlusion-per-hour` | 1.5 | 阻塞强度 |
| `cs-platform.infusion-power-loss-per-day` | 1.0 | 断电强度 |
| `cs-platform.asset-move-per-hour` | 3 | 位置跳转强度 |
| `cs-platform.extra-devices.{type}.count` | 见 yml | 扩展设备数量，0 = 关掉该类 |
| `cs-platform.extra-devices.{type}.interval-ms` | 3000~30000 | 扩展设备采样周期 |

命令行动态覆盖：`--cs-platform.infusion-count=30 --cs-platform.seed=42 --cs-platform.asset-move-per-hour=10`；
扩展设备用 `--cs-platform.extra-devices.bed.count=20`。

## 七、业务仿真器（simlab-biz，跑在同一个进程里）

### 定位

不是测试平台，是一台**常驻的「假门诊」**：按门诊真实节奏调 HIS 接口，让界面里始终有活数据
（候诊的、在诊的、待缴费的），需要时切到压测档打一轮吞吐。

不并进 HIS 的两条原因：造数器一旦被打进 `his-web` 的 fat jar，等于把「随时造一万个患者」的能力部署到生产；
登录与切岗都是写接口，跑在生产库上就是事故。

### 门诊全链路（journey，跨岗位一条动线）

剧本是单点请求，一个剧本只演一个人做完一件事。门诊全链路演的是一整次就诊：从一个没来过医院的人
建档开始，挂号、缴费、签到、分诊、叫号、接诊、写病历开处方、结诊、缴诊疗费、药房发药，
到检验/检查出报告。每一步都是 HIS 的真实接口、真实事务，不同步骤用不同岗位的 token。

```
建档(收费员) → 挂号(导诊/分诊台) → 缴挂号费(收费员) → 签到(分诊台) → 分诊(护士)
→ 叫号接诊(该号主医生) → 病历+处方+申请(医生) → 结诊 → 缴诊疗费(收费员)
→ 审方(医生签名) → 发药(药剂师)
→ 检验：采样 → 接收 → 录结果(签名) → 审核报告(签名)（检验技师）
→ 检查：报到 → 开始 → 拍片完成(检查技师) → 写报告(签名) → 审核 → 发布（放射诊断医师）
```

顺序是硬的，不是随便排的：签到接口自己会先查挂号单账单，没付钱直接拒；结诊一次写入病历、处方、
检验/检查申请并在结诊时自动出账，之后再调「结算」接口只会报「没有待结算费用」。这些规则来自
HIS 的实现，仿真器只是顺着走。

**按门诊节奏，不按压测节奏。** 真实门诊一天几十个号，上午密、午后疏。默认档位是一位患者走完，
隔 3~10 分钟才来下一位；只在 08:00-17:00 接诊，其余时间静默。要压容量才把并发调大
（`/api/sim/journey/start?concurrency=N`），那是另一种用法，不是日常造数。

```yaml
cs-sim.journey:
  pace-min-seconds: 180     # 相邻两位患者的间隔下限
  pace-max-seconds: 600     # 间隔上限（上午 ×0.7，午间 ×1.6）
  business-start: "08:00"
  business-end: "17:00"
```

挂号的号段也不是随机的：优先取和当前钟点最接近的号段，符合「患者到院挂最近一班」；
约满就换下一个号段重试，当天号源被打光时按 HIS 的**加号**接口补能并留痕（单次上限 50）。

**药房备药**：开方会校验药房库存，库存低于安全线时先走药房入库补一批
（现实里是药库调拨到药房，这里落药房入库），免得跑到一半「库存不足」把结诊卡住。

**签名证书与 PIN 是硬门槛，不是可选项**：审方、发药、结诊记账、检验报告、放射报告都要「本人签名」。
HIS 只认 CA 签发过的证书，并且拒绝用系统初始口令 `123456` 签名，所以仿真器启动时做三件事
（`CertSeeder`）：没有证书的先 `keygen` 并 `caSubmit`；再调 `changePin` 把 PIN 换成统一值；
同时把姓名/工号填进报告与审方入参。CA 侧「审批 → 签发」是治理动作，仿真器不代点，
仍需在 CA 管理端处理（测试环境可用脚本批量批准/签发）。

**签名 PIN 统一是 246813**，改起来就三步：

1. 改 `application.yml` 里的 `cs-sim.journey.sign-pin`（或启动参数 `--cs-sim.journey.sign-pin=新PIN`）；
2. 把旧的 PIN 填到 `cs-sim.journey.previous-sign-pin`（当前是空，因为已经全员 246813）。
   HIS 只认「本人当前 PIN」，不填上一版就没法自动轮换；
3. 重启仿真器。启动时会依次对 4 位门诊医生、检验技师、检查技师、放射诊断医师、放射审核医师
   调 `changePin`，日志里逐条打印「已将 XXX 的签名 PIN 设为 …」。

自己临时在 HIS 上验签，用任意一个已换 PIN 的岗位登录后手签即可；要单改某个人，
直接调 `POST /emr/signCert/changePin {oldPin,newPin}`（登录态取本人证书）。

### 边角用例：主流程之外的坑

主链路能跑通只说明正常路径没坏，异常分支才是日常踩坑的地方。`POST /api/sim/journey/edge`
一次跑九条用例，每条自己造患者、自己挂号，失败不阻断后面的用例：

| 用例 | 断言 |
|---|---|
| 未缴费签到被拒 | 挂号费没交，签到必须被费用闸拦下 |
| 重复签到 | 同一次挂号不能签到第二次 |
| 零元结诊 | 不开处方、不开检验检查也能结诊，且不误报「缴费失败」 |
| 未接诊就结诊 | 没叫号不能直接提交病历 |
| 重复发药 | 同一处方第二次发药被拒 |
| 重复审方 | 已发药的处方不能再审 |
| 挂号后退号 | 未缴费挂号可退 |
| 退号释放号源 | 退掉的号段能再挂给下一位患者 |
| 库存压线补货 | 药房可用库存压到 0 后，备药环节自动补货并跑完整条链路 |

号源被这些用例吃掉后会自动补能（`addSource`），补能不走标准链路那条 20 秒节流，
否则一轮用例里连跑三趟必然撞「该时段号源已约满」——那是号池见底，不是被测行为失败。

### 钱与医保边角：`POST /api/sim/journey/edge/finance`

十条用例，专打「会重复收钱/重复扣个账/账实不符」的地方：

| 用例 | 断言 |
|---|---|
| 同幂等号重放 | 同一 requestId 再提交，钱不能重复收（当前 HIS 会明确拒「该账单已支付」，见下） |
| 换幂等号二次收款 | 已付清账单换号再收也被拒 |
| 超额收款 | 收款额超过应缴被拒 |
| 未收款账单作废 | 未支付单可作废，记账行解锁 |
| 已收款账单作废 | 已支付单不能直接作废 |
| 全额退费后可再退 | 先退药（`returnDrug`）再退费，退完不能重复退 |
| 发票开具/重复开票/作废重开 | 收款自动出票 → 重复开票被拦 → 作废 → 重开成功 |
| 自费账单调医保 | 自费单走 2206 预结算必须被拒 |
| 医保正链 | 参保患者挂号即 2301 自动结算：`settlement_mode=2`、个账已扣、差额补缴后 `bill_status=3`、再调正式结算被拒 |
| 日结试算 | 只能结已过去的就诊日，`dryRun=true` |

实测出来的两个 HIS 真 bug（已修）：

- **个账流水号按天撞号**：`InsuranceRealTimeSettleServiceImpl` 原用 `"PT"+seq`，而序列键
  `PT:yyyyMMdd` 每天重置，今天 PT1 明天还是 PT1，撞 `biz_payment_txn.uk_txn_no`，医保结算 500。
  改成 `PT+yyyyMMdd+6 位`。
- **收款幂等锁成功不放、且吞真实异常**：`PaymentServiceImpl.pay` 成功路径不 release 幂等锁；
  catch 里把任何异常改写成「请勿重复提交」并双重 release，真实失败原因全被吃掉。改成成功/失败都
  release 一次并保留原异常。

已知设计缺口：`biz_payment_txn` 没有 `request_id` 列，同 requestId 重放只能拒、无法回放首笔结果。
要做真幂等得加列或落 Redis 成功标记。

医保链路要真跑通，前置是把 csmis（8090）与 csmig（8091）拉起来：

```powershell
java -jar <csmis>\mis-web\target\mis-backend.jar     # 8090，context /mss
java -jar <csmig>\mig-web\target\mig-backend.jar     # 8091，context /mig
# HIS 侧 his.insurance.channel.mode=remote 时走 csmig → csmis（国密双段）
```

参保测试患者：**张伟 / PA2026102700002 / 医保号 430100001 / 城镇职工医保**，其身份证
`430102199001011234` 对应医保档案「张三」。同一患者同一排班只能挂一次，重复跑用例时会回到他
那张已有账单继续校验（不去造重复挂号）。

### 死亡证明四态：`POST /api/sim/death/cert/run`

开证 → 审核 → 签发 → 打印 → 死因上报 → 作废 → 重开，20 条用例，可反复跑。
闸门覆盖「未审核不能签发」「未签发不能打印/上报」「死亡时间必须与死亡离院同一时点」「签发前死因链Ⅰ部分与每行 ICD 必填」
「根本死因必须等于链尾」「一住院一张有效证明」「已开具不能改只能作废重开」「重复审核/作废/上报均被拒」「四联打印计数递增」。

每轮结尾把本轮证明作废并按原证重开一张草稿（`orig_cert_id` 指向原证），下一轮直接接上，不占「一住院一有效证明」的名额。
因此每轮会在库里留下两条证明记录（原证 4-已作废 + 新草稿 1），证明编号按序列递增。

### 住院死亡登记：`POST /api/sim/death/run`

死亡登记簿整条流程与闸门，一次跑 18 条用例：候选盘点 → 登记底稿 → 草稿 → 确认 → 登记簿回查 → 作废 → 作废重登。
闸门覆盖「确认前必须有尸体处理方式」「已报公安必须填报案时间」「非疾病死亡未报公安不可确认」
「一次住院只允许一条有效登记」「已登记不可修改、只能作废重登」「未办死亡离院的住院不能登记」「非本科室岗位 403」。

前置是测试库里有一笔 `biz_discharge.death_flag=1` 且尚无有效登记的住院，没有就整组报 SKIP 并说明怎么造。
死亡登记页的按钮码只授给医生/护士/护士长（10013/10014/10021），系统管理员 10012 只有页面级 list——
所以用例按「能看见候选」自动挑岗位，配置里补了呼吸内科医生 `shennan`（别名 `respdoc`）覆盖呼吸内科死亡病例。

### 门诊节奏

不按 TPS 刷，也不按并发刷。单并发下每位患者走完整条动线，间隔
`pace-min-seconds ~ pace-max-seconds`（默认 180~600 秒，即一小时一两位），
上午按 0.7 倍收紧、午休 1.6 倍放宽；门诊时段外（默认 08:00-17:00）每 10 分钟醒一次，
不造夜间门诊。要压测才显式调 `concurrency`。


一次真实链路跑下来，在 HIS 上暴露并修掉了三个问题，仿真器侧也补了两处等待：

1. **结诊不记检验费**：`EmrServiceImpl` 里 `backfillApplyRecord` 原来在检验申请落库之前执行，
   检验申请单 `record_id` 恒为空，结诊按 `record_id` 记账时漏掉检验费，缴费也不推进检验申请，
   医技侧永远查不到检验记录。改成两组申请都落库后再回填。
2. **检验/检查项目的 `dept_id` 是历史编号**（201~204、101~106），执行科室落不到
   医学检验科/放射科，技师按科室数据范围查不到任何记录。已把项目档案的科室改到真实科室。
3. **技师与放射诊断医师没证书**：医生走通了不代表医技能签。仿真器把检验技师、检查技师、
   放射诊断医师一并纳入签发，报告才能落签名。

仿真器侧的等待：结诊出账、缴费推进生成检验/检查记录都有百毫秒级延迟，缴费查账单与
医技取记录都做了短重试（几百毫秒 × 几次），不把并发/事务时序当成业务失败。

### 三种档位

| 档位 | 调度 | 用途 |
|---|---|---|
| `loop` | 固定几个虚拟线程各自死循环跑剧本，每次之间随机停 0.3~1.5 秒 | **默认**。模拟“几个人在窗口一直干活”，不受 TPS 和时段约束，一直跑 |
| `steady` | 每秒派发 `峰值TPS × 当前时段权重`，权重见 `DayCurve`（9-11 点 1.0，夜间 0.03） | 按真门诊曲线造数。白天自动加压、夜里几乎停 |
| `burst` | 固定并发死循环，不睡不等 | 压吞吐上限。测的是 DB 连接池与行锁，不是 HTTP |

三档共用同一份剧本和同一份指标——切档只换调度，不换业务定义，否则「稳态看到的问题」和「压测看到的问题」对不上。

注意：这三种档位管的是**设备上报 + 通用造数引擎**。门诊全链路（`journey`）另走自己的门诊节奏，
不受这里的 TPS/并发影响——它要的是「像真人来看病」，不是「把接口打满」。

### 启动：跟着进程一起起

不需要单独启动，也不用上页面点。进程起来后 `BizAutoStarter` 按 `cs-sim.auto-*` 四行配置自动进入常驻：

```yaml
cs-sim:
  auto-start: true      # 关掉就退回手动点启动
  auto-mode: loop       # loop 常驻造人；steady 走日内曲线；burst 压测
  auto-concurrency: 4   # 4 个循环同时干活
  auto-minutes: 0       # 0 = 一直跑
```

HIS 没在线、口令没配时启动会失败，后台每 60 秒重试一次，直到成功；成功后不再重试，也不会把你在看板上手动停掉的流量再拉起来。重试日志：`业务仿真自动启动未成功：…`。

看板 `http://localhost:18082` 用来临时改档：选档位、填 TPS/并发/时长，点启动或停止，不影响设备侧。

### 造人：每跑一次就是一个新患者

`07-patient-create` 不需要任何变量池。引擎每次运行生成一个 `Persona` 并注入剧本：

| 变量 | 含义 | 怎么来的 |
|---|---|---|
| `${pName}` | 姓名 | 百家姓 + 分性别的名字 |
| `${pGender}` | 性别 1/2 | 按 51:49 抽 |
| `${pBirth}` | 生日 | 年龄按门诊分布抽（0-12 / 13-44 / 45-64 / 65-85 四档） |
| `${pId}` | 身份证号 | 长沙区划码 + 生日 + 顺序码 + **GB 11643 校验位**，第 17 位男奇女偶 |
| `${pPhone}` | 手机号 | 真实号段前缀 + 8 位随机 |
| `${pNation}` `${pMarital}` `${pOccupation}` `${pBlood}` `${pAddr}` | 民族/婚姻/职业/血型/住址 | 民族默认汉族，婚姻与职业跟年龄走，血型按人群比例 |

身份证不是随手拼的：建档接口按国标验校验位，拼错了整条剧本都是 400。姓名和身份证必须在同一次运行里保持同一个人——所以人设放在一次运行的 `VarContext` 里，跨运行不复用。

### 变量池（只有「挂号及之后」才需要）

`simlab-web/src/main/resources/application.yml` 的 `cs-sim.pools` 里是**测试库真实主键**。
07 建档不需要池；08 全旅程要 `scheduleId`/`slotId`/`slotTime`，池空着这条剧本整条不跑（不会拿空 ID 去打接口）：

| 池 | 变量 | 取法 |
|---|---|---|
| `patientId` | 患者主键 | 患者管理列表里随便挑几条已建卡的 |
| `scheduleId` / `slotId` / `slotTime` | 排班、时间片、时段 | 门诊排班页当天有号源的班次 |
| `encounterId` | 已挂号的挂号ID | 挂号记录列表（用于收费链路） |
| `wardId` / `nurseEmployeeId` / `shiftId` / `unitType` | 护理排班单元、护士、班次 | 病区护理排班页 |

池是**轮转**不是随机：随机取会让同一条号源被几十个虚拟用户同时抢，造出来全是「号已被占用」，
测不到正常链路。

### 剧本（`resources/scenarios/*.yaml`）

| 文件 | 场景 | 权重 | 干什么 |
|---|---|---|---|
| 07-patient-create | **患者建档** | 30 | `patientUpsert` 造一个新人（姓名/性别/生日/身份证/手机号），不需要任何变量池 |
| 08-patient-journey | **患者全旅程** | 45 | 建档 → `appointUpsert` 挂号，同一个人走完前半段；要排班池，池空整条不跑 |
| 01-auth-switch | 切换岗位 | 8 | 拉岗位 → `switchPost` 换 token → 重拉权限，验证鉴权链 |
| 02-opd-regist | 门诊挂号（老患者） | 25 | `/appoint/appointUpsert`，复用池里现成患者，走复诊流量 |
| 03-charge-settle | 门诊收费 | 12 | 待结算 → 出账 → 收款 → 回查，最后一步带账平断言 |
| 04-opd-cancel | 退号 | 4 | 挂号后 `cancelRegist`，权重表达真实退号率 |
| 05-nurse-schedule | 护理排班 | 8 | 点格 `upsert` + 整周 `submitWeek` |
| 06-nurse-audit | 排班审核备案 | 4 | `auditWeek` + `fileWeek`，`postRole: "30"` 绑科护士长 |

权重就是现实里的比例：一个窗口一天大多是“新人来建卡、挂号”，收费和退号是少数。

加场景只写 YAML，不改代码：`method/path/body/save/requires/allowCodes/check` 七个字段，
`${var}` 由引擎注入（`roleCode/deptId/date/weekStart/uuid` 恒有，其余来自变量池）。

### 指标口径

- **成功**：HTTP 2xx 且响应体 `code=200`。
- **预期拒绝**：`allowCodes` 里列的业务码（号源耗尽等），单独计，不算故障。
- **业务失败**：其它非 200 业务码，附失败码分布。
- **HTTP/连接失败**：`httpStatus=0` 是造数机自己没连上，5xx 是被测系统问题，分开计数。
- **ASSERT**：账平断言不通过（`payableAmount == paidAmount`）。HTTP 全绿但账不平，只有这一栏能看见。

## 八、已验证

- `clean package` 通过（4 模块 + 父 POM，JDK 21，离线 Maven）。
- 单进程启动：`Started SimLabApplication in 5.053s`，65 台设备上线，`业务仿真已自动启动：mode=loop tps=2 minutes=0`，看板 200。
- loop 档实测：40 秒 58 次真实调用、0 业务失败、0 HTTP 失败；其中 **建档 27 次全部 200**（P95 70ms），
  挂号/收费/排班因变量池为空未起流量，属预期。
- SM2 加密按服务端 `PublicKeyVO` 口径实现（130 位含 04 公钥 / C1C3C2 / 密文去 04 前缀）。
- 门诊全链路（含医技）：连续 5 次 `journey/once` 全绿，漏斗 发起 5 / 挂号 5 / 签到 5 / 接诊 5 /
  结算 5 / 发药 5 / 检验报告 5 / 检查完成 2 / 全程完成 5（检查只在 40% 的就诊里开，故少于总数）。
  检验走完「采样→接收→录结果→审核报告」，检查走完「报到→开始→拍片→写报告→审核→发布」。
- 边角用例：连续 6 轮 `journey/edge` 全绿（每轮 9 条，54 条全过），覆盖未缴费签到、
  重复签到、零元结诊、未接诊结诊、重复发药、重复审方、退号、退号释放号源、库存压线补货。
- 钱/医保边角：连续 3 轮 `journey/edge/finance` 全绿（每轮 10 条），并在同一轮环境里回归
  `journey/edge` 两轮全绿；医保正链实测走通「挂号即 2301 结算 → 个账扣款 → 差额收款 → 拒二次结算」。
- 全场景清单见 [`docs/HIS全场景覆盖矩阵.md`](docs/HIS全场景覆盖矩阵.md)：按 12 个模块、251 个
  Controller 归并成业务场景，标了已自动化 / 可自动化待写 / 需人工硬件三档。
- PIN 轮换实测：把 `sign-pin` 改成 654321 + `previous-sign-pin=246813` 重启，
  8 个岗位逐条改 PIN 成功，链路仍全绿；再改回 246813 同样成功。

## 九、已知边界

- **不做数据库断言**：账平只核 HTTP 出参（`paidAmount`），要核到表级得另接只读库。
- **同一个患者不复用**：每次运行都是新人。要造“同一个人昨天来过、今天复诊”的历史，得把人设落到库里。
- **挂号依赖排班池**：剧本模板仍从 `cs-sim.pools` 取排班；门诊全链路已经自己开诊（当天没有号就补排班、
  号少了就加号），两套口径不混用。
- **挂号取号段按钟点就近**：贴近真实到院时间，但同一天号源被反复消耗后仍会约满，靠加号续命。
- **不退时间**：造的是「今天此刻」，历史数据靠另一直写脚本，两者混用会破坏账期。
- **不自动清理**：造出来的患者/挂号会留在测试库。基线 dump 还原比逐表删可靠（唯一键与依赖顺序太容易踩）。

## 十、HIS 侧接入（下一步）

- 网关类放模块 `support` 包，`@PostConstruct` 订阅，默认关闭
- 只订阅不写业务；业务判断放 service
- 按设备档案过滤：`retained OFFLINE` 不代表业务告警（历史设备会永久留下离线状态）
- 幂等键 `deviceId + seq`
