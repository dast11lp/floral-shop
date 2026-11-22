package com.floralshop.backend.ordering.infra.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.ordering.application.port.out.OrderRepositoryPort;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// Las actualizaciones condicionales del estado del pedido contra PostgreSQL real (ADR 0016, D.8 y D.10).
// Los pedidos se preparan directo en la base: ningún código produce todavía PENDING_PAYMENT_NO_SLOT (PR 3).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderStatusUpdatesIntegrationTest {

    private static final Instant HOLD = Instant.parse("2026-12-10T15:15:00Z");
    private static final Instant LIMIT = Instant.parse("2026-12-10T15:51:00Z");
    private static final Instant NO_SLOT_SINCE = Instant.parse("2026-12-10T15:20:00Z");

    @Autowired
    OrderRepositoryPort orders;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    private long slotId;

    // La franja tiene cupos ocupados: ningún cambio de estado de esta prueba debe tocarlos.
    @BeforeEach
    void setUp() {
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 16));
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from order_line");
        jdbc.update("delete from customer_order");
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // Un pedido con una línea, en el estado y con la marca que se pidan.
    private long insertOrder(OrderStatus status, Instant noSlotSince) {
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at, no_slot_since) values (?, ?, 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-16', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, ?, ?, ?) returning id", Long.class,
                UUID.randomUUID(), status.name(), slotId, Timestamp.from(HOLD), Timestamp.from(LIMIT),
                noSlotSince == null ? null : Timestamp.from(noSlotSince));
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)", id);
        return id;
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("select status, hold_expires_at, no_slot_since from customer_order where id = ?", id);
    }

    private static Instant instant(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant();
    }

    private int booked() {
        return jdbc.queryForObject("select booked from delivery_slot where id = ?", Integer.class, slotId);
    }

    private boolean inTransaction(java.util.function.Supplier<Boolean> update) {
        return transactions.execute(status -> update.get());
    }

    // El dominio lee la marca de la base (antes no estaba mapeada).
    @Test
    void theOrderReadsItsNoSlotMark() {
        long withMark = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE);
        long withoutMark = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        assertThat(order(withMark).noSlotSince()).isEqualTo(NO_SLOT_SINCE);
        assertThat(order(withoutMark).noSlotSince()).isNull();
    }

    private Order order(long id) {
        UUID code = jdbc.queryForObject("select public_code from customer_order where id = ?", UUID.class, id);
        return orders.findByPublicCode(code).orElseThrow();
    }

    @Test
    void confirmsAPendingOrderThatKeepsItsSlotAndChangesOnlyTheStatus() {
        long id = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        assertThat(inTransaction(() -> orders.confirmWithSlot(id))).isTrue();

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("CONFIRMED");
        assertThat(instant(row.get("hold_expires_at"))).isEqualTo(HOLD);
        assertThat(row.get("no_slot_since")).isNull();
        assertThat(booked()).isEqualTo(3);
    }

    // D.10: con la marca anotada, la franja ya no es suya. La base tampoco deja confirmar.
    @Test
    void doesNotConfirmAPendingOrderWithTheNoSlotMark() {
        long id = insertOrder(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE);

        assertThat(inTransaction(() -> orders.confirmWithSlot(id))).isFalse();

        assertThat(row(id).get("status")).isEqualTo("PENDING_PAYMENT");
        assertThat(instant(row(id).get("no_slot_since"))).isEqualTo(NO_SLOT_SINCE);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = "PENDING_PAYMENT", mode = EnumSource.Mode.EXCLUDE)
    void confirmsNoOrderThatIsNotPendingPayment(OrderStatus status) {
        long id = insertOrder(status, NO_SLOT_SINCE);

        assertThat(inTransaction(() -> orders.confirmWithSlot(id))).isFalse();

        assertThat(row(id).get("status")).isEqualTo(status.name());
    }

    @Test
    void onlyTheGivenOrderChanges() {
        long id = insertOrder(OrderStatus.PENDING_PAYMENT, null);
        long other = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        inTransaction(() -> orders.confirmWithSlot(id));

        assertThat(row(other).get("status")).isEqualTo("PENDING_PAYMENT");
    }

    // A.3 y A.16: el pedido sin franja sale de ese estado; la marca se conserva como historial (V10).
    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PAID_WITHOUT_SLOT", "CANCELLED"})
    void anOrderWithoutSlotLeavesThatStateKeepingItsMark(OrderStatus target) {
        long id = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE);

        assertThat(inTransaction(() -> orders.changeStatus(id, OrderStatus.PENDING_PAYMENT_NO_SLOT, target))).isTrue();

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo(target.name());
        assertThat(instant(row.get("no_slot_since"))).isEqualTo(NO_SLOT_SINCE);
        assertThat(instant(row.get("hold_expires_at"))).isEqualTo(HOLD);
        assertThat(booked()).isEqualTo(3);
    }

    // D.8: si el pedido ya no está en el estado esperado, no cambia nada.
    @Test
    void doesNotChangeAnOrderThatIsNoLongerInTheExpectedState() {
        long id = insertOrder(OrderStatus.CANCELLED, NO_SLOT_SINCE);

        assertThat(inTransaction(() -> orders.changeStatus(id,
                OrderStatus.PENDING_PAYMENT_NO_SLOT, OrderStatus.PAID_WITHOUT_SLOT))).isFalse();

        assertThat(row(id).get("status")).isEqualTo("CANCELLED");
    }

    // Sin una transacción abierta no hay bloqueo del pedido ni cambio junto con el pago (D.5 y D.7).
    @Test
    void bothUpdatesRequireAnOpenTransaction() {
        long id = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        assertThatThrownBy(() -> orders.confirmWithSlot(id)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> orders.changeStatus(id, OrderStatus.PENDING_PAYMENT, OrderStatus.CANCELLED))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(row(id).get("status")).isEqualTo("PENDING_PAYMENT");
    }
}
