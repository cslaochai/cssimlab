# simlab-front

SimLab 仿真实验室前端，从 HIS 前端（`cslk/source/front`）拆出的独立工程，只保留仿真看板需要的基础设施，不带 HIS 的登录、菜单权限和业务页面。

## 技术栈

- Vue 3.5 + Vite 8 + Vue Router 5 + Pinia
- Element Plus 2.14（zh-cn）+ @element-plus/icons-vue
- Tailwind CSS 4（@tailwindcss/vite）
- Axios 封装在 `src/api/request.js`，统一信封 `{ code, message, data }`

## 目录结构

```
src/
  api/
    request.js        # axios 实例：拦截器、错误节流、silent 轮询选项
    simlab.js         # 仿真后端接口封装
  layout/
    SimLayout.vue     # 顶栏 + 分组侧栏 + 主内容骨架，后端连接状态与时钟
  router/
    index.js          # 路由表
  lib/
    simlab.js         # 标签映射、状态颜色、时长格式化等共用工具
  views/
    dashboard/        # 驾驶舱：各链路运行快照、设备分布、最近失败
    journey/          # 门诊链路：漏斗、岗位池、边例失败记录
    infusion/         # 输液室：座位占用、在院患者、巡房与计费计数
    robot/            # 机器人调度：KPI、车队网格、最近单据、按车效率
    devices/          # 设备遥测总览：状态/电量/指标快照只读台账
  style.css           # 设计令牌与 Element Plus 精修（与 HIS 同一套医院蓝口径）
```

## 本地启动

```bash
pnpm install
pnpm dev        # http://localhost:3200
pnpm build      # 产物输出到 dist/
```

开发态 `/api` 代理到仿真后端 `http://localhost:18082`（`vite.config.js`，可用环境变量 `VITE_API_TARGET` 覆盖）。后端未启动时页面显示「仿真后端未连接」，轮询请求静默失败，不弹错误框。

## 页面与接口清单

### 总览驾驶舱 `/`

聚合门诊链路、输液室、机器人调度、设备平台四路状态，5 秒刷新。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sim/status` | 设备平台引擎状态：设备数、按类型/状态分布 |
| GET | `/api/sim/journey/status` | 门诊链路运行状态、漏斗、指标、最近失败 |
| GET | `/api/sim/infusion/status` | 输液室状态、座位、在院患者、失败记录 |
| GET | `/api/sim/robotDispatch/status` | 机器人需求发生器状态与计数器 |

### 门诊链路 `/journey`

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sim/journey/status` | 链路运行状态、模式、节奏配置、漏斗、岗位池、指标、最近失败 |

### 输液室 `/infusion`

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sim/infusion/status` | 运行状态、座位占用、在院患者、巡房与计费计数、失败记录 |
| GET | `/api/sim/infusion/room` | 输液室座位占用快照 |

### 机器人调度 `/robot`

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sim/robotDispatch/status` | 需求发生器状态与计数器 |
| GET | `/api/sim/robotDispatch/metrics` | 调度 KPI：状态分布、时长/排队/里程、按车效率、最近单据 |
| GET | `/api/sim/device/list?type=robot` | 机器人实时遥测列表 |

### 设备遥测总览 `/devices`

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/sim/device/list?type=` | 设备实时快照，type 可按类型过滤 |
| GET | `/api/sim/device/battery` | 电池款台账：供电方式、电量、是否可换电 |

> 链路启停、设备换电/市电/绑定、边例与闭环跑批等写操作接口仍保留在仿真后端，供 IDE 或直连接口联调用；前端观察台不暴露这些入口，全部页面只读、自动轮询刷新。

## 与 HIS 前端的边界

- 本工程只做仿真状态观察，不提交业务单据、不做权限收口、不在页面上触发写操作；
- 选车裁决、单据状态机在 HIS 后端，本页面只读展示；
- 旧版静态看板 `simlab-web/src/main/resources/static/index.html` 保留到本工程页面确认稳定后再下线。
