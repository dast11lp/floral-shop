package com.floralshop.backend.payment.infra.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.floralshop.backend.RowLockHolder;
import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ClosureOutcome;
import com.floralshop.backend.ordering.domain.exception.OrderLockTimeoutException;
import com.floralshop.backend.ordering.domain.model.OrderStatus;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentIncidents;
import com.floralshop.backend.payment.application.service.PaymentResolution;
import com.floralshop.backend.payment.application.service.PaymentResolution.OtherAttempt;
import com.floralshop.backend.payment.application.service.PaymentResolutionService;
import com.floralshop.backend.payment.domain.exception.PaymentLockTimeoutException;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// La transacción que resuelve un pago con lo que informó la pasarela (ADR 0016, D.4, tabla de decisión; F, "El paso
// 3", tanda 4), de punta a punta contra PostgreSQL real: el bean de Spring, con su transacción y sus dos bloqueos.
// Cada fila de la tabla: qué queda en el pago y en el pedido, y qué errores operativos escribiría el coordinador
// (reportTo, con un PaymentIncidents que solo anota). Los pedidos y pagos se preparan directo en la base.
// La espera de los bloqueos se baja a 2 s para no alargar la suite; con 5 s ya la prueban los bloqueos por id.
@SpringBootTest(properties = "payment.resolution.lock-timeout=2s")
@Import(TestcontainersConfiguration.class)
class PaymentResolutionIntegrationTest {

    private static final Instant NO_SLOT_SINCE = Instant.parse("2026-12-10T15:20:00Z");
    private static final Instant CLOSED_AT = Instant.parse("2026-12-10T15:15:00Z");
    private static final Instant PAID_AT = Instant.parse("2026-12-10T15:05:00Z");
    private static final String REFERENCE = "ORDTST01ABC";

    private static final GatewayStatus APPROVED = GatewayStatus.of(Outcome.APPROVED, "processed", "accredited");
    private static final GatewayStatus APPROVED_WITH_ANOMALY =
            new GatewayStatus(Outcome.APPROVED, "processed", "accredited", true);
    private static final GatewayStatus EXPIRED = GatewayStatus.of(Outcome.EXPIRED, "canceled", "expired");
    private static final GatewayStatus CANCELLED = GatewayStatus.of(Outcome.CANCELLED, "canceled", "canceled");
    private static final GatewayStatus REFUNDED = GatewayStatus.of(Outcome.REFUNDED, "refunded", "refunded");
    private static final GatewayStatus UNCHANGED = GatewayStatus.of(Outcome.UNCHANGED, "processing", "in_process");

    @Autowired
    PaymentResolutionService resolutions;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PostgreSQLContainer postgres;

    private long slotId;
    private final List<Long> orders = new ArrayList<>();

    @BeforeEach
    void setUp() {
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 16));
    }

    @AfterEach
    void clean() {
        for (long order : orders) {
            jdbc.update("delete from payment where order_id = ?", order);
        }
        jdbc.update("delete from order_line");
        jdbc.update("delete from customer_order");
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // ---- Preparar y leer ----

    // Un pedido con una línea, en el estado y con la marca que se pidan. Devuelve su id.
    private long insertOrder(OrderStatus status, Instant noSlotSince) {
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at, no_slot_since) values (?, ?, 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-16', '14:00', '16:00', 4, 1, "
                        + "60000, 68000, '2026-12-10T15:15:00Z', '2026-12-10T15:51:00Z', ?) returning id", Long.class,
                UUID.randomUUID(), status.name(), slotId, noSlotSince == null ? null : Timestamp.from(noSlotSince));
        jdbc.update("insert into order_line (order_id, variant_id, product_name, variant_name, unit_price, quantity, "
                + "crafting_hours, slot_units, line_total) values (?, 1, 'Ramo', 'Mediano', 60000, 1, 4, 1, 60000)", id);
        orders.add(id);
        return id;
    }

    private long insertOrder(OrderStatus status) {
        return insertOrder(status, status == OrderStatus.PENDING_PAYMENT_NO_SLOT ? NO_SLOT_SINCE : null);
    }

    // Un pago del pedido. Uno cerrado lleva la hora del cierre, y uno PAID o REFUNDED la de su aprobación.
    private long insertPayment(long orderId, PaymentStatus status, String reference) {
        Instant resolvedAt = switch (status) {
            case PENDING -> null;
            case PAID, REFUNDED -> PAID_AT;
            case FAILED, EXPIRED, CANCELLED -> CLOSED_AT;
        };
        return jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount, "
                        + "provider_reference, resolved_at) values (?, 'mercadopago', 'CARD', ?, 68000, ?, ?) returning id",
                Long.class, orderId, status.name(), reference, resolvedAt == null ? null : Timestamp.from(resolvedAt));
    }

    record Row(String status, Instant resolvedAt, String providerStatus, String providerDetail) {
    }

    private Row payment(long id) {
        return jdbc.queryForObject("select status, resolved_at, provider_status, provider_status_detail from payment "
                + "where id = ?", (rs, n) -> new Row(rs.getString(1),
                rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getString(4)), id);
    }

    private String orderStatus(long id) {
        return jdbc.queryForObject("select status from customer_order where id = ?", String.class, id);
    }

    private UUID orderCode(long id) {
        return jdbc.queryForObject("select public_code from customer_order where id = ?", UUID.class, id);
    }

    private int booked() {
        return jdbc.queryForObject("select booked from delivery_slot where id = ?", Integer.class, slotId);
    }

    // Lo que el coordinador escribiría después del commit.
    private static List<String> incidents(PaymentResolution resolution) {
        RecordingIncidents recording = new RecordingIncidents();
        resolution.reportTo(recording);
        return recording.calls;
    }

    // Resuelve y comprueba que resolved_at, si cambió, quedó con la hora del proceso (decisión del 2026-11-22).
    private Instant before;
    private Instant after;

    private PaymentResolution resolve(long paymentId, long orderId, GatewayStatus status) {
        before = Instant.now().minusMillis(1);
        PaymentResolution resolution = resolutions.resolve(paymentId, orderId, status);
        after = Instant.now().plusMillis(1);
        return resolution;
    }

    private void assertProcessedNow(Instant resolvedAt) {
        assertThat(resolvedAt).isBetween(before, after);
    }

    // ---- PENDING + aprobado ----

    @Test
    void aPendingPaymentApprovedIsPaidAndConfirmsTheOrder() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        Row row = payment(id);
        assertThat(row.status()).isEqualTo("PAID");
        assertProcessedNow(row.resolvedAt());
        assertThat(row.providerStatus()).isEqualTo("processed");
        assertThat(row.providerDetail()).isEqualTo("accredited");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(booked()).isEqualTo(3);

        assertThat(resolution.orderCode()).isEqualTo(orderCode(order));
        assertThat(resolution.paymentId()).isEqualTo(id);
        assertThat(resolution.providerReference()).isEqualTo(REFERENCE);
        assertThat(resolution.before()).isEqualTo(PaymentStatus.PENDING);
        assertThat(resolution.after()).isEqualTo(PaymentStatus.PAID);
        assertThat(resolution.approval()).isEqualTo(ApprovalOutcome.CONFIRMED);
        assertThat(resolution.changed()).isTrue();
        assertThat(resolution.retryLater()).isFalse();
        assertThat(resolution.otherAttempt()).isEmpty();
        assertThat(incidents(resolution)).isEmpty();
    }

    @Test
    void anApprovedOrderWithoutSlotIsPaidWithoutSlot() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("PAID_WITHOUT_SLOT");
        assertThat(resolution.approval()).isEqualTo(ApprovalOutcome.PAID_WITHOUT_SLOT);
        assertThat(incidents(resolution)).isEmpty();
    }

    // A.22: el pedido ya estaba pagado por otro pago. Este pago queda PAID igual, y es una alerta.
    @Test
    void aSecondApprovedPaymentIsPaidAndReported() {
        long order = insertOrder(OrderStatus.CONFIRMED);
        insertPayment(order, PaymentStatus.PAID, "ORDTST00FIRST");
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(incidents(resolution))
                .containsExactly("secondPaymentApproved " + orderCode(order) + " " + id + " " + REFERENCE);
    }

    // A.21: el pedido ya estaba cancelado. El pago queda PAID, el pedido sigue cancelado, y es una alerta.
    @Test
    void aPaymentApprovedOnACancelledOrderIsPaidAndReported() {
        long order = insertOrder(OrderStatus.CANCELLED);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CANCELLED");
        assertThat(incidents(resolution))
                .containsExactly("paidOnCancelledOrder " + orderCode(order) + " " + id + " " + REFERENCE);
    }

    // D.10: pendiente de pago con la marca de "sin franja". No se guarda NADA (ni el estado del proveedor), y hay
    // que reintentar.
    @Test
    void anInconsistentOrderSavesNothingAndAsksToRetry() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id)).isEqualTo(new Row("PENDING", null, null, null));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(resolution.retryLater()).isTrue();
        assertThat(resolution.changed()).isFalse();
        assertThat(resolution.after()).isEqualTo(PaymentStatus.PENDING);
        assertThat(resolution.approval()).isEqualTo(ApprovalOutcome.SLOT_INCONSISTENT);
        assertThat(resolution.otherAttempt()).isEmpty();
        assertThat(incidents(resolution))
                .containsExactly("orderSlotInconsistent " + orderCode(order) + " " + id + " " + REFERENCE);
    }

    // A.22: la marca de varias transacciones no cambia la decisión: PAID igual, y una alerta.
    @Test
    void theSeveralTransactionsMarkPaysAndReports() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED_WITH_ANOMALY);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(incidents(resolution))
                .containsExactly("severalApprovedTransactions " + orderCode(order) + " " + id + " " + REFERENCE);
    }

    // Un pago pendiente sin referencia no puede pasar a PAID (la sentencia la exige). El pedido ya se había
    // confirmado en la misma transacción: se deshace todo, y el pedido no queda confirmado sin pago. No pasa con el
    // aviso (busca el pago por su referencia), pero es la protección si alguna vez llega uno así.
    @Test
    void aPendingPaymentWithoutReferenceApprovedUndoesEverything() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, null);

        assertThatThrownBy(() -> resolutions.resolve(id, order, APPROVED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll("pago " + id, "PENDING", "se deshace todo");

        assertThat(payment(id)).isEqualTo(new Row("PENDING", null, null, null));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
    }

    // ---- PENDING + cerrado ----

    // El pedido pendiente con su franja no cambia: lo decide el job al vencer la retención (A.12).
    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = {"EXPIRED", "CANCELLED"})
    void aClosedPendingPaymentIsClosedAndLeavesAPendingOrderAlone(Outcome outcome) {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        GatewayStatus status = outcome == Outcome.EXPIRED ? EXPIRED : CANCELLED;

        PaymentResolution resolution = resolve(id, order, status);

        Row row = payment(id);
        assertThat(row.status()).isEqualTo(outcome.name());
        assertProcessedNow(row.resolvedAt());
        assertThat(row.providerStatus()).isEqualTo("canceled");
        assertThat(row.providerDetail()).isEqualTo(status.providerStatusDetail());
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(booked()).isEqualTo(3);
        assertThat(resolution.after().name()).isEqualTo(outcome.name());
        assertThat(resolution.closure()).isEqualTo(ClosureOutcome.UNCHANGED);
        assertThat(resolution.changed()).isTrue();
        assertThat(incidents(resolution)).isEmpty();
    }

    // A.16: un pedido sin franja se cancela.
    @Test
    void aClosedPaymentCancelsAnOrderWithoutSlot() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, CANCELLED);

        assertThat(payment(id).status()).isEqualTo("CANCELLED");
        assertThat(orderStatus(order)).isEqualTo("CANCELLED");
        assertThat(resolution.closure()).isEqualTo(ClosureOutcome.CANCELLED);
        assertThat(incidents(resolution)).isEmpty();
    }

    // Un segundo intento de un pedido ya pagado (tras A.21): solo se cierra ese pago.
    @Test
    void aClosedSecondAttemptOfAPaidOrderOnlyClosesThePayment() {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        resolve(id, order, EXPIRED);

        assertThat(payment(id).status()).isEqualTo("EXPIRED");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
    }

    // ---- PENDING + sin cambio / reembolsado ----

    @Test
    void anUnchangedPendingPaymentOnlySavesTheProviderStatus() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, UNCHANGED);

        assertThat(payment(id)).isEqualTo(new Row("PENDING", null, "processing", "in_process"));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(resolution.changed()).isFalse();
        assertThat(incidents(resolution)).isEmpty();
    }

    // Provisional hasta P9: no cambia nada, ni el estado del proveedor, y es una alerta.
    @Test
    void aRefundOfAPendingPaymentChangesNothingAndIsReported() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        PaymentResolution resolution = resolve(id, order, REFUNDED);

        assertThat(payment(id)).isEqualTo(new Row("PENDING", null, null, null));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(resolution.changed()).isFalse();
        assertThat(incidents(resolution)).containsExactly("unexpectedGatewayStatus " + orderCode(order) + " " + id
                + " " + REFERENCE + " PENDING REFUNDED");
    }

    // ---- Intento cerrado + aprobado (A.21) ----

    // resolved_at pasa a la hora del proceso y reemplaza la del cierre; queda un aviso con el estado anterior.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"EXPIRED", "CANCELLED", "FAILED"})
    void aClosedAttemptApprovedLaterIsPaidAndLeavesANote(PaymentStatus closed) {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, closed, REFERENCE);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        Row row = payment(id);
        assertThat(row.status()).isEqualTo("PAID");
        assertProcessedNow(row.resolvedAt());
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(resolution.before()).isEqualTo(closed);
        assertThat(resolution.changed()).isTrue();
        assertThat(resolution.otherAttempt()).isEmpty();
        assertThat(incidents(resolution)).containsExactly("lateApproval " + orderCode(order) + " " + id + " "
                + REFERENCE + " " + closed + " CONFIRMED");
    }

    // Otro intento sigue abierto: sale en el resultado, para cancelarlo después del commit. Aquí no se toca.
    @Test
    void aLateApprovalReturnsTheOtherOpenAttempt() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, "ORDTST02DEF");

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(resolution.otherAttempt()).contains(new OtherAttempt(other, "ORDTST02DEF"));
        assertThat(resolution.otherAttempt().orElseThrow().hasReference()).isTrue();
        assertThat(payment(other)).isEqualTo(new Row("PENDING", null, null, null));
    }

    // Sin referencia todavía (D.3): sale igual, y se ve que no se puede cancelar.
    @Test
    void anOtherOpenAttemptWithoutReferenceIsReturnedToo() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.CANCELLED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, null);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(resolution.otherAttempt()).contains(new OtherAttempt(other, null));
        assertThat(resolution.otherAttempt().orElseThrow().hasReference()).isFalse();
    }

    // La tabla de A.21: la aprobación tardía en cada estado del pedido, con otro intento abierto. El pago siempre
    // queda PAID; el pedido, según D.10; los avisos, según el caso. El otro intento sale para cancelarlo en TODOS los
    // casos, también con el pedido ya pagado o cancelado (decisión del 2026-11-23, opción B), y aquí no se toca.
    @ParameterizedTest
    @CsvSource({
            "PENDING_PAYMENT,         CONFIRMED,         CONFIRMED,         ",
            "PENDING_PAYMENT_NO_SLOT, PAID_WITHOUT_SLOT, PAID_WITHOUT_SLOT, ",
            "CONFIRMED,               CONFIRMED,         ALREADY_PAID,      secondPaymentApproved",
            "PAID_WITHOUT_SLOT,       PAID_WITHOUT_SLOT, ALREADY_PAID,      secondPaymentApproved",
            "CANCELLED,               CANCELLED,         ORDER_CANCELLED,   paidOnCancelledOrder"})
    void aLateApprovalFollowsTheA21TableAndAlwaysReturnsTheOpenAttempt(OrderStatus orderBefore,
                                                                        OrderStatus orderAfter,
                                                                        ApprovalOutcome approval,
                                                                        String alert) {
        long order = insertOrder(orderBefore);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, "ORDTST02DEF");
        UUID code = orderCode(order);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo(orderAfter.name());
        assertThat(resolution.approval()).isEqualTo(approval);
        assertThat(resolution.otherAttempt()).contains(new OtherAttempt(other, "ORDTST02DEF"));
        assertThat(payment(other)).isEqualTo(new Row("PENDING", null, null, null));
        List<String> expected = new ArrayList<>();
        expected.add("lateApproval " + code + " " + id + " " + REFERENCE + " EXPIRED " + approval);
        if (alert != null) {
            expected.add(alert + " " + code + " " + id + " " + REFERENCE);
        }
        assertThat(incidents(resolution)).containsExactlyElementsOf(expected);
    }

    // Varios avisos a la vez, en el orden en que se escriben.
    @Test
    void aLateApprovalOnACancelledOrderWithTheMarkReportsEverything() {
        long order = insertOrder(OrderStatus.CANCELLED);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        UUID code = orderCode(order);

        PaymentResolution resolution = resolve(id, order, APPROVED_WITH_ANOMALY);

        assertThat(payment(id).status()).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CANCELLED");
        assertThat(incidents(resolution)).containsExactly(
                "lateApproval " + code + " " + id + " " + REFERENCE + " EXPIRED ORDER_CANCELLED",
                "paidOnCancelledOrder " + code + " " + id + " " + REFERENCE,
                "severalApprovedTransactions " + code + " " + id + " " + REFERENCE);
    }

    // Un FAILED sin referencia nunca creó el cobro: nadie pudo pagarlo. Nada.
    @Test
    void aFailedAttemptWithoutReferenceIsNeverPaid() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.FAILED, null);

        PaymentResolution resolution = resolve(id, order, APPROVED);

        assertThat(payment(id)).isEqualTo(new Row("FAILED", CLOSED_AT, null, null));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(resolution.changed()).isFalse();
        assertThat(incidents(resolution)).isEmpty();
    }

    // Un intento cerrado con cualquier otro resultado: nada, ni el estado del proveedor.
    @ParameterizedTest
    @CsvSource({"EXPIRED,EXPIRED", "EXPIRED,CANCELLED", "EXPIRED,REFUNDED", "EXPIRED,UNCHANGED",
            "CANCELLED,EXPIRED", "CANCELLED,CANCELLED", "CANCELLED,REFUNDED", "CANCELLED,UNCHANGED",
            "FAILED,EXPIRED", "FAILED,CANCELLED", "FAILED,REFUNDED", "FAILED,UNCHANGED"})
    void aClosedAttemptWithAnyOtherResultChangesNothing(PaymentStatus closed, Outcome outcome) {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, closed, REFERENCE);

        PaymentResolution resolution = resolve(id, order, known(outcome));

        assertThat(payment(id)).isEqualTo(new Row(closed.name(), CLOSED_AT, null, null));
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(resolution.changed()).isFalse();
        assertThat(incidents(resolution)).isEmpty();
    }

    // ---- PAID ----

    // A.4: REFUNDED, el pedido no cambia y resolved_at tampoco.
    @Test
    void aPaidPaymentRefundedIsRefundedAndKeepsItsResolvedAt() {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.PAID, REFERENCE);

        PaymentResolution resolution = resolve(id, order, REFUNDED);

        assertThat(payment(id)).isEqualTo(new Row("REFUNDED", PAID_AT, "refunded", "refunded"));
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(resolution.changed()).isTrue();
        assertThat(resolution.after()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(incidents(resolution)).isEmpty();
    }

    // Un aviso repetido, o sin novedad: nada.
    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = {"APPROVED", "UNCHANGED"})
    void aPaidPaymentApprovedAgainOrUnchangedChangesNothing(Outcome outcome) {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.PAID, REFERENCE);

        PaymentResolution resolution = resolve(id, order, known(outcome));

        assertThat(payment(id)).isEqualTo(new Row("PAID", PAID_AT, null, null));
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(resolution.changed()).isFalse();
        assertThat(resolution.otherAttempt()).isEmpty();
        assertThat(incidents(resolution)).isEmpty();
    }

    // Una order aprobada no debería pasar a cerrada: nada, y una alerta.
    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = {"EXPIRED", "CANCELLED"})
    void aPaidPaymentThatTheGatewayClosedChangesNothingAndIsReported(Outcome outcome) {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.PAID, REFERENCE);

        PaymentResolution resolution = resolve(id, order, known(outcome));

        assertThat(payment(id)).isEqualTo(new Row("PAID", PAID_AT, null, null));
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(incidents(resolution)).containsExactly("unexpectedGatewayStatus " + orderCode(order) + " " + id
                + " " + REFERENCE + " PAID " + outcome);
    }

    // ---- REFUNDED ----

    @ParameterizedTest
    @EnumSource(value = Outcome.class, names = "UNRECOGNIZED", mode = EnumSource.Mode.EXCLUDE)
    void aRefundedPaymentNeverChanges(Outcome outcome) {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.REFUNDED, REFERENCE);

        PaymentResolution resolution = resolve(id, order, known(outcome));

        assertThat(payment(id)).isEqualTo(new Row("REFUNDED", PAID_AT, null, null));
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(resolution.changed()).isFalse();
        assertThat(incidents(resolution)).isEmpty();
    }

    // ---- Lo que no debe llegar ----

    // Un resultado no reconocido falla antes de bloquear nada: aunque otro proceso tenga el pedido, no espera.
    @Test
    void anUnrecognizedResultFailsBeforeLockingAnything() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        try (RowLockHolder holder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofSeconds(2))) {
            long start = System.nanoTime();
            assertThatThrownBy(() -> resolutions.resolve(id, order,
                    GatewayStatus.unrecognized("processed", "partially_refunded")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1000));
        }
        assertThat(payment(id)).isEqualTo(new Row("PENDING", null, null, null));
    }

    @Test
    void aPaymentOfAnotherOrderChangesNothing() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long otherOrder = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        assertThatThrownBy(() -> resolutions.resolve(id, otherOrder, APPROVED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll("pago " + id, "pedido " + otherOrder);

        assertThat(payment(id).status()).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(orderStatus(otherOrder)).isEqualTo("PENDING_PAYMENT");
    }

    @Test
    void anUnknownPaymentFails() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);

        assertThatThrownBy(() -> resolutions.resolve(-1, order, APPROVED))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No existe el pago -1");

        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
    }

    // ---- Bloqueos y procesos a la vez ----

    // Otro proceso tiene el pedido más que la espera máxima: no se cambia nada.
    @Test
    void ifTheOrderStaysLockedNothingChanges() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        try (RowLockHolder holder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> resolutions.resolve(id, order, APPROVED))
                    .isInstanceOf(OrderLockTimeoutException.class);
        }

        assertThat(payment(id).status()).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
    }

    // El pedido se consiguió, pero otro proceso tiene el pago: se deshace todo, y el pedido no queda confirmado.
    @Test
    void ifThePaymentStaysLockedNothingChanges() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        try (RowLockHolder holder = RowLockHolder.hold(postgres, "payment", id, Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> resolutions.resolve(id, order, APPROVED))
                    .isInstanceOf(PaymentLockTimeoutException.class);
        }

        assertThat(payment(id).status()).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
    }

    // El coordinador encontró el pago PENDING. Mientras el aviso espera el pedido, otro proceso (el job) lo cierra
    // como EXPIRED. Al conseguir los bloqueos, el aviso decide con lo que hay ahora: es una aprobación tardía
    // (A.21), no la aprobación de un pendiente.
    @Test
    void anotherProcessChangesThePaymentWhileTheResolutionWaitsForTheOrder() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> job = pool.submit(() -> {
                try (Connection connection = connect()) {
                    connection.setAutoCommit(false);
                    execute(connection, "select id from customer_order where id = ? for update", order);
                    locked.countDown();
                    await(release);
                    try (PreparedStatement close = connection.prepareStatement("update payment set "
                            + "status = 'EXPIRED', resolved_at = ? where id = ?")) {
                        close.setTimestamp(1, Timestamp.from(CLOSED_AT));
                        close.setLong(2, id);
                        close.executeUpdate();
                    }
                    connection.commit();
                }
                return null;
            });
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<PaymentResolution> notice = pool.submit(() -> resolutions.resolve(id, order, APPROVED));

            // El aviso está de verdad esperando el pedido.
            assertThat(waitUntilABackendWaitsForALock()).isTrue();
            assertThat(notice.isDone()).isFalse();
            release.countDown();
            job.get(10, TimeUnit.SECONDS);

            PaymentResolution resolution = notice.get(10, TimeUnit.SECONDS);
            assertThat(resolution.before()).isEqualTo(PaymentStatus.EXPIRED);
            assertThat(resolution.after()).isEqualTo(PaymentStatus.PAID);
            assertThat(incidents(resolution)).containsExactly("lateApproval " + orderCode(order) + " " + id + " "
                    + REFERENCE + " EXPIRED CONFIRMED");
            assertThat(payment(id).status()).isEqualTo("PAID");
            assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // D.4: dos avisos del mismo pago a la vez. Un solo cambio; el otro ve el pago ya PAID y no hace nada.
    // Para que de verdad vayan a la vez, otro proceso retiene el pedido hasta que los DOS avisos están esperando su
    // bloqueo; al soltarlo, uno pasa y el otro espera a que termine. (1,2 s: menos que la espera máxima de 2 s.)
    @Test
    void twoResolutionsOfTheSamePaymentChangeItOnce() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofMillis(1200))) {
            List<Future<PaymentResolution>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> resolutions.resolve(id, order, APPROVED)));
            }
            assertThat(waitUntilBackendsWaitForALock(2)).isTrue();

            List<PaymentResolution> resolved = new ArrayList<>();
            for (Future<PaymentResolution> result : results) {
                resolved.add(result.get(20, TimeUnit.SECONDS));
            }

            assertThat(resolved).filteredOn(PaymentResolution::changed).hasSize(1);
            PaymentResolution repeated = resolved.stream().filter(r -> !r.changed()).findFirst().orElseThrow();
            assertThat(repeated.before()).isEqualTo(PaymentStatus.PAID);
            assertThat(incidents(repeated)).isEmpty();
            assertThat(payment(id).status()).isEqualTo("PAID");
            assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- Ayudas ----

    private static GatewayStatus known(Outcome outcome) {
        return switch (outcome) {
            case APPROVED -> APPROVED;
            case EXPIRED -> EXPIRED;
            case CANCELLED -> CANCELLED;
            case REFUNDED -> REFUNDED;
            case UNCHANGED -> UNCHANGED;
            case UNRECOGNIZED -> throw new IllegalArgumentException("No es un resultado conocido");
        };
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static void execute(Connection connection, String sql, long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.executeQuery().close();
        }
    }

    // Hasta 10 s: si alguna sesión de esta base espera un lock de fila (wait_event_type = 'Lock').
    private boolean waitUntilABackendWaitsForALock() throws InterruptedException {
        return waitUntilBackendsWaitForALock(1);
    }

    // Hasta 10 s: si al menos `sessions` sesiones de esta base esperan un lock a la vez. Consulta cada 20 ms.
    private boolean waitUntilBackendsWaitForALock(int sessions) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            Integer waiting = jdbc.queryForObject("select count(*) from pg_stat_activity "
                    + "where datname = current_database() and wait_event_type = 'Lock'", Integer.class);
            if (waiting != null && waiting >= sessions) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("La prueba no soltó a tiempo");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    // Un PaymentIncidents que solo anota cada llamada, con sus datos, en el orden en que llegan.
    static final class RecordingIncidents implements PaymentIncidents {

        final List<String> calls = new ArrayList<>();

        @Override
        public void orderSlotInconsistent(UUID orderCode, long paymentId, String providerReference) {
            calls.add("orderSlotInconsistent " + orderCode + " " + paymentId + " " + providerReference);
        }

        @Override
        public void paidOnCancelledOrder(UUID orderCode, long paymentId, String providerReference) {
            calls.add("paidOnCancelledOrder " + orderCode + " " + paymentId + " " + providerReference);
        }

        @Override
        public void secondPaymentApproved(UUID orderCode, long paymentId, String providerReference) {
            calls.add("secondPaymentApproved " + orderCode + " " + paymentId + " " + providerReference);
        }

        @Override
        public void severalApprovedTransactions(UUID orderCode, long paymentId, String providerReference) {
            calls.add("severalApprovedTransactions " + orderCode + " " + paymentId + " " + providerReference);
        }

        @Override
        public void unexpectedGatewayStatus(UUID orderCode, long paymentId, String providerReference,
                                            PaymentStatus ours, GatewayStatus received) {
            calls.add("unexpectedGatewayStatus " + orderCode + " " + paymentId + " " + providerReference + " " + ours
                    + " " + received.outcome());
        }

        @Override
        public void lateApproval(UUID orderCode, long paymentId, String providerReference, PaymentStatus previous,
                                 ApprovalOutcome orderOutcome) {
            calls.add("lateApproval " + orderCode + " " + paymentId + " " + providerReference + " " + previous + " "
                    + orderOutcome);
        }

        @Override
        public void otherAttemptCancellation(UUID orderCode, long otherPaymentId, String otherProviderReference,
                                             CancelResult result) {
            calls.add("otherAttemptCancellation " + otherPaymentId);
        }

        @Override
        public void otherAttemptCannotBeCancelled(UUID orderCode, long otherPaymentId) {
            calls.add("otherAttemptCannotBeCancelled " + otherPaymentId);
        }
    }
}
