package com.cs.simlab.common.http;

/**
 * 读取的库直读委托：把「读 HIS」从 HTTP 接口切到直连 HIS 库。
 *
 * <p>仿真里读 HIS 的调用点有两百多处，散布在几十个 service；逐个改调用点既慢又容易漏。
 * 这里在 {@link JsonHttp#get} / {@link JsonHttp#post} 的入口挂一个委托：能直读库的路径由委托直接返回同形结果，
 * 委托返回 {@code null} 就照旧发 HTTP。
 *
 * <p>为什么 POST 也要问：HIS 的「复杂查询」是 POST + JSON 体（分页、条件筛选），
 * 这些同样是读。只拦 GET 会让一半读操作继续走接口。
 *
 * <p>哪些路径交给委托、哪些必须走接口，口径在实现侧（{@code HisReadDelegator}）：
 * 表数据（病区、床位、人员、目录、单据、报告……）直读库；会话身份（当前登录人）、
 * 公钥、服务端计算结果这类没有「表」可读的，以及所有写路径，仍走接口。
 */
public interface ReadDelegator {

    /**
     * 尝试用库读接管一次 GET。
     *
     * @param path 带查询串的路径，例如 {@code /patient/inpatient/bed/list?wardId=1&bedStatus=1}
     * @return 接管成功返回与接口同形的结果（{@code {code:200,message,data}}）；不接管返回 {@code null}
     */
    CallResult read(String path, String token);

    /**
     * 尝试用库读接管一次 POST 读（HIS 的复杂查询走 POST + JSON 体）。
     *
     * <p>默认不接管：实现类可以把 JSON 体摊平成查询串再走 {@link #read}。
     * 写路径（upsert/save/audit/…）由实现侧不认领，自然仍发 HTTP。
     *
     * @param path  不带查询串的路径，例如 {@code /patient/listPage}
     * @param token 登录令牌
     * @param body  请求体原文（JSON），可能为 {@code null}
     * @return 接管成功返回与接口同形的结果；不接管返回 {@code null}
     */
    default CallResult readPost(String path, String token, String body) {
        return null;
    }
}
