<h1 align="center">SimLab 仿真实验室</h1>

<p align="center">长沙麓康医院 HIS（cslk）配套造数与设备仿真平台</p>

<p align="center">
  <img alt="Java" src="https://img.shields.io/badge/Java-21-orange.svg">
  <img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F.svg">
  <img alt="Vue" src="https://img.shields.io/badge/Vue-3.5-42B883.svg">
  <img alt="MySQL" src="https://img.shields.io/badge/MySQL-8-4479A1.svg">
  <img alt="MQTT" src="https://img.shields.io/badge/MQTT-Paho-3BB92E.svg">
  <img alt="License" src="https://img.shields.io/badge/License-Private-lightgrey.svg">
</p>

<p align="center">
  <a href="#项目简介">简介</a> ·
  <a href="#仿真范围">仿真范围</a> ·
  <a href="#技术栈">技术栈</a> ·
  <a href="#目录结构">目录结构</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#对接边界">对接边界</a>
</p>

## 项目简介

SimLab 用真实账号、真实接口把一整天的医院业务跑起来：门诊、收费、医保、住院、手术、护理、输液、配送、设备遥测、影像检查、跨境收单。业务动作一律走 HIS 的 HTTP 接口，不绕过接口直接写库；数据落进 HIS 和周边系统，由它们自己的页面消费展示。SimLab 本身不是业务系统，也不连 HIS 业务库。

| 维度 | 现状 |
|---|---|
| 后端 | 4 个 Maven 模块，单进程部署（18082） |
| 前端 | Vue 3 只读观察台（3200），轮询展示在跑的链路、设备与单据 |
| 留痕 | 独立库 `hn_simlab`，存实例、环节、事件、设备快照与日聚合 |

## 仿真范围

**门诊链路**：42 个开诊科室的排班矩阵，每科一名分诊护士加一个出诊单元；排班 → 挂号 → 收费 → 分诊叫号 → 问诊 → 处方 → 发药 → 检验检查，按真实停留时长走。

**收费与医保**：门诊出账收款、住院预交金与记账、中途结算与出院结算、退费、发票、财务日结对账；医保患者走预结算、正式结算、清单结算与报盘。

**住院**：在院状态机跨轮次推进，入院 → 开嘱 → 校对 → 评估 → 巡视 → 计费 → 出院，每轮回读 HIS 在院列表对账。

**急诊**：登记（分级/体征/绿色通道）→ 候诊复评 → 接诊 → 留观 / 转住院 / 离院 / 死亡，按轮次推进，回读 HIS 急诊列表对账；登记不收款，诊查费在接诊时记账。

**手术与护理**：手术室滚动排台，按计划时段自动开台、收台；护理排班由护士长铺班 → 片区科护士长审核 → 护理部备案，三步三个岗位。

**输液室**：按真实到院与输液节奏持续在院，含皮试、巡视、输液反应与中途停止。

**机器人配送**：按车队产能倒推建单，HIS 选车并 MQTT 下行，设备层只接单不产单。

**设备遥测**：冷链、输液泵、监护仪、CT/MRI/DR/超声等多类设备按各自采样周期上报，含波形主题与故障事件。

**检查与影像**：检查单排队后生成所见结论，经 MQ 回写 HIS 待审核报告；影像按八时点推进到报告审核。

**跨境收单**：站在境外商户侧直接调支付平台下单，按国家、币种配比造单，供资金流向图出图。

**CA 证书**：医生签名证书只到待审核，仿真侧用 CA 真实审核员与操作员账号走完审核、签发，证书才生效。

## 技术栈

### 后端

| 技术 | 版本 | 用途 |
|---|---|---|
| Java | 21 | 运行时 |
| Spring Boot | 3.2.5 | Web、事务、配置 |
| MyBatis-Plus | 3.5.6 | ORM、留痕库读写 |
| BouncyCastle | 1.78.1 | SM2 登录加密 |
| Hutool | 5.8.26 | 通用工具 |
| Eclipse Paho MQTT | — | 设备遥测收发 |

### 前端

| 技术 | 版本 | 用途 |
|---|---|---|
| Vue | 3.5 | 前端框架 |
| Vite | 8.2 | 构建与开发服务器 |
| Element Plus | 2.14.5 | 组件库 |
| Pinia / Vue Router | 随 Vue 3 | 状态管理 / 路由 |
| ECharts | 6.1 | 图表与看板 |

### 对接系统

| 系统 | 地址 | 用途 |
|---|---|---|
| HIS cslk | `localhost:8080/api` | 业务动作主入口 |
| 医保局端 csmis | `localhost:8090/mss` | 参保开户 |
| 支付平台 chaipay | `localhost:8099` | 门诊扫码付、跨境收单与清算 |
| CA 中心 csssl | `localhost:8092/ssl` | 证书审核与签发 |
| EMQX | `192.168.88.132:1883` | 设备遥测、检查任务与结果 |
| MySQL | `192.168.88.132:3306/hn_simlab` | 仿真留痕 |

## 目录结构

```text
cssimlab/
├── source/
│   ├── back_end/                    # 4 个 Maven 模块，单进程
│   │   ├── simlab-common/           #   仿真内核：HTTP、场景 DSL、变量池、日内曲线、指标
│   │   ├── simlab-biz/              #   HIS 业务仿真：登录切岗、门诊、收费、医保、住院、手术、护理
│   │   ├── simlab-device/           #   设备仿真：设备模型、MQTT 上报、HIS 视角消费端
│   │   └── simlab-web/              #   启动壳：装配两套引擎 + 留痕库 + 看板接口（18082）
│   └── front/                      # Vue 3 只读观察台（3200）
└── docs/sql/                       # hn_simlab 留痕库建表脚本 001~003
```

## 快速开始

### 环境要求

JDK 21+、Maven 3.9+、Node.js 20+、pnpm 8+；并启动 HIS、csmis、chaipay、csssl、EMQX、MySQL 依赖。

### 初始化留痕库

先执行 `docs/sql` 下 001~003 建表；不建也能跑，只是留痕与追溯页为空。

### 启动后端

```bash
cd source/back_end
mvn -pl simlab-web -am -DskipTests package
java -jar simlab-web/target/simlab-web-1.1.0.jar
```

### 启动前端

```bash
cd source/front
pnpm install
pnpm dev        # http://localhost:3200，/api 代理到 18082
```

## 对接边界

- 仿真账号口令统一 `123456`，登录前用 `/auth/publicKey` 的公钥做 SM2 加密，明文后端直接拒收；演示环境不另做密钥保密。
- 岗位账号单独放在 `accounts.yaml`（地址、参数仍在 `application.yml`）：某账号登不上时，启动阶段按角色码 + 科室回 HIS 取当前在岗的人顶上，日志留 warn；顶不上就少这一个岗位。
- 设备遥测走 `his/iot/**`；检查任务与结果走 `his/sim/exam/task`、`his/sim/exam/result`，两端 HMAC 共用密钥。
- 仿真侧写 HIS 的每条数据都过 HIS 自己的权限校验和状态机，被 403 或状态非法挡下时记为边例失败，不做兜底绕过。
- 设备只上报自身遥测（运行、温度、球管、电量、载重），不进患者检查数据；检查数据先进 MQ，再由 HIS 消费展示。

## 仓库

Gitea：`http://192.168.88.132:3000/laochai/cssimlab`
