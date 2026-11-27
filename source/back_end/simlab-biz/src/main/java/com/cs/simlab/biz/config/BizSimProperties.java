package com.cs.simlab.biz.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务仿真配置（cs-sim 前缀）。
 *
 * <p>账号口令是明文配在这里、启动时用 /auth/publicKey 的公钥加密后再上网——
 * 后端拒收明文口令，这一条绕不过去，所以加密逻辑必须在工具里，不在配置里。
 */
@ConfigurationProperties(prefix = "cs-sim")
public class BizSimProperties {

    /** HIS 地址，必须带 context-path（HIS 是 /api）。 */
    private String baseUrl = "http://localhost:8080/api";

    /** 登录账号：要求至少有一个可切换岗位（角色×科室）。 */
    private String username = "admin";

    /** 登录口令明文；启动时 SM2 加密后提交。 */
    private String password = "";

    /**
     * 要扮演的岗位清单。留空则启动时读 /auth/postList，把该账号名下全部岗位都建一条会话。
     * 每个岗位一个 token，整个仿真期间不重复登录——登录是最不真实、最浪费的请求。
     */
    private List<Post> posts = new ArrayList<>();

    /**
     * 变量池：键名就是场景里的 ${变量名}，引擎每次运行从池里轮转取一个。
     * 例如 patientId: ["1001","1002"]、scheduleId: ["2001"]。
     */
    private Map<String, List<String>> pools = new LinkedHashMap<>();

    /** 外部剧本目录；目录不存在时用 jar 内 scenarios/*.yaml。 */
    private String scenarioDir = "";

    /** 外部闭环定义目录；目录不存在时用 jar 内 loops/*.yaml。 */
    private String loopDir = "";

    private int defaultTps = 2;
    private int defaultConcurrency = 50;
    private int defaultMinutes = 10;

    /** 进程启动时自动起业务流量（默认开）；关掉就退回看板手动点启动。 */
    private boolean autoStart = true;

    /** 自动启动用的档位：loop 常驻循环（默认），steady 按日内曲线，burst 是压测档。 */
    private String autoMode = "loop";

    /** 自动启动的运行时长，0 = 常驻（默认）。 */
    private int autoMinutes = 0;

    /** 自动启动开几个循环 / 几个并发：loop 档下这就是「几个人同时在干活」。 */
    private int autoConcurrency = 4;

    /**
     * 岗位账号：全链路仿真要同时扮收费员、分诊护士、医生、药师、检验技师，
     * 一个账号只有一个岗位，光靠 admin 走不完全程。
     */
    private List<Account> accounts = new ArrayList<>();

    /** 门诊链路的主数据与造号参数（排班、诊室、收费项目）。 */
    private Journey journey = new Journey();

    public List<Account> getAccounts() {
        return accounts;
    }

    public void setAccounts(List<Account> accounts) {
        this.accounts = accounts;
    }

    public Journey getJourney() {
        return journey;
    }

    public void setJourney(Journey journey) {
        this.journey = journey;
    }

    /** 一个岗位账号：登录后按角色码在自己的岗位清单里挑一个科室，切过去后长期复用。 */
    public static class Account {
        /** 岗位别名：cashier / triage / doctor / pharmacist / lab / inspection / admin。 */
        private String role;
        /** 角色码（sys_role.role_code），留空则按别名映射。 */
        private String roleCode;
        private String username;
        private String password;
        /** 指定科室；留空则取该角色下第一个岗位。 */
        private Long deptId;

        public String getRole() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        public String getRoleCode() {
            return roleCode;
        }

        public void setRoleCode(String roleCode) {
            this.roleCode = roleCode;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }
    }

    /**
     * 门诊链路参数。号源不足时按这里的诊室与班次补排班，不依赖运维手工填变量池。
     */
    public static class Journey {
        /** 当天要开诊的医生清单：一个科室多名医生，号源容量才够压测。为空时退回单医生配置。 */
        private List<Clinic> clinics = new ArrayList<>();

        /** 出诊科室（默认心血管内科）。 */
        private Long deptId = 19580005L;
        private String deptName = "心血管内科";
        /** 出诊医生：必须是该科室真实在岗的医生账号。 */
        private Long doctorId = 897001015L;
        private String doctorName = "施佳明";
        /** 诊室：启用状态的医生排班必须指定诊室，分诊台按诊室发号。 */
        private Long roomId = 8610000000000000005L;
        private String roomName = "消化内科一诊室";
        /** 班次：默认全天门诊 08:00-17:00。 */
        private Long shiftId = 890000000000000003L;
        /** 每个新排班放多少号。 */
        private int totalSource = 60;
        private String registFee = "5.00";
        private String diagnosisFee = "10.00";
        /** 可用号源少于这个数才补排班，避免每次启动都写库。 */
        private int lowWaterSource = 10;
        /** 处方用药：必须是药房有库存的普通药品（避开抗菌药，那个要处方权）。 */
        private Long drugId = -1L;
        /** 开检验/检查的默认项目，-1 表示不开。 */
        private Long laboratoryItemId = -1L;
        private Long inspectionItemId = -1L;
        /** 医生签名 PIN：仿真器建证书时自己设定，审方/结诊签名用。 */
        private String signPin = "246813";
        /**
         * 门诊量节奏：相邻两位患者的间隔（秒）。真实门诊一天几十个号，
         * 8:00-11:30 密集、下午稀疏，不是几十个并发刷进来的。
         */
        private int paceMinSeconds = 180;
        private int paceMaxSeconds = 600;
        /** 门诊营业时段：这个区间之外不接诊，免得半夜还在造挂号。 */
        private String businessStart = "08:00";
        private String businessEnd = "17:00";
        /** 药房备药：可用库存低于该值就补一批，补多少由 restockQuantity 决定。 */
        private int stockMin = 20;
        private int restockQuantity = 200;
        public List<Clinic> getClinics() { return clinics; }
        public void setClinics(List<Clinic> clinics) { this.clinics = clinics; }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }

        public String getDeptName() {
            return deptName;
        }

        public void setDeptName(String deptName) {
            this.deptName = deptName;
        }

        public Long getDoctorId() {
            return doctorId;
        }

        public void setDoctorId(Long doctorId) {
            this.doctorId = doctorId;
        }

        public String getDoctorName() {
            return doctorName;
        }

        public void setDoctorName(String doctorName) {
            this.doctorName = doctorName;
        }

        public Long getRoomId() {
            return roomId;
        }

        public void setRoomId(Long roomId) {
            this.roomId = roomId;
        }

        public String getRoomName() {
            return roomName;
        }

        public void setRoomName(String roomName) {
            this.roomName = roomName;
        }

        public Long getShiftId() {
            return shiftId;
        }

        public void setShiftId(Long shiftId) {
            this.shiftId = shiftId;
        }

        public int getTotalSource() {
            return totalSource;
        }

        public void setTotalSource(int totalSource) {
            this.totalSource = totalSource;
        }

        public String getRegistFee() {
            return registFee;
        }

        public void setRegistFee(String registFee) {
            this.registFee = registFee;
        }

        public String getDiagnosisFee() {
            return diagnosisFee;
        }

        public void setDiagnosisFee(String diagnosisFee) {
            this.diagnosisFee = diagnosisFee;
        }

        public int getLowWaterSource() {
            return lowWaterSource;
        }

        public void setLowWaterSource(int lowWaterSource) {
            this.lowWaterSource = lowWaterSource;
        }

        public int getPaceMinSeconds() {
            return paceMinSeconds;
        }

        public void setPaceMinSeconds(int paceMinSeconds) {
            this.paceMinSeconds = paceMinSeconds;
        }

        public int getPaceMaxSeconds() {
            return paceMaxSeconds;
        }

        public void setPaceMaxSeconds(int paceMaxSeconds) {
            this.paceMaxSeconds = paceMaxSeconds;
        }

        public String getBusinessStart() {
            return businessStart;
        }

        public void setBusinessStart(String businessStart) {
            this.businessStart = businessStart;
        }

        public String getBusinessEnd() {
            return businessEnd;
        }

        public void setBusinessEnd(String businessEnd) {
            this.businessEnd = businessEnd;
        }

        public int getStockMin() {
            return stockMin;
        }

        public void setStockMin(int stockMin) {
            this.stockMin = stockMin;
        }

        public int getRestockQuantity() {
            return restockQuantity;
        }

        public void setRestockQuantity(int restockQuantity) {
            this.restockQuantity = restockQuantity;
        }

        public Long getDrugId() {
            return drugId;
        }

        public void setDrugId(Long drugId) {
            this.drugId = drugId;
        }

        public Long getLaboratoryItemId() {
            return laboratoryItemId;
        }

        public void setLaboratoryItemId(Long laboratoryItemId) {
            this.laboratoryItemId = laboratoryItemId;
        }

        public String getSignPin() { return signPin; }
        public static class Clinic {
            private Long doctorId;
            private String doctorName;
            private Long roomId;
            private String roomName;
            private Integer totalSource;
            public Long getDoctorId() { return doctorId; }
            public void setDoctorId(Long doctorId) { this.doctorId = doctorId; }
            public String getDoctorName() { return doctorName; }
            public void setDoctorName(String doctorName) { this.doctorName = doctorName; }
            public Long getRoomId() { return roomId; }
            public void setRoomId(Long roomId) { this.roomId = roomId; }
            public String getRoomName() { return roomName; }
            public void setRoomName(String roomName) { this.roomName = roomName; }
            public Integer getTotalSource() { return totalSource; }
            public void setTotalSource(Integer totalSource) { this.totalSource = totalSource; }
        }
    public void setSignPin(String signPin) { this.signPin = signPin; }

        /** 轮换 PIN 时填上一版，用于把已改过的证书再改到新值；默认空。 */
        private String previousSignPin = "";
        public String getPreviousSignPin() { return previousSignPin; }
        public void setPreviousSignPin(String previousSignPin) { this.previousSignPin = previousSignPin; }
    public Long getInspectionItemId() {
            return inspectionItemId;
        }

        public void setInspectionItemId(Long inspectionItemId) {
            this.inspectionItemId = inspectionItemId;
        }
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public List<Post> getPosts() {
        return posts;
    }

    public void setPosts(List<Post> posts) {
        this.posts = posts;
    }

    public Map<String, List<String>> getPools() {
        return pools;
    }

    public void setPools(Map<String, List<String>> pools) {
        this.pools = pools;
    }

    public String getScenarioDir() {
        return scenarioDir;
    }

    public void setScenarioDir(String scenarioDir) {
        this.scenarioDir = scenarioDir;
    }

    public String getLoopDir() {
        return loopDir;
    }

    public void setLoopDir(String loopDir) {
        this.loopDir = loopDir;
    }

    public int getDefaultTps() {
        return defaultTps;
    }

    public void setDefaultTps(int defaultTps) {
        this.defaultTps = defaultTps;
    }

    public int getDefaultConcurrency() {
        return defaultConcurrency;
    }

    public void setDefaultConcurrency(int defaultConcurrency) {
        this.defaultConcurrency = defaultConcurrency;
    }

    public int getDefaultMinutes() {
        return defaultMinutes;
    }

    public void setDefaultMinutes(int defaultMinutes) {
        this.defaultMinutes = defaultMinutes;
    }

    public boolean isAutoStart() {
        return autoStart;
    }

    public void setAutoStart(boolean autoStart) {
        this.autoStart = autoStart;
    }

    public String getAutoMode() {
        return autoMode;
    }

    public void setAutoMode(String autoMode) {
        this.autoMode = autoMode;
    }

    public int getAutoMinutes() {
        return autoMinutes;
    }

    public void setAutoMinutes(int autoMinutes) {
        this.autoMinutes = autoMinutes;
    }

    public int getAutoConcurrency() {
        return autoConcurrency;
    }

    public void setAutoConcurrency(int autoConcurrency) {
        this.autoConcurrency = autoConcurrency;
    }

    /** 一个岗位：角色 × 科室，与 /auth/switchPost 入参一一对应。 */
    public static class Post {
        private String roleCode;
        private Long deptId;

        public String getRoleCode() {
            return roleCode;
        }

        public void setRoleCode(String roleCode) {
            this.roleCode = roleCode;
        }

        public Long getDeptId() {
            return deptId;
        }

        public void setDeptId(Long deptId) {
            this.deptId = deptId;
        }
    }
}
