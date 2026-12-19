package com.qoder.ride.location.service;

import com.qoder.ride.common.exception.BizException;
import com.qoder.ride.common.result.ResultCode;
import com.qoder.ride.common.util.GeoUtil;
import com.qoder.ride.facade.driver.DriverDTO;
import com.qoder.ride.facade.driver.DriverFacade;
import com.qoder.ride.facade.location.DriverLocationDTO;
import com.qoder.ride.facade.location.LocationReportRequest;
import com.qoder.ride.facade.location.NearbyRequest;
import com.qoder.ride.facade.location.TrackPointDTO;
import com.qoder.ride.facade.push.PushFacade;
import com.qoder.ride.location.dataobject.DriverLocationDO;
import com.qoder.ride.location.dataobject.TrackPointDO;
import com.qoder.ride.location.mapper.DriverLocationMapper;
import com.qoder.ride.location.mapper.TrackMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class LocationService {

    private final DriverLocationMapper locationMapper;
    private final TrackMapper trackMapper;

    @DubboReference
    private DriverFacade driverFacade;
    @DubboReference
    private PushFacade pushFacade;

    /** 轨迹 seq 进程内分配：首点从库回填，后续原子自增，免每点一次 MAX(seq) 查询；冲突时回源重试。 */
    private final ConcurrentHashMap<String, SeqState> seqMap = new ConcurrentHashMap<>();
    private static final int SEQ_MAP_MAX = 5000;
    private static final long SEQ_IDLE_EVICT_MS = 3_600_000L;

    private static final class SeqState {
        final AtomicLong seq;
        volatile long lastUsedAt;

        SeqState(long initial) {
            this.seq = new AtomicLong(initial);
            this.lastUsedAt = System.currentTimeMillis();
        }
    }

    /** 实时位置转发异步化：上报不等待推送 RPC；队列满丢最旧（位置点时效性强）。 */
    private final ThreadPoolExecutor pushPool = new ThreadPoolExecutor(
            2, 8, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1000), r -> {
                Thread t = new Thread(r, "ride-location-push");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());

    @PreDestroy
    public void shutdownPushPool() {
        pushPool.shutdownNow();
    }

    public void report(LocationReportRequest request) {
        if (request.getDriverId() == null || request.getDriverId().isBlank()) {
            throw new BizException(ResultCode.PARAM_ERROR, "司机 ID 必填");
        }
        requireCoord(request.getLat(), request.getLng());
        long now = System.currentTimeMillis();
        DriverLocationDO location = new DriverLocationDO();
        location.setDriverId(request.getDriverId());
        location.setLat(request.getLat());
        location.setLng(request.getLng());
        location.setUpdatedAt(now);
        locationMapper.upsert(location);

        // 行程中上报：轨迹逐点落库 + 实时位置转发乘客（推送尽力而为，失败不影响上报）。
        if (request.getOrderId() != null && !request.getOrderId().isBlank()) {
            TrackPointDO point = new TrackPointDO();
            point.setOrderId(request.getOrderId());
            point.setSeq(nextSeq(request.getOrderId(), now));
            point.setLat(request.getLat());
            point.setLng(request.getLng());
            point.setTs(now);
            insertTrack(point);
            if (request.getPassengerId() != null && !request.getPassengerId().isBlank()) {
                String orderId = request.getOrderId();
                String driverId = request.getDriverId();
                String passengerId = request.getPassengerId();
                try {
                    pushPool.execute(() -> {
                        try {
                            Map<String, Object> data = new HashMap<>();
                            data.put("orderId", orderId);
                            data.put("driverId", driverId);
                            data.put("lat", request.getLat());
                            data.put("lng", request.getLng());
                            data.put("ts", now);
                            pushFacade.pushToPassenger(passengerId, "DRIVER_LOCATION", data);
                        } catch (Exception e) {
                            log.warn("实时位置转发失败 orderId={}: {}", orderId, e.getMessage());
                        }
                    });
                } catch (Exception e) {
                    log.warn("实时位置转发入队失败 orderId={}: {}", orderId, e.getMessage());
                }
            }
        }
        log.debug("位置上报 driverId={} lat={} lng={}", request.getDriverId(), request.getLat(), request.getLng());
    }

    private long nextSeq(String orderId, long now) {
        SeqState state = seqMap.get(orderId);
        if (state == null) {
            long dbMax = trackMapper.maxSeq(orderId);
            SeqState created = new SeqState(dbMax);
            SeqState prev = seqMap.putIfAbsent(orderId, created);
            state = prev != null ? prev : created;
        }
        state.lastUsedAt = now;
        long seq = state.seq.incrementAndGet();
        if (seqMap.size() > SEQ_MAP_MAX) {
            seqMap.entrySet().removeIf(e -> now - e.getValue().lastUsedAt > SEQ_IDLE_EVICT_MS);
        }
        return seq;
    }

    private void insertTrack(TrackPointDO point) {
        try {
            trackMapper.insert(point);
        } catch (DuplicateKeyException e) {
            // 多实例/重启回填竞态：回源同步库内最大 seq 后重试一次
            SeqState state = seqMap.get(point.getOrderId());
            long dbMax = trackMapper.maxSeq(point.getOrderId());
            if (state != null) {
                state.seq.accumulateAndGet(dbMax, Math::max);
            }
            point.setSeq(nextSeq(point.getOrderId(), System.currentTimeMillis()));
            trackMapper.insert(point);
        }
    }

    public List<DriverLocationDTO> nearby(NearbyRequest request) {
        requireCoord(request.getLat(), request.getLng());
        double radius = request.getRadiusKm() == null ? 5.0 : request.getRadiusKm();
        int limit = request.getLimit() == null ? 10 : request.getLimit();
        double dLat = radius / 111.0;
        double dLng = radius / (111.0 * Math.max(0.01, Math.cos(Math.toRadians(request.getLat()))));
        List<DriverLocationDO> inBox = locationMapper.selectInBox(request.getLat() - dLat, request.getLat() + dLat,
                request.getLng() - dLng, request.getLng() + dLng);
        if (inBox.isEmpty()) {
            return List.of();
        }
        Set<String> onlineDrivers = onlineDriverIds(inBox.stream().map(DriverLocationDO::getDriverId).distinct().toList());
        return inBox.stream()
                .filter(loc -> onlineDrivers.contains(loc.getDriverId()))
                .map(loc -> toDTO(loc, GeoUtil.distanceKm(request.getLat(), request.getLng(), loc.getLat(), loc.getLng())))
                .filter(dto -> dto.getDistanceKm() <= radius)
                .sorted(Comparator.comparingDouble(DriverLocationDTO::getDistanceKm))
                .limit(limit)
                .toList();
    }

    public DriverLocationDTO get(String driverId) {
        DriverLocationDO location = locationMapper.selectById(driverId);
        if (location == null) {
            throw new BizException(ResultCode.NOT_FOUND, "司机位置不存在: " + driverId);
        }
        return toDTO(location, null);
    }

    public List<TrackPointDTO> track(String orderId) {
        return trackMapper.selectByOrder(orderId).stream().map(p -> {
            TrackPointDTO dto = new TrackPointDTO();
            dto.setOrderId(p.getOrderId());
            dto.setSeq(p.getSeq());
            dto.setLat(p.getLat());
            dto.setLng(p.getLng());
            dto.setTs(p.getTs());
            return dto;
        }).toList();
    }

    private Set<String> onlineDriverIds(List<String> candidateDriverIds) {
        return driverFacade.listByIds(candidateDriverIds).orThrow().stream()
                .filter(d -> "ONLINE".equals(d.getStatus()))
                .map(DriverDTO::getId)
                .collect(Collectors.toSet());
    }

    private void requireCoord(Double lat, Double lng) {
        if (lat == null || lng == null || lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            throw new BizException(ResultCode.PARAM_ERROR, "经纬度非法");
        }
    }

    private DriverLocationDTO toDTO(DriverLocationDO location, Double distanceKm) {
        DriverLocationDTO dto = new DriverLocationDTO();
        dto.setDriverId(location.getDriverId());
        dto.setLat(location.getLat());
        dto.setLng(location.getLng());
        dto.setDistanceKm(distanceKm);
        dto.setUpdatedAt(location.getUpdatedAt());
        return dto;
    }
}