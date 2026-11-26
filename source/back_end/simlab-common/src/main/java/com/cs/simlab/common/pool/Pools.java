package com.cs.simlab.common.pool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 变量池：患者、号源、护士这类「数量有限、轮流使用」的资源。
 *
 * <p>必须轮转而不是随机取：随机取会让同一条号源被几十个虚拟用户同时抢，
 * 造出来的全是「号已被占用」，测不到正常的挂号链路。
 * 轮转保证每条资源在窗口内被均匀使用一次。
 */
public final class Pools {

    private final Map<String, List<String>> values = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> cursors = new ConcurrentHashMap<>();

    public void put(String name, List<String> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        values.put(name, new ArrayList<>(items));
        cursors.put(name, new AtomicInteger());
    }

    public boolean has(String name) {
        return values.containsKey(name);
    }

    public String next(String name) {
        List<String> list = values.get(name);
        if (list == null || list.isEmpty()) {
            return null;
        }
        int idx = Math.floorMod(cursors.get(name).getAndIncrement(), list.size());
        return list.get(idx);
    }

    public Map<String, Integer> sizes() {
        Map<String, Integer> m = new ConcurrentHashMap<>();
        values.forEach((k, v) -> m.put(k, v.size()));
        return m;
    }
}
