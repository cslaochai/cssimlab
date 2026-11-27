package com.cs.simlab.common.loop;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 闭环定义加载：优先读外部目录（改闭环不用重新打包），目录不存在时退回 jar 内 loops/*.yaml。
 *
 * <p>格式与场景 yaml 保持一致（同一套 snakeyaml），少学一套写法。
 */
public final class LoopLoader {

    private LoopLoader() {
    }

    public static List<LoopSpec> load(Path dir, String classpathPattern) throws IOException {
        if (dir != null && Files.isDirectory(dir)) {
            return loadDir(dir);
        }
        return loadClasspath(classpathPattern);
    }

    private static List<LoopSpec> loadDir(Path dir) throws IOException {
        List<LoopSpec> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".yaml")).sorted().toList()) {
                try (InputStream in = Files.newInputStream(f)) {
                    LoopSpec s = parse(in);
                    if (s != null) {
                        out.add(s);
                    }
                }
            }
        }
        return out;
    }

    private static List<LoopSpec> loadClasspath(String pattern) throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(pattern);
        List<LoopSpec> out = new ArrayList<>();
        for (Resource r : resources) {
            try (InputStream in = r.getInputStream()) {
                LoopSpec s = parse(in);
                if (s != null) {
                    out.add(s);
                }
            }
        }
        out.sort((a, b) -> a.id().compareTo(b.id()));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static LoopSpec parse(InputStream in) {
        Object raw = new Yaml().load(in);
        if (!(raw instanceof Map<?, ?>) || ((Map<?, ?>) raw).get("id") == null) {
            return null;
        }
        Map<Object, Object> root = (Map<Object, Object>) raw;
        String id = String.valueOf(root.get("id"));
        Object nameRaw = root.get("name");
        String name = nameRaw == null ? id : String.valueOf(nameRaw);
        String ref = root.get("ref") == null ? "" : String.valueOf(root.get("ref"));
        String desc = root.get("description") == null ? "" : String.valueOf(root.get("description"));

        List<LoopSpec.LoopNode> nodes = new ArrayList<>();
        Object rawNodes = root.get("nodes");
        if (rawNodes instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                Object methodRaw = m.get("method");
                nodes.add(new LoopSpec.LoopNode(
                        String.valueOf(m.get("id")),
                        m.get("role") == null ? "" : String.valueOf(m.get("role")),
                        (methodRaw == null ? "POST" : String.valueOf(methodRaw)).toUpperCase(),
                        m.get("path") == null ? null : String.valueOf(m.get("path")),
                        m.get("body") == null ? null : String.valueOf(m.get("body")),
                        toStringMap(m.get("save")),
                        toStringList(m.get("requires")),
                        toIntSet(m.get("allowCodes")),
                        m.get("check") == null ? null : String.valueOf(m.get("check")),
                        "true".equalsIgnoreCase(String.valueOf(m.get("gap") == null ? "false" : m.get("gap"))),
                        m.get("gapReason") == null ? "" : String.valueOf(m.get("gapReason")),
                        m.get("seed") == null ? null : String.valueOf(m.get("seed")),
                        m.get("waitMs") == null ? 0 : Integer.parseInt(String.valueOf(m.get("waitMs")).trim())
                ));
            }
        }
        return new LoopSpec(id, name, ref, desc, nodes);
    }

    private static Map<String, String> toStringMap(Object o) {
        Map<String, String> m = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> e : raw.entrySet()) {
                m.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return m;
    }

    private static List<String> toStringList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> raw) {
            for (Object v : raw) {
                out.add(String.valueOf(v));
            }
        }
        return out;
    }

    private static Set<Integer> toIntSet(Object o) {
        Set<Integer> out = new LinkedHashSet<>();
        if (o instanceof List<?> raw) {
            for (Object v : raw) {
                if (v instanceof Number n) {
                    out.add(n.intValue());
                } else if (v != null && !String.valueOf(v).isBlank()) {
                    out.add(Integer.parseInt(String.valueOf(v).trim()));
                }
            }
        }
        return out;
    }
}
