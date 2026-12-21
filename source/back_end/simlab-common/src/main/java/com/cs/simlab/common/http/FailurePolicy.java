package com.cs.simlab.common.http;

import java.util.List;
import java.util.Locale;

/**
 * HIS 返回码 → 失败分类 → 冷却时长。
 *
 * <p>HIS 的业务失败走 HTTP 200 + {@code code}（见 cslk AGENTS.md「业务码走 HTTP 200 的响应体」），
 * 所以只看 HTTP 状态不够，还必须读 body 里的 code 与 message。这里的判定顺序是刻意的：
 * <ol>
 *   <li>没有响应（httpStatus=0）→ 传输层，等一会儿再试</li>
 *   <li>401/403 → 权限，换会话或换人</li>
 *   <li>业务码 200 → 成功</li>
 *   <li>message 像「已做过」→ 按成功处理（幂等重放最常见的结果）</li>
 *   <li>message 像「规则拒绝」→ 永久失败，别原样重试</li>
 *   <li>429/409/5xx → 临时失败，退避</li>
 * </ol>
 */
public final class FailurePolicy {

    /** 命中即判「已经做过了」：HIS 对重复动作的拒绝，按成功处理才不会把整条链路卡死。 */
    private static final List<String> DUPLICATE_HINTS = List.of(
            "重复", "已通过", "已定版", "已提交", "已审核", "已存在", "已归档", "已签名", "已完成", "已录入",
            "已有报告", "不能与");

    /**
     * 命中即判「重试不会变」。这些文案都来自 HIS 的业务异常，改一个字就会落到 SERVER，
     * 所以只放稳定出现、语义明确的关键词。
     */
    private static final List<String> PERMANENT_HINTS = List.of(
            "签名 pin", "pin 错误", "初始口令", "当前签名 pin", "证书", "ca 签发", "已吊销", "已过期",
            "没有权限", "无权限", "无权", "数据范围",
            "适应证", "诊断不符", "术式与诊断", "不匹配", "不符合",
            "授权上限", "不能开展", "技术授权", "没有「",
            "不存在", "已取消", "已终止", "状态不允许", "不允许", "缺少", "未配置", "不满足",
            "自己审自己", "不能审自己", "不能由本人");

    /** PERMANENT 的冷却：默认 2 小时，同一条单子没必要每几分钟撞一次。 */
    private static final long PERMANENT_COOLDOWN_SECONDS =
            Long.getLong("sim.failure.permanent-cooldown-seconds", 7200L);

    private FailurePolicy() {
    }

    public static FailureKind classify(CallResult r) {
        if (r == null) {
            return FailureKind.TRANSPORT;
        }
        return classify(r.httpStatus(), r.bizCode(), r.message());
    }

    /**
     * 分类的实体版本：仿真侧很多动作把 HTTP 结果摊成了自己的 Act/DTO，
     * 手上只剩这三个值时也能按同一套规则判。
     */
    public static FailureKind classify(int httpStatus, int code, String message) {
        if (httpStatus == 0) {
            return FailureKind.TRANSPORT;
        }
        int http = httpStatus;
        if (http == 401 || http == 403) {
            return FailureKind.AUTH;
        }
        if (code == 200) {
            return FailureKind.OK;
        }
        String msg = lower(message);
        for (String hint : DUPLICATE_HINTS) {
            if (msg.contains(hint)) {
                return FailureKind.DUPLICATE;
            }
        }
        for (String hint : PERMANENT_HINTS) {
            if (msg.contains(hint)) {
                return FailureKind.PERMANENT;
            }
        }
        if (http == 429 || http == 409 || http == 502 || http == 503 || http == 504) {
            return FailureKind.TRANSIENT;
        }
        if (code == 409) {
            return FailureKind.TRANSIENT;
        }
        return FailureKind.SERVER;
    }

    /**
     * 只按文案判（HTTP 状态已丢、异常里只剩 message 时用）。
     *
     * <p>判不出来就是 {@link FailureKind#SERVER}：宁可多给一次机会，也不要把可恢复的错当死局。
     */
    public static FailureKind classifyMessage(String message) {
        String msg = lower(message);
        if (msg.isBlank()) {
            return FailureKind.SERVER;
        }
        for (String hint : DUPLICATE_HINTS) {
            if (msg.contains(hint)) {
                return FailureKind.DUPLICATE;
            }
        }
        for (String hint : PERMANENT_HINTS) {
            if (msg.contains(hint)) {
                return FailureKind.PERMANENT;
            }
        }
        return FailureKind.SERVER;
    }

    /** 这类失败值不值得原样重试（DUPLICATE/OK 不叫失败）。 */
    public static boolean retryable(FailureKind kind) {
        return kind == FailureKind.TRANSPORT || kind == FailureKind.TRANSIENT || kind == FailureKind.SERVER;
    }

    /** 同一条单子/同一个术式在失败后隔多久再碰它（秒）；0 = 不用冷却。 */
    public static long cooldownSeconds(FailureKind kind) {
        return switch (kind) {
            case OK, DUPLICATE -> 0L;
            case TRANSPORT -> 30L;
            case TRANSIENT -> 60L;
            case SERVER -> 300L;
            case AUTH -> 600L;
            case PERMANENT -> PERMANENT_COOLDOWN_SECONDS;
        };
    }

    /** 给日志/看板用的一句话说明。 */
    public static String describe(FailureKind kind) {
        return switch (kind) {
            case OK -> "成功";
            case DUPLICATE -> "已做过（按成功处理）";
            case TRANSPORT -> "HIS 不可达";
            case AUTH -> "登录态/权限失效";
            case PERMANENT -> "业务规则拒绝（重试无效）";
            case TRANSIENT -> "临时拒绝（限流/待确认）";
            case SERVER -> "服务端异常";
        };
    }

    /**
     * 报错 → 下一步动作。分类只说"是什么错"，这里才说"往哪儿转"。
     *
     * <p>永久拒绝要再细分：PIN/证书/权限类换人就能过，适应证类得换术式，
     * 其余（状态不允许、单据不存在）只能停手交人工。文案来自 HIS，改字会落到 ESCALATE，不会误转。
     */
    public static FailureAction actionOf(FailureKind kind, String message) {
        if (kind == null) {
            return FailureAction.ESCALATE;
        }
        String msg = lower(message);
        return switch (kind) {
            case OK, DUPLICATE -> FailureAction.MARK_DONE;
            case TRANSPORT -> FailureAction.PAUSE;
            case AUTH -> FailureAction.SWITCH_ACCOUNT;
            case TRANSIENT, SERVER -> FailureAction.RETRY_LATER;
            case PERMANENT -> {
                if (msg.contains("pin") || msg.contains("证书") || msg.contains("ca ")) {
                    yield FailureAction.SWITCH_ACCOUNT;
                }
                // 技术授权不够级 / 本人没有这类授权：换人就能做（换够级的术者、换够级的麻醉），不是死局
                if (msg.contains("授权上限") || msg.contains("不能开展") || msg.contains("技术授权")
                        || msg.contains("没有「")) {
                    yield FailureAction.SWITCH_ACCOUNT;
                }
                if (msg.contains("适应证") || msg.contains("术式与诊断") || msg.contains("术式与年龄")) {
                    yield FailureAction.SWITCH_ITEM;
                }
                if (msg.contains("没有权限") || msg.contains("无权限") || msg.contains("无权")
                        || msg.contains("数据范围") || msg.contains("自己审") || msg.contains("本人")) {
                    yield FailureAction.SWITCH_ACCOUNT;
                }
                yield FailureAction.ESCALATE;
            }
        };
    }

    /** 便捷重载：直接拿一次调用的结果做判断。 */
    public static FailureAction actionOf(CallResult r) {
        return actionOf(classify(r), r == null ? "" : r.message());
    }

    /** 动作的中文说明，看板与 notes 共用一套措辞。 */
    public static String describe(FailureAction action) {
        return switch (action) {
            case MARK_DONE -> "按已完成处理";
            case SWITCH_ACCOUNT -> "换账号重试";
            case SWITCH_ITEM -> "换业务对象重试";
            case RETRY_LATER -> "退避后重试";
            case PAUSE -> "暂停等待恢复";
            case ESCALATE -> "停手交人工";
        };
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
