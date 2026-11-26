package com.cs.simlab.common.scenario;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 场景加载：优先读外部目录（改剧本不用重新打包），目录不存在时退回 jar 内默认剧本。
 */
public final class ScenarioLoader {

    private ScenarioLoader() {
    }

    public static List<Scenario> load(Path dir, String classpathPattern) throws IOException {
        if (dir != null && Files.isDirectory(dir)) {
            return loadDir(dir);
        }
        return loadClasspath(classpathPattern);
    }

    public static List<Scenario> loadDir(Path dir) throws IOException {
        List<Scenario> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".yaml")).sorted().toList()) {
                try (InputStream in = Files.newInputStream(f)) {
                    Scenario s = parse(in, f.getFileName().toString());
                    if (s != null) {
                        out.add(s);
                    }
                }
            }
        }
        return sort(out);
    }

    public static List<Scenario> loadClasspath(String pattern) throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(pattern);
        List<Scenario> out = new ArrayList<>();
        for (Resource r : resources) {
            try (InputStream in = r.getInputStream()) {
                Scenario s = parse(in, r.getFilename());
                if (s != null) {
                    out.add(s);
                }
            }
        }
        return sort(out);
    }

    private static List<Scenario> sort(List<Scenario> list) {
        list.sort(Comparator.comparing(Scenario::id));
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Scenario parse(InputStream in, String source) {
        Map<String, Object> root = new Yaml().load(in);
        if (root == null || root.get("id") == null) {
            return null;
        }
        String id = String.valueOf(root.get("id"));
        String name = String.valueOf(root.getOrDefault("name", id));
        int weight = toInt(root.get("weight"), 10);
        long thinkMs = toLong(root.get("thinkMs"), 0L);
        String postRole = root.get("postRole") == null ? "" : String.valueOf(root.get("postRole"));

        List<Step> steps = new ArrayList<>();
        Object rawSteps = root.get("steps");
        if (rawSteps instanceof List<?> list) {
            for (Object o : list) {
                Map<String, Object> m = (Map<String, Object>) o;
                steps.add(new Step(
                        String.valueOf(m.get("id")),
                        String.valueOf(m.getOrDefault("method", "POST")).toUpperCase(),
                        String.valueOf(m.get("path")),
                        m.get("body") == null ? null : String.valueOf(m.get("body")),
                        toStringMap(m.get("save")),
                        toStringList(m.get("requires")),
                        toIntSet(m.get("allowCodes")),
                        m.get("check") == null ? null : String.valueOf(m.get("check"))
                ));
            }
        }
        return new Scenario(id, name, weight, thinkMs, postRole, steps);
    }

    @SuppressWarnings("unchecked")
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
                } else if (v != null) {
                    out.add(Integer.parseInt(String.valueOf(v).trim()));
                }
            }
        }
        return out;
    }

    private static int toInt(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }

    private static long toLong(Object o, long def) {
        return o instanceof Number n ? n.longValue() : def;
    }
}
