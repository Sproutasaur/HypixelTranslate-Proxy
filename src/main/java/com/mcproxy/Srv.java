package com.mcproxy;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Minecraft 的 SRV 解析。
 *
 * 加速线路普遍这么发地址：域名本身没有 A 记录，只在
 * _minecraft._tcp.域名 上挂一条 SRV，指到真实主机和端口。
 * 原版客户端会自动查 SRV，直连域名就能进；代理只做 A 记录解析，
 * 于是报 UnknownHostException。这里补上同样的行为。
 */
public final class Srv {

    public static final class Target {
        public final String host;
        public final int port;

        Target(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    private Srv() {
    }

    /**
     * 按原版客户端的规则解析：
     * 只有端口是默认 25565、且 host 不是 IP 字面量时才查 SRV。
     * 查不到就返回 null，调用方继续用原来的 host/port。
     */
    public static Target lookup(String host, int port) {
        java.util.List<Target> all = candidates(host, port);
        return all.isEmpty() ? null : all.get(0);
    }

    /** 所有候选目标，按优先级从高到低、同优先级按权重随机。连不上时调用方可以逐个试。 */
    public static java.util.List<Target> candidates(String host, int port) {
        java.util.List<Target> out = new ArrayList<>();
        if (host == null || host.isBlank()) return out;
        if (port != 25565) return out;               // 原版也只在默认端口时查 SRV
        if (isIpLiteral(host)) return out;

        String name = "_minecraft._tcp." + host.trim();
        try {
            Hashtable<String, String> env = new Hashtable<>();
            env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
            env.put("java.naming.provider.url", "dns:");
            env.put("com.sun.jndi.dns.timeout.initial", "3000");
            env.put("com.sun.jndi.dns.timeout.retries", "2");
            javax.naming.directory.DirContext ctx =
                    new javax.naming.directory.InitialDirContext(env);
            javax.naming.directory.Attributes attrs = ctx.getAttributes(name, new String[]{"SRV"});
            javax.naming.directory.Attribute srv = attrs.get("SRV");
            if (srv == null || srv.size() == 0) return out;

            List<int[]> weights = new ArrayList<>();
            List<String[]> targets = new ArrayList<>();
            int bestPriority = Integer.MAX_VALUE;

            for (int i = 0; i < srv.size(); i++) {
                String[] parts = String.valueOf(srv.get(i)).trim().split("\\s+");
                if (parts.length < 4) continue;
                int priority = Integer.parseInt(parts[0]);
                int weight = Integer.parseInt(parts[1]);
                int p = Integer.parseInt(parts[2]);
                String t = parts[3];
                if (t.endsWith(".")) t = t.substring(0, t.length() - 1);
                if (priority < bestPriority) {
                    bestPriority = priority;
                    weights.clear();
                    targets.clear();
                }
                if (priority == bestPriority) {
                    weights.add(new int[]{weight, targets.size(), p});
                    targets.add(new String[]{t});
                }
            }
            if (targets.isEmpty()) return out;

            // 同优先级按权重随机排个序；原版只会挑一个，这里全留下，连不上还能换下一个
            java.util.List<Integer> order = new ArrayList<>();
            for (int i = 0; i < targets.size(); i++) order.add(i);
            java.util.Collections.shuffle(order, ThreadLocalRandom.current());
            order.sort(java.util.Comparator.comparingInt(i -> weights.get(i)[0]));

            for (int i : order) {
                String target = targets.get(i)[0];
                int targetPort = weights.get(i)[2];
                try {
                    InetAddress.getByName(target);    // 目标也要能解析，否则跳过
                    out.add(new Target(target, targetPort));
                } catch (Exception ignore) {
                    // 这一条解析不了，继续看下一条
                }
            }
            return out;
        } catch (Exception e) {
            return out;                               // 查不到就走原来的直连逻辑
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;      // IPv6
        if (!host.matches("[0-9.]+")) return false;
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        for (String s : p) {
            try {
                int v = Integer.parseInt(s);
                if (v < 0 || v > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }
}
