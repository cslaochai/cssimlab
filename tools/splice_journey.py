import io, re

p = r"E:\work_source\his_cslk\cssimlab\source\back_end\simlab-web\src\main\resources\application.yml"
text = io.open(p, encoding="utf-8").read()
depts = io.open(r"E:\work_source\his_cslk\cssimlab\tools\journey-depts.yml", encoding="utf-8").read().rstrip()

start = text.index("  # 门诊链路：当天号源不足时按这里的科室/医生/诊室补排班")
end = text.index("  # 进程起来就自动起业务流量")

block = """  # ───────────── 门诊链路：多科室排班矩阵 ─────────────
  # HIS 的门诊岗位是「角色 × 科室」：分诊护士(10020)与医生(10013)都是 data_scope=3（本科室），
  # 跨科室分诊、跨科室叫号都会被 DeptScopeService 拒。所以科室必须是一等配置：
  # 一个科室 = 一名分诊护士 + 若干出诊单元(医生×诊室×号源)，账号跟排班一起配。
  # 前置：cslk/docs/03-增量SQL变更/416-门诊多科室仿真铺底（每科一名门诊分诊护士）.sql 已执行。
  journey:
    # 进程起来自动开门诊（排班→挂号→接诊→发药→检验/检查），不用上看板点
    auto-start: true
    # 并发：>1 是压测档（每位患者走完立刻接下一个），=1 按真实来诊间隔排队
    auto-concurrency: 6

    # 兜底：depts 为空时才用下面这套单科室参数
    dept-id: 19580005
    dept-name: 心血管内科
    doctor-id: 897001015
    doctor-name: 施志庆
    room-id: 8610000000000000008
    room-name: 心血管内科一诊室
    shift-id: 890000000000000003       # 全天门诊 08:00-17:00（全院通用班次）
    total-source: 120
    regist-fee: "5.00"
    diagnosis-fee: "10.00"
    low-water-source: 10
    # 门诊量节奏：相邻两位患者间隔（秒），单并发时按上午密、午后疏排
    pace-min-seconds: 180
    pace-max-seconds: 600
    business-start: "08:00"
    business-end: "17:00"
    # 药房备药：可用库存低于 stock-min 就入库 restock-quantity 个
    stock-min: 20
    restock-quantity: 200
    # 医生签名 PIN（不能是系统初始口令 123456，HIS 会拒签）
    sign-pin: "246813"
    previous-sign-pin: ""

    # 排班矩阵：42 个开诊科室，每科一名分诊护士 + 一个出诊单元（120 个号）
    depts:
""" + depts + """

    drug-id: 74                        # 维生素C片：药房有库存、非抗菌药（抗菌药要处方权）
    laboratory-item-id: 1              # 血常规
    inspection-item-id: 1              # 胸部正位片

"""
text = text[:start] + block + text[end:]

# 账号：挂号岗与分诊岗分开
text = text.replace("""    - role: triage
      username: xushuang       # 门诊部 前台导诊""", """    - role: registrar
      username: xushuang       # 门诊部 前台导诊（挂号：opd:appointments:add，全院数据范围）""")
text = text.replace("""    - role: doctor2
      username: zengleimin     # 心血管内科 医生
    - role: doctor3
      username: mojixin        # 心血管内科 医生
    - role: doctor4
      username: zhengchenglei  # 心血管内科 医生
""", "")
text = text.replace("""    - role: doctor
      username: wangyong       # 心血管内科 医生（与 journey.doctor-id 同一个人）""",
"""    - role: doctor
      username: wangyong       # 心血管内科 医生（异常用例兜底用；排班矩阵里的医生按科室单独登录）""")

io.open(p, "w", encoding="utf-8", newline="\n").write(text)
print("spliced; lines", text.count("\n"))
