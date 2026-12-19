package com.qoder.ride.gateway.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qoder.ride.facade.support.SupportFacade;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** 投诉/客服工单转发 cs-pro：优先签名 open 通道（X-Open-Key），未配置时回落内部 /api/tickets。 */
@Slf4j
@Component
public class CsTicketClient {

    private static final int FAILURE_THRESHOLD = 3;
    private static final long OPEN_COOLDOWN_MS = 30_000L;

    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @DubboReference
    private SupportFacade supportFacade;

    /** 转发配置本地缓存 TTL（毫秒）：避免每张工单都 RPC support 拉全量配置。 */
    @org.springframework.beans.factory.annotation.Value("${support.cs-config-cache-ms:5000}")
    private long configCacheMs = 5000;
    @org.springframework.beans.factory.annotation.Value("${support.cs-timeout-ms:2000}")
    private long timeoutMs = 2000;

    private volatile Map<String, String> cfgCache;
    private volatile long cfgCacheAt;

    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long circuitOpenUntil;

    /** 返回 cs-pro 工单号；cs-pro 不可达时返回 null（本地 linkage 仍受理，离线待追）。 */
    public String createTicket(Map<String, Object> body) {
        if (System.currentTimeMillis() < circuitOpenUntil) {
            return null;
        }
        Map<String, String> cfg = config();
        String base = cfg.getOrDefault("support.csBaseUrl", "http://127.0.0.1:8096");
        String openKey = cfg.getOrDefault("support.csOpenKey", "");
        String path = openKey == null || openKey.isBlank() ? "/api/tickets" : "/api/open/tickets";
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofMillis(timeoutMs > 0 ? timeoutMs : 2000))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)));
            if (openKey != null && !openKey.isBlank()) {
                rb.header("X-Open-Key", openKey);
            }
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                recordFailure();
                log.warn("cs-pro 工单转发非200 status={} body={}", resp.statusCode(), resp.body());
                return null;
            }
            consecutiveFailures.set(0);
            JsonNode root = om.readTree(resp.body());
            JsonNode data = root.has("data") ? root.get("data") : root;
            for (String field : new String[]{"ticketId", "id", "no", "ticketNo"}) {
                if (data.hasNonNull(field)) {
                    return data.get(field).asText();
                }
            }
            return null;
        } catch (Exception e) {
            recordFailure();
            log.warn("cs-pro 工单转发失败（离线受理）: {}", e.getMessage());
            return null;
        }
    }

    private Map<String, String> config() {
        long now = System.currentTimeMillis();
        Map<String, String> cached = cfgCache;
        if (configCacheMs > 0 && cached != null && now - cfgCacheAt < configCacheMs) {
            return cached;
        }
        try {
            Map<String, String> fresh = supportFacade.allConfig().orThrow();
            if (fresh != null) {
                cfgCache = fresh;
                cfgCacheAt = now;
                return fresh;
            }
        } catch (Exception e) {
            log.warn("客服转发配置读取失败，沿用旧配置: {}", e.getMessage());
        }
        return cached == null ? Map.of() : cached;
    }

    /** 连续失败达阈值后熔断冷却，期间直接离线受理不再打 cs-pro，防止故障期请求线程堆积。 */
    private void recordFailure() {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD) {
            circuitOpenUntil = System.currentTimeMillis() + OPEN_COOLDOWN_MS;
            consecutiveFailures.set(0);
            log.warn("cs-pro 工单转发连续失败 {} 次，熔断 {}ms 直接离线受理", failures, OPEN_COOLDOWN_MS);
        }
    }
}
