package com.qoder.ride.order.mapper;

import com.qoder.ride.order.dataobject.OrderDO;
import com.qoder.ride.order.dataobject.RatingDO;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 新增查询（R-01 对账游标分页 / R-03 活跃司机集合 / R-10 评价聚合 / R-16 列表上限）在 H2 上的 SQL 验证。 */
class OrderQueryMapperTest {

    private static SqlSessionFactory factory;

    @BeforeAll
    static void setUp() throws Exception {
        UnpooledDataSource ds = new UnpooledDataSource("org.h2.Driver",
                "jdbc:h2:mem:order_query_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        ScriptRunner runner = new ScriptRunner(ds.getConnection());
        runner.setLogWriter(null);
        runner.setStopOnError(true);
        runner.runScript(new InputStreamReader(Resources.getResourceAsStream("schema.sql"), StandardCharsets.UTF_8));
        Configuration cfg = new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(OrderMapper.class);
        cfg.addMapper(IdempotentMapper.class);
        cfg.addMapper(RatingMapper.class);
        factory = new SqlSessionFactoryBuilder().build(cfg);
    }

    private OrderDO order(String id, String passengerId, String driverId, String status,
                          Long actualFee, Long completedAt, Long paidAt, long createdAt) {
        OrderDO o = new OrderDO();
        o.setId(id);
        o.setPassengerId(passengerId);
        o.setPassengerName("测试乘客");
        o.setDriverId(driverId);
        o.setOriginLat(39.9);
        o.setOriginLng(116.4);
        o.setDestLat(39.95);
        o.setDestLng(116.45);
        o.setDistanceKm(6.0);
        o.setEstimateFee(2500L);
        o.setActualFee(actualFee);
        o.setStatus(status);
        o.setRequestId("REQ-" + id);
        o.setServiceType("EXPRESS");
        o.setCompletedAt(completedAt);
        o.setPaidAt(paidAt);
        o.setCreatedAt(createdAt);
        try (SqlSession s = factory.openSession(true)) {
            s.getMapper(OrderMapper.class).insert(o);
        }
        return o;
    }

    private void rating(String orderId, String role, int score, long createdAt) {
        RatingDO r = new RatingDO();
        r.setOrderId(orderId);
        r.setRole(role);
        r.setScore(score);
        r.setComment("c");
        r.setAnonymous(false);
        r.setCreatedAt(createdAt);
        try (SqlSession s = factory.openSession(true)) {
            s.getMapper(RatingMapper.class).insert(r);
        }
    }

    @Test
    void limitQueriesCapRows() {
        order("L1", "LP", "LD", "PAID", 1000L, 10L, 20L, 1L);
        order("L2", "LP", "LD", "PAID", 1000L, 11L, 21L, 2L);
        order("L3", "LP", "LD", "COMPLETED", 1000L, 12L, null, 3L);
        try (SqlSession s = factory.openSession()) {
            OrderMapper m = s.getMapper(OrderMapper.class);
            assertEquals(2, m.selectAllLimit(2).size());
            assertEquals(2, m.selectByPassengerLimit("LP", 2).size());
            assertEquals(2, m.selectByDriverLimit("LD", 2).size());
            assertEquals(1, m.selectByStatusLimit("COMPLETED", 1).size());
            assertEquals(1, m.selectByStatusLimit("PAID", 1).size());
        }
    }

    @Test
    void activeDriverIdsDistinctAndFiltered() {
        order("A1", "AP", "AD1", "ACCEPTED", null, null, null, 1L);
        order("A2", "AP", "AD1", "COMPLETED", 100L, 2L, null, 2L);
        order("A3", "AP", "AD2", "CANCELLED", null, null, null, 3L);
        order("A4", "AP", "AD3", "PAID", 100L, 1L, 2L, 4L);
        order("A5", "AP", "AD4", "DISPATCHING", null, null, null, 5L);
        order("A6", "AP", null, "ACCEPTED", null, null, null, 6L);
        try (SqlSession s = factory.openSession()) {
            List<String> raw = s.getMapper(OrderMapper.class).selectActiveDriverIds();
            Set<String> ids = Set.copyOf(raw);
            assertTrue(ids.contains("AD1"));
            assertFalse(ids.contains("AD2") || ids.contains("AD3") || ids.contains("AD4"));
            assertEquals(raw.size(), ids.size(), "活跃司机 ID 应去重");
        }
    }

    @Test
    void completedReconcileKeysetPaginatesWithinWindow() {
        order("C_OLD", "CP", "CD", "COMPLETED", 100L, 1000L, null, 1L);
        order("C1", "CP", "CD", "COMPLETED", 100L, 5000L, null, 2L);
        order("C2", "CP", "CD", "COMPLETED", 100L, 5000L, null, 3L);
        order("C3", "CP", "CD", "COMPLETED", 100L, 7000L, null, 4L);
        try (SqlSession s = factory.openSession()) {
            OrderMapper m = s.getMapper(OrderMapper.class);
            List<OrderDO> p1 = m.selectCompletedForReconcile(4000L, Long.MIN_VALUE, "", 2);
            assertEquals(List.of("C1", "C2"), p1.stream().map(OrderDO::getId).toList());
            OrderDO last1 = p1.get(1);
            List<OrderDO> p2 = m.selectCompletedForReconcile(4000L, last1.getCompletedAt(), last1.getId(), 2);
            assertEquals(List.of("C3"), p2.stream().map(OrderDO::getId).toList());
            OrderDO last2 = p2.get(0);
            List<OrderDO> p3 = m.selectCompletedForReconcile(4000L, last2.getCompletedAt(), last2.getId(), 2);
            assertTrue(p3.isEmpty());
        }
    }

    @Test
    void paidReconcileKeysetPaginatesWithinWindow() {
        order("P_OLD", "PP", "PD", "PAID", 100L, 1L, 2000L, 1L);
        order("P1", "PP", "PD", "PAID", 100L, 1L, 6000L, 2L);
        order("P2", "PP", "PD", "PAID", 100L, 1L, 8000L, 3L);
        try (SqlSession s = factory.openSession()) {
            OrderMapper m = s.getMapper(OrderMapper.class);
            List<OrderDO> p1 = m.selectPaidForReconcile(5000L, Long.MIN_VALUE, "", 1);
            assertEquals(List.of("P1"), p1.stream().map(OrderDO::getId).toList());
            OrderDO last = p1.get(0);
            List<OrderDO> p2 = m.selectPaidForReconcile(5000L, last.getPaidAt(), last.getId(), 5);
            assertEquals(List.of("P2"), p2.stream().map(OrderDO::getId).toList());
        }
    }

    @Test
    void driverPassengerRatingsJoinFiltersAndLimits() {
        order("R1", "RP", "RD9", "PAID", 100L, 1L, 2L, 1L);
        order("R2", "RP", "RD9", "COMPLETED", 100L, 3L, null, 2L);
        order("R3", "RP", "RD9", "COMPLETED", null, 4L, null, 3L);
        order("R4", "RP", "RD8", "PAID", 100L, 1L, 2L, 4L);
        rating("R1", "passenger", 5, 10L);
        rating("R1", "driver", 4, 11L);
        rating("R2", "passenger", 3, 12L);
        rating("R3", "passenger", 1, 13L);
        rating("R4", "passenger", 2, 14L);
        try (SqlSession s = factory.openSession()) {
            RatingMapper m = s.getMapper(RatingMapper.class);
            List<RatingDO> all = m.selectPassengerRatingsByDriver("RD9", 50);
            assertEquals(Set.of("R1", "R2"), all.stream().map(RatingDO::getOrderId).collect(Collectors.toSet()));
            assertEquals(List.of("R2", "R1"), all.stream().map(RatingDO::getOrderId).toList());
            assertEquals(1, m.selectPassengerRatingsByDriver("RD9", 1).size());
        }
    }
}
