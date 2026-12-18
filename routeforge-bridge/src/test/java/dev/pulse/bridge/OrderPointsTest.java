package dev.pulse.bridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OrderPointsTest {

    @Test
    void redeliveredEventMapsToTheSamePoint() throws Exception {
        String json = """
                {"orderId":"3f1c2a9e-8a3b-4b8e-9a51-6c1f0f7a2d11","zone":"tdr1q","lat":12.97,"lon":77.59,"demand":1,
                 "windowStart":"2026-12-17T10:00:00Z","windowEnd":"2026-12-17T11:00:00Z","urgent":false,
                 "createdAt":"2026-12-17T09:41:07.123456Z"}""";
        ObjectMapper m = new ObjectMapper();
        OrderPoints.OrderPoint a = OrderPoints.fromEvent(m.readTree(json));
        OrderPoints.OrderPoint b = OrderPoints.fromEvent(m.readTree(json));
        assertThat(a).isEqualTo(b);
        assertThat(a.series()).isEqualTo("zone_tdr1q");
        long second = java.time.Instant.parse("2026-12-17T09:41:07Z").toEpochMilli();
        assertThat(a.timestamp()).isBetween(second, second + 999);
    }

    @Test
    void differentOrdersInTheSameSecondRarelyCollide() {
        Set<Long> ts = new HashSet<>();
        for (int i = 0; i < 20; i++) ts.add(OrderPoints.of("tdr1q", 1_000_000, UUID.randomUUID()).timestamp());
        assertThat(ts.size()).isGreaterThanOrEqualTo(18);   // 20 orders in one second, one zone: expect ~0.2 collisions
    }
}
