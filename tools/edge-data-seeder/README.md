# 边角业务造数器

给 simlab 补齐 HIS 里那些“平时没人点、演示时一打开就空”的页面数据。走真实登录、真实接口，不直接 INSERT 业务表。

已覆盖 30 多个模块，按批次拆成 5 个脚本：

| 脚本 | 覆盖模块 |
| --- | --- |
| `seed_edge.py` | 会诊、转科、请假离院、病危重通知、出院带药 |
| `seed_batch2.py` | 营养筛查、膳食方案、订餐、营养会诊、营养月报、日间手术 |
| `seed_batch3.py` | Caprini VTE 评估、VTE 预防、VTE 事件、护理质控 |
| `seed_batch4.py` | 医保结算清单诊断/手术、合规筛查、慢特病备案、扣款、飞检 |
| `seed_batch5.py` | 传染病、单病种、病理、CSSD、静配、检查预约 |

出院交接没有单独脚本，用 `seed_handover.py`；CSSD 全链路推进用 `seed_cssd_flow.py`。

## 前置条件

- HIS 后端已启动（默认 `http://localhost:8080/api`）
- Python 3 + `pymysql`
- JDK（用于 SM2 加密登录密码）
- BouncyCastle：`%USERPROFILE%\.m2\repository\org\bouncycastle\bcprov-jdk18on\1.78.1\bcprov-jdk18on-1.78.1.jar`
- 首次使用先编译 SM2 工具：

```powershell
javac -cp "$env:USERPROFILE\.m2\repository\org\bouncycastle\bcprov-jdk18on\1.78.1\bcprov-jdk18on-1.78.1.jar" Sm2Tool.java
```

## 运行

```powershell
# 全部模块
python seed_edge.py

# 只跑某几个模块
python seed_edge.py consult transfer
python seed_edge.py leave critical discharge

# 补齐受校验规则拦下的离院单
python seed_edge.py fix

# 第二～五批
python seed_batch2.py            # 营养 + 日间手术
python seed_batch2.py ds reset   # 重置日间手术再重跑
python seed_batch3.py            # VTE + 护理质控
python seed_batch4.py            # 医保
python seed_batch5.py            # 公卫/医技/CSSD

# 出院交接、CSSD 全链路
python seed_handover.py
python seed_cssd_flow.py
```

执行完会打印成功/失败明细，并生成 `seed_batch*_result.json`。

## 连接参数

均可用环境变量覆盖：

| 变量 | 默认值 |
| --- | --- |
| `CS_SIM_HIS_BASE` | `http://localhost:8080/api` |
| `CS_SIM_DB_HOST` | `192.168.88.132` |
| `CS_SIM_DB_PORT` | `3306` |
| `CS_SIM_DB_USER` | `xz_feng` |
| `CS_SIM_DB_PASSWORD` | `Feng123456!` |
| `CS_SIM_DB_NAME` | `hn_biz_his` |

## 几个必须遵守的口径

1. **操作人必须是患者所在科室的医生/护士**：接口按岗位数据范围鉴权，拿错科室账号会报“不在当前岗位的数据范围内”。
2. **会诊由患者所在科室发起**，应答/完成必须由目标科室医生操作。
3. **转科必须有空闲床位**：`sys_bed.bed_status=1` 是空闲，`2` 是占用。
4. **签名类单据必须由填单人本人签发**：病危通知、请假审批都校验签名证书，统一 PIN 为 `246813`。
5. **出院带药在这个 HIS 里是护理岗开单**（`10014` 护士），医生角色没有 `inpatient:dischargeDrug:add` 权限。
6. **请假补登“已离院/已返回”要选入院超过 12 小时的患者**，否则会触发“预计离院时间不能早于入院时间”。

## 已知情况

- **数据范围是最大的坑**：接口按“岗位 + 科室”鉴权，账号对该患者所在科室没有数据范围就报“该数据所属科室不在当前岗位的数据范围内”。正确做法不是扩权，而是让单据落在该岗位自己的科室：传染病上报就是先给发热门诊排班（`liudonglin / 10035` 审核发布）、收费员（`hannaying / 10015`）挂 6 个号，再由公卫医师 `yandanfang / 10032 / 19580068` 按挂号单填卡。
- 病理（医技 10017）、静配（住院药房 10016）仍受同一限制：病理科/住院药房对临床病区没有数据范围，且病理单后续操作会在取单时校验申请科室，所以只能由临床医生先开申请，病理侧看不到、也处理不了。
- 营养科没有医生账号，营养会诊只能由营养师（`10031` leilanju）接诊/完成。
- 日间手术只有 `10012 / 10036 / 10037` 能新增，实际用 admin（`10012`）全流程跑通。
- CSSD 分两段权限：临床 `asset:cssd:apply`（申请/签收），供应室 `asset:cssd:edit`（回收确认/流转）。供应室账号 `caipingling / 10049 / 19580094`，护士长 mengyuni 只有 apply，调 advance 会 403。
- 护理质控需护士长（`10021`）；神外护士长 wandanying 账号已停用（status=0），所以神外病区缺 1 套。
- 营养筛查 PG-SGA / MNA 必须传 `totalScore`（三项之和），否则 9 条全失败。
- 单病种 `autoEnroll` 入参是 `diseaseId` 不是 `diseaseCode`。
- 检查预约占号时段必须落在号源网格起点（08:00 / 08:30…），不能跨午休，申请需已缴费。
- 麻精专册、中药代煎没有创建接口，只能由麻精/中草药处方发药触发；检查执行由计费生成。
- 连续大批量调用时 HIS 偶发自动重启（约 30 秒恢复），`sessions.py` 已做公钥缓存失效重试。
- 用 pymysql 核对行数时记得 `autocommit=True` 或先 `commit()`，否则同一连接会读到事务开始时的旧快照。