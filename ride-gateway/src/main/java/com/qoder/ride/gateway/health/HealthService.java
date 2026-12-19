package com.qoder.ride.gateway.health;

import com.qoder.ride.facade.HealthFacade;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 健康聚合：注册中心 HTTP 探针 + 各域 Dubbo ping，供网关与启停脚本就绪检测。 */
@Slf4j
@Service
public class HealthService {

    @DubboReference(group = "ride-passenger", timeout = 1500, check = false)
    private HealthFacade passengerHealth;
    @DubboReference(group = "ride-driver", timeout = 1500, check = false)
    private HealthFacade driverHealth;
    @DubboReference(group = "ride-location", timeout = 1500, check = false)
    private HealthFacade locationHealth;
    @DubboReference(group = "ride-pricing", timeout = 1500, check = false)
    private HealthFacade pricingHealth;
    @DubboReference(group = "ride-order", timeout = 1500, check = false)
    private HealthFacade orderHealth;
    @DubboReference(group = "ride-dispatch", timeout = 1500, check = false)
    private HealthFacade dispatchHealth;
    @DubboReference(group = "ride-payment", timeout = 1500, check = false)
    private HealthFacade paymentHealth;
    @DubboReference(group = "ride-push", timeout = 1500, check = false)
    private HealthFacade pushHealth;
    @DubboReference(group = "ride-support", timeout = 1500, check = false)
    private HealthFacade supportHealth;

    @Value("${registry.health-url}")
    private String registryHealthUrl;

    /** 健康聚合结果短缓存（毫秒）：探测本身并行化后仍缓存 1s，避免多端轮询放大探测压力。 */
    @Value("${gateway.health-cache-ms:1000}")
    private long healthCacheMs = 1000;
    private volatile Map<String, Object> cachedResult;
    private volatile long cachedAt;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(800)).build();

    private final java.util.concurrent.ExecutorService pingPool = java.util.concurrent.Executors.newFixedThreadPool(10, r -> {
        Thread t = new Thread(r, "ride-gateway-health");
        t.setDaemon(true);
        return t;
    });

    @jakarta.annotation.PreDestroy
    public void shutdownPingPool() {
        pingPool.shutdownNow();
    }

    public Map<String, Object> aggregate() {
        long now = System.currentTimeMillis();
        Map<String, Object> cached = cachedResult;
        if (healthCacheMs > 0 && cached != null && now - cachedAt < healthCacheMs) {
            return cached;
        }
        // 9 域 ping + 注册中心探针并行执行：最坏耗时由 9×1.5s 串行降为约 1×1.5s
        java.util.concurrent.CompletableFuture<Boolean> registryFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(this::registryUp, pingPool);
        List<java.util.concurrent.CompletableFuture<Map<String, Object>>> rows = new ArrayList<>();
        rows.add(pingAsync("ride-passenger", 20901, passengerHealth));
        rows.add(pingAsync("ride-driver", 20902, driverHealth));
        rows.add(pingAsync("ride-location", 20903, locationHealth));
        rows.add(pingAsync("ride-pricing", 20904, pricingHealth));
        rows.add(pingAsync("ride-order", 20905, orderHealth));
        rows.add(pingAsync("ride-dispatch", 20906, dispatchHealth));
        rows.add(pingAsync("ride-payment", 20907, paymentHealth));
        rows.add(pingAsync("ride-push", 20908, pushHealth));
        rows.add(pingAsync("ride-support", 20910, supportHealth));
        List<Map<String, Object>> services = new ArrayList<>(rows.size());
        for (java.util.concurrent.CompletableFuture<Map<String, Object>> future : rows) {
            services.add(future.join());
        }
        boolean registryOk = Boolean.TRUE.equals(registryFuture.join());
        boolean allOk = registryOk && services.stream().allMatch(s -> Boolean.TRUE.equals(s.get("ok")));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("registry", Map.of("ok", registryOk));
        result.put("services", services);
        result.put("allOk", allOk);
        if (healthCacheMs > 0) {
            cachedResult = result;
            cachedAt = System.currentTimeMillis();
        }
        return result;
    }

    private java.util.concurrent.CompletableFuture<Map<String, Object>> pingAsync(
            String service, int port, HealthFacade facade) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> row(service, port, ping(facade)), pingPool);
    }

    private Map<String, Object> row(String service, int port, boolean ok) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("service", service);
        row.put("port", port);
        row.put("ok", ok);
        return row;
    }

    private boolean ping(HealthFacade facade) {
        try {
            return facade.ping().isSuccess();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean registryUp() {
        try {
            // docker 模式注册中心是容器 ZK（无 HTTP 探针），走 4lw ruok TCP 探测。
            if (registryHealthUrl.startsWith("zk://")) {
                URI uri = URI.create(registryHealthUrl);
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 1500);
                    socket.setSoTimeout(1500);
                    socket.getOutputStream().write("ruok\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    byte[] buf = new byte[16];
                    int n = socket.getInputStream().read(buf);
                    return n > 0 && new String(buf, 0, n, StandardCharsets.UTF_8).contains("imok");
                }
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(registryHealthUrl))
                    .timeout(Duration.ofMillis(1500)).GET().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }
}