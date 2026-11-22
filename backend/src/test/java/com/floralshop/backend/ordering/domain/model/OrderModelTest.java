package com.floralshop.backend.ordering.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

// Totales y consistencia del pedido. Java puro.
class OrderModelTest {

    private final CustomerContact customer = new CustomerContact("Ana", "ana@example.com", "3000000000");

    private OrderLine line(String price, int quantity) {
        return new OrderLine(1L, "Ramo", "Mediano", new BigDecimal(price), quantity, 4, 1);
    }

    private static final Instant CREATED = Instant.parse("2026-12-10T15:00:00Z");

    private Order order(String shippingFee, List<OrderLine> lines) {
        return order(shippingFee, lines, CREATED.plusSeconds(15 * 60), CREATED.plusSeconds(51 * 60));
    }

    private Order order(String shippingFee, List<OrderLine> lines, Instant holdExpiresAt, Instant holdLimitAt) {
        return new Order(null, UUID.randomUUID(), OrderStatus.PENDING_PAYMENT, customer, "Calle 1 # 2-3",
                1L, "Centro", new BigDecimal(shippingFee), 9L, LocalDate.of(2026, 12, 16),
                LocalTime.of(14, 0), LocalTime.of(16, 0), 8, 2, lines, holdExpiresAt, holdLimitAt, null);
    }

    @Test
    void lineTotalIsPriceTimesQuantity() {
        assertThat(line("60000", 3).lineTotal()).isEqualByComparingTo("180000");
    }

    @Test
    void subtotalAddsTheLinesAndTotalAddsShipping() {
        Order order = order("8000", List.of(line("60000", 2), line("90000", 1)));

        assertThat(order.subtotal()).isEqualByComparingTo("210000");
        assertThat(order.total()).isEqualByComparingTo("218000");
    }

    @Test
    void orderWithoutLinesIsRejected() {
        assertThatThrownBy(() -> order("8000", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // La franja puede retenerse justo hasta el tope, pero no más allá.
    @Test
    void holdCanReachTheLimitButNotPassIt() {
        Instant limit = CREATED.plusSeconds(51 * 60);

        assertThat(order("8000", List.of(line("60000", 1)), limit, limit).holdExpiresAt()).isEqualTo(limit);
        assertThatThrownBy(() -> order("8000", List.of(line("60000", 1)), limit.plusSeconds(1), limit))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void holdIsRequired() {
        assertThatThrownBy(() -> order("8000", List.of(line("60000", 1)), null, CREATED))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> order("8000", List.of(line("60000", 1)), CREATED, null))
                .isInstanceOf(NullPointerException.class);
    }

    // Un pedido en un estado y con o sin la marca de "sin franja" (ADR 0016, D.10).
    private Order order(OrderStatus status, Instant noSlotSince) {
        return new Order(1L, UUID.randomUUID(), status, customer, "Calle 1 # 2-3", 1L, "Centro",
                new BigDecimal("8000"), 9L, LocalDate.of(2026, 12, 16), LocalTime.of(14, 0), LocalTime.of(16, 0), 8, 2,
                List.of(line("60000", 1)), CREATED.plusSeconds(15 * 60), CREATED.plusSeconds(51 * 60), noSlotSince);
    }

    // La misma regla que la base (ck_order_no_slot_since).
    @Test
    void anOrderWithoutSlotMustSayWhenItLostIt() {
        assertThatThrownBy(() -> order(OrderStatus.PENDING_PAYMENT_NO_SLOT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, CREATED).noSlotSince()).isEqualTo(CREATED);
    }

    // La marca se conserva como historial cuando el pedido sale de NO_SLOT.
    @Test
    void theMarkStaysAsHistoryInOtherStates() {
        assertThat(order(OrderStatus.PAID_WITHOUT_SLOT, CREATED).noSlotSince()).isEqualTo(CREATED);
        assertThat(order(OrderStatus.CANCELLED, CREATED).noSlotSince()).isEqualTo(CREATED);
    }

    // Solo PENDING_PAYMENT sin la marca conserva la franja (D.10, precisión del 2026-11-20).
    @Test
    void onlyAPendingOrderWithoutTheMarkIsPendingWithSlot() {
        assertThat(order(OrderStatus.PENDING_PAYMENT, null).isPendingWithSlot()).isTrue();
        // Con la marca anotada, el invariante de D.5 está roto: la franja se liberó sin cambiar el estado.
        assertThat(order(OrderStatus.PENDING_PAYMENT, CREATED).isPendingWithSlot()).isFalse();
        assertThat(order(OrderStatus.PENDING_PAYMENT_NO_SLOT, CREATED).isPendingWithSlot()).isFalse();
        // Solo responde sobre pedidos pendientes de pago: los demás estados dan false.
        assertThat(order(OrderStatus.CONFIRMED, null).isPendingWithSlot()).isFalse();
        assertThat(order(OrderStatus.CANCELLED, null).isPendingWithSlot()).isFalse();
        assertThat(order(OrderStatus.PAID_WITHOUT_SLOT, CREATED).isPendingWithSlot()).isFalse();
    }

    @Test
    void lineRejectsQuantityNotGreaterThanZero() {
        assertThatThrownBy(() -> line("60000", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void customerRejectsBlankData() {
        assertThatThrownBy(() -> new CustomerContact("Ana", " ", "3000000000"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}