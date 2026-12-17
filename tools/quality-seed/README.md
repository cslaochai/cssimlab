# 医疗质量三域仿真造数

给 BI 驾驶舱的「CMI（模拟）/ 满意率 / 不良事件上报 / 院内感染」四张卡供数。

## 跑法

```bash
python seed_quality.py --dry-run                  # 只算方案，不写任何数据
python seed_quality.py                            # 全量（权重 + 院感 + 不良事件 + 满意度）
python seed_quality.py --only survey --survey 60  # 只补满意度，数量可调
```

跑完会把明细写到 `last_run.json`，并调 `/report/bi/nationalMetrics` 打印复核值。

## 数据怎么来的

| 段 | 写入方式 | 操作人（岗位） |
| --- | --- | --- |
| DRG 权重 | SQL（字典铺底，只补 `weight IS NULL` 的组） | — |
| 院感病例 | `/emr/infection/case/upsert` + `/audit` | 公卫医师 尹山（`10032`，预防保健科） |
| 不良事件 | `/emr/adverseEvent/upsert` → `handle` → `rectify` → `close` | 各病区护士长（`10021`，本科室） |
| 满意度 | `/survey/dispatch/issue` → `/survey/answer/submit` | 客服专员 张敏晴（`10034`，客户服务中心） |

业务字段都走接口；只有三类派生时间戳做 SQL 回写（`report_time` / `fill_time` / `push_time`），
因为接口固定写 `now()`，不回写的话 30 天窗口里会挤成一根柱子。

## 前提与副作用

- `公卫医师` 角色的 `data_scope` 已由 3（本科室）改为 1（全院）。院感监测是全院口径，
  不改的话报卡只能落预防保健科，且 `caseGetDetailById` 会被数据范围拦掉。
  回退：`UPDATE sys_role SET data_scope=3 WHERE role_code='10032';`
- DRG 权重是确定性生成（按 `drg_code` 的 CRC32），同一编码每次跑数值一致，重跑不会漂。
- 脚本不是幂等的：重跑会再生成一批。需要重来先按业务键清掉上一批（见 `last_run.json` 的 id 列表），
  `_reset_survey.py`、`_spread_ae.py` 是上一轮的清理/回写脚本，保留作参考。
