package com.cs.simlab.common.scenario;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;

/**
 * 一次场景运行的变量上下文：用于把「挂号返回的 registId」喂给后续步骤。
 *
 * <p>只做 ${var} 的纯文本替换，不引入表达式引擎：表达式一旦引入，
 * 场景文件就变成第二套代码，运维改不了、出错也看不出是哪一行。
 * 需要计算的值在上一步的 save 里取，或者在引擎里预先塞进上下文。
 */
public final class VarContext {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-zA-Z0-9_.]+)\\}");

    private final Map<String, Object> vars = new ConcurrentHashMap<>();

    public VarContext put(String key, Object value) {
        if (value != null) {
            vars.put(key, value);
        }
        return this;
    }

    public Object get(String key) {
        return vars.get(key);
    }

    public String getText(String key) {
        Object v = vars.get(key);
        return v == null ? null : String.valueOf(v);
    }

    public boolean has(String key) {
        Object v = vars.get(key);
        return v != null && !String.valueOf(v).isEmpty();
    }

    public Map<String, Object> asMap() {
        return vars;
    }

    /** 把模板里的 ${var} 换成实际值；缺变量替换成空串（是否需要跳过由 Step.requires 决定）。 */
    public String resolve(String template) {
        if (template == null || template.indexOf("${") < 0) {
            return template;
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = vars.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : String.valueOf(v)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public VarContext copy() {
        VarContext c = new VarContext();
        c.vars.putAll(vars);
        return c;
    }

    /** 场景里的随机等待，避免所有虚拟用户踩同一拍。 */
    public static void think(long baseMs) {
        if (baseMs <= 0) {
            return;
        }
        long jitter = (long) (baseMs * 0.3);
        long sleep = baseMs + ThreadLocalRandom.current().nextLong(-jitter, jitter + 1);
        if (sleep <= 0) {
            return;
        }
        try {
            Thread.sleep(sleep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
