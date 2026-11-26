package com.cs.simlab.common.scenario;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 JSON 路径：只支持 {@code $.a.b}、{@code $.a[0]}、{@code $.a[*].id} 三种写法。
 *
 * <p>不引 Jayway JsonPath 是刻意的：场景文件里用到的路径 99% 就是这三种，
 * 多引一个库就多一份版本冲突，而它带来的高级语法在这里没有用户。
 */
public final class JsonPathLite {

    private static final Pattern INDEX = Pattern.compile("^(.*)\\[(\\d+)]$");
    private static final Pattern ALL = Pattern.compile("^(.*)\\[*]$");

    private JsonPathLite() {
    }

    public static List<JsonNode> find(JsonNode root, String path) {
        List<JsonNode> current = new ArrayList<>();
        if (root == null || root.isMissingNode() || root.isNull() || path == null) {
            return current;
        }
        current.add(root);

        String p = path.trim();
        if (p.startsWith("$")) {
            p = p.substring(1);
        }
        if (p.startsWith(".")) {
            p = p.substring(1);
        }
        if (p.isEmpty()) {
            return current;
        }

        for (String seg : p.split("\\.")) {
            if (seg.isEmpty()) {
                continue;
            }
            boolean all = seg.endsWith("[*]");
            String name = seg;
            int index = -1;
            if (all) {
                name = seg.substring(0, seg.length() - 3);
            } else {
                Matcher m = INDEX.matcher(seg);
                if (m.matches()) {
                    name = m.group(1);
                    index = Integer.parseInt(m.group(2));
                }
            }

            List<JsonNode> next = new ArrayList<>();
            for (JsonNode node : current) {
                JsonNode child = name.isEmpty() ? node : node.path(name);
                if (all) {
                    if (child.isArray()) {
                        child.forEach(next::add);
                    }
                } else if (index >= 0) {
                    if (child.isArray() && child.size() > index) {
                        next.add(child.get(index));
                    }
                } else if (!child.isMissingNode() && !child.isNull()) {
                    next.add(child);
                }
            }
            current = next;
        }
        return current;
    }

    public static JsonNode first(JsonNode root, String path) {
        List<JsonNode> nodes = find(root, path);
        return nodes.isEmpty() ? null : nodes.get(0);
    }

    /** 存进变量时：标量取文本，对象/数组保留 JSON 原文（便于整段塞回下一个请求体）。 */
    public static String toVar(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.isValueNode() ? node.asText() : node.toString();
    }
}
