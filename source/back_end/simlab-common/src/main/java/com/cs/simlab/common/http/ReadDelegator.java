package com.cs.simlab.common.http;

/**
 * GET 读取的库直读委托：把「读 HIS」从 HTTP 接口切到直连 HIS 库。
 *
 * <p>仿真里读 HIS 的调用点有两百多处，散布在几十个 service；逐个改调用点既慢又容易漏。
 * 这里在 {@link JsonHttp#get} 的入口挂一个委托：能直读库的路径由委托直接返回同形结果，
 * 委托返回 {@code null} 就照旧发 HTTP。
 *
 * <p>哪些路径交给委托、哪些必须走接口，口径在实现侧（{@code HisReadDelegator}）：
 * 表数据（病区、床位、人员、目录、单据、报告……）直读库；会话身份（当前登录人）、
 * 公钥、服务端计算结果这类没有「表」可读的，仍走接口。
 */
public interface ReadDelegator {

    /**
     * 尝试用库读接管一次 GET。
     *
     * @param path 带查询串的路径，例如 {@code /patient/inpatient/bed/list?wardId=1&bedStatus=1}
     * @return 接管成功返回与接口同形的结果（{@code {code:200,message,data}}）；不接管返回 {@code null}
     */
    CallResult read(String path, String token);
}
