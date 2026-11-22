package com.floralshop.backend.ordering.infra.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.ordering.application.service.OrderLockService;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.ordering.application.service.OrderQueryService;
import com.floralshop.backend.ordering.domain.exception.OrderStatusConflictException;
import com.floralshop.backend.ordering.domain.model.Order;
import com.floralshop.backend.ordering.domain.model.OrderStatus;

// El criterio de D.10 y el cierre de A.16 de punta a punta, contra PostgreSQL real (ADR 0016): el pedido se bloquea
// como lo hará el aviso (OrderLockService), se decide y se guarda en la misma transacción. Los pedidos se preparan
// directo en la base: ningún código produce todavía PENDING_PAYMENT_NO_SLOT (PR 3).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderPaymentOutcomeIntegrationTest {

    private static final Instant NO_SLOT_SINCE = Instant.parse("2026-12-10T15:20:00Z");

    @Autowired
    OrderPaymentOutcomeService outcomes;

    @Autowired
    OrderLockService locks;

    @Autowired
    OrderQueryService queries;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    private long slotId;

    @BeforeEach
    void setUp() {
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 16));
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from payment where order_id < 0");
        jdbc.update("delete from order_line");
        jdbc.update("delete from customer_order");
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // Un pedido con una línea, en el estado y con la marca que se pidan. Devuelve su código público.
    private UUID insertOrder(OrderStatus status, Instant noSlotSince) {
        UUID code = UUID.randomUUID();
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at, no_slot_since) values (?, ?, 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-16', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, '2026-12-10T15:15:00Z', '2026-12-10T15:51:00Z', ?) returning id", Long.class,
                code, status.name(), slotId, noSlotSince == null ? null : Timestamp.from(noSlotSince));
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)", id);
        return code;
    }

    private String status(UUID code) {
        return jdbc.queryForObject("select status from customer_order where public_code = ?", String.class, code);
    }

    private Instant noSlotSince(UUID code) {
        Timestamp value = jdbc.queryForObject("select no_slot_since from customer_order where public_code = ?",
                Timestamp.class, code);
        return value == null ? null : value.toInstant();
    }

    private int booked() {
        return jdbc.queryForObject("select booked from delivery_slot where id = ?", Integer.class, slotId);
    }

    private ApprovalOutcome approve(UUID code) {
        return transactions.execute(tx -> outcomes.applyApproval(locks.lockByPublicCode(code)));
    }

    private ClosureOutcome close(UUID code) {
        return transactions.execute(tx -> outcomes.applyClosure(locks.lockByPublicCode(code)));
    }

    // ---- Cada resultado, guardado de verdad ----

    @Test
    void aPendingOrderWithItsSlotIsConfirmedAndKeepsItsSlot() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        assertThat(approve(code)).isEqualTo(ApprovalOutcome.CONFIRMED);

        assertThat(status(code)).isEqualTo("CONFIRMED");
        assertThat(booked()).isEqualTo(3);
    }

    // P15 y D.10: decide la franja, no la retención. Con la retención vencida y la franja todavía asignada
    // (el job aún no la liberó), el pedido se confirma igual.
    @Test
    void aPendingOrderIsConfirmedEvenWithItsHoldExpiredWhileItKeepsItsSlot() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);
        jdbc.update("update customer_order set hold_expires_at = '2020-01-01T00:00:00Z', "
                + "hold_limit_at = '2020-01-01T00:00:00Z' where public_code = ?", code);

        assertThat(approve(code)).isEqualTo(ApprovalOutcome.CONFIRMED);

        assertThat(status(code)).isEqualTo("CONFIRMED");
        assertThat(booked()).isEqualTo(3);
    }

    @Test
    void aPendingOrderWithTheNoSlotMarkIsInconsistentAndNothingChanges() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE);

        assertThat(approve(code)).isEqualTo(ApprovalOutcome.SLOT_INCONSISTENT);

        assertThat(status(code)).isEqualTo("PENDING_PAYMENT");
        assertThat(noSlotSince(code)).isEqualTo(NO_SLOT_SINCE);
        assertThat(booked()).isEqualTo(3);
    }

    @Test
    void anApprovedOrderWithoutSlotIsPaidWithoutSlotAndKeepsItsMark() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE);

        assertThat(approve(code)).isEqualTo(ApprovalOutcome.PAID_WITHOUT_SLOT);

        assertThat(status(code)).isEqualTo("PAID_WITHOUT_SLOT");
        assertThat(noSlotSince(code)).isEqualTo(NO_SLOT_SINCE);
        assertThat(booked()).isEqualTo(3);
    }

    @Test
    void anOrderAlreadyPaidOrCancelledIsReportedAndNotChanged() {
        UUID confirmed = insertOrder(OrderStatus.CONFIRMED, null);
        UUID cancelled = insertOrder(OrderStatus.CANCELLED, null);

        assertThat(approve(confirmed)).isEqualTo(ApprovalOutcome.ALREADY_PAID);
        assertThat(approve(cancelled)).isEqualTo(ApprovalOutcome.ORDER_CANCELLED);

        assertThat(status(confirmed)).isEqualTo("CONFIRMED");
        assertThat(status(cancelled)).isEqualTo("CANCELLED");
    }

    @Test
    void aClosedAttemptCancelsAnOrderWithoutSlotAndKeepsItsMark() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT, NO_SLOT_SINCE);

        assertThat(close(code)).isEqualTo(ClosureOutcome.CANCELLED);

        assertThat(status(code)).isEqualTo("CANCELLED");
        assertThat(noSlotSince(code)).isEqualTo(NO_SLOT_SINCE);
        assertThat(booked()).isEqualTo(3);
    }

    @Test
    void aClosedAttemptDoesNotChangeAPendingOrderWithItsSlot() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);

        assertThat(close(code)).isEqualTo(ClosureOutcome.UNCHANGED);

        assertThat(status(code)).isEqualTo("PENDING_PAYMENT");
    }

    // ---- Nada queda a medias ----

    // El pedido que se pasa ya no es el de la base: el cambio no toca ninguna fila, se lanza el conflicto y la
    // transacción se deshace entera, incluido lo que quien llama había cambiado antes (aquí, un pago a PAID).
    @Test
    void aConflictUndoesTheWholeTransactionIncludingThePayment() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);
        long paymentId = jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount) "
                + "values (-1, 'mercadopago', 'CARD', 'PENDING', 68000) returning id", Long.class);

        assertThatThrownBy(() -> transactions.execute(tx -> {
            Order locked = locks.lockByPublicCode(code);
            jdbc.update("update payment set status = 'PAID' where id = ?", paymentId);
            // Otro cambio dentro de la misma transacción deja desactualizado el pedido que se tenía.
            jdbc.update("update customer_order set status = 'CANCELLED' where public_code = ?", code);
            return outcomes.applyApproval(locked);
        })).isInstanceOf(OrderStatusConflictException.class);

        assertThat(status(code)).isEqualTo("PENDING_PAYMENT");
        assertThat(jdbc.queryForObject("select status from payment where id = ?", String.class, paymentId))
                .isEqualTo("PENDING");
    }

    // Sin una transacción abierta, el cambio no se hace (D.5 y D.7).
    @Test
    void withoutATransactionNothingChanges() {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);
        Order unlocked = queries.getByPublicCode(code);

        assertThatThrownBy(() -> outcomes.applyApproval(unlocked)).isInstanceOf(IllegalTransactionStateException.class);

        assertThat(status(code)).isEqualTo("PENDING_PAYMENT");
    }

    // ---- Dos aprobaciones a la vez (D.7) ----

    // La segunda espera el bloqueo del pedido y lee lo que dejó la primera: un solo CONFIRMED, y la otra informa
    // ALREADY_PAID (A.22). Ninguna decide con un estado viejo.
    @Test
    void twoApprovalsAtTheSameTimeConfirmOnceAndTheOtherSeesItAlreadyPaid() throws Exception {
        UUID code = insertOrder(OrderStatus.PENDING_PAYMENT, null);
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ApprovalOutcome> first = pool.submit(() -> transactions.execute(tx -> {
                Order locked = locks.lockByPublicCode(code);
                firstLocked.countDown();
                ApprovalOutcome outcome = outcomes.applyApproval(locked);
                await(releaseFirst);
                return outcome;
            }));
            assertThat(firstLocked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<ApprovalOutcome> second = pool.submit(() -> approve(code));

            // La segunda está de verdad esperando el bloqueo del pedido: PostgreSQL la muestra en espera de un lock.
            assertThat(waitUntilABackendWaitsForALock()).isTrue();
            assertThat(second.isDone()).isFalse();
            releaseFirst.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(ApprovalOutcome.CONFIRMED);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ApprovalOutcome.ALREADY_PAID);
            assertThat(status(code)).isEqualTo("CONFIRMED");
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    // Hasta 10 s: si alguna sesión de esta base espera un lock de fila (wait_event_type = 'Lock').
    private boolean waitUntilABackendWaitsForALock() throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Integer waiting = jdbc.queryForObject("select count(*) from pg_stat_activity "
                    + "where datname = current_database() and wait_event_type = 'Lock'", Integer.class);
            if (waiting != null && waiting > 0) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("La prueba no soltó la primera transacción a tiempo");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
