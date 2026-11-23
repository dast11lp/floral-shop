package com.floralshop.backend.payment.infra.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.floralshop.backend.RowLockHolder;
import com.floralshop.backend.TestcontainersConfiguration;
import com.floralshop.backend.ordering.domain.model.OrderStatus;
import com.floralshop.backend.payment.application.port.out.CancelRequest;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.CheckoutRequest;
import com.floralshop.backend.payment.application.port.out.CheckoutSession;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentGateway;
import com.floralshop.backend.payment.application.service.ResolvePaymentService;
import com.floralshop.backend.payment.application.service.ResolvePaymentService.Result;
import com.floralshop.backend.payment.domain.exception.PaymentGatewayException;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// El coordinador que resuelve un pago cuando su cobro cambia (ADR 0016, D.4; F, "El paso 3", tanda 5), de punta a
// punta contra PostgreSQL real, sin HTTP (F, "Pruebas": "pasarela + referencia del cobro"). Lo único simulado es la
// pasarela, "testpay", que se registra junto a Mercado Pago; Mercado Pago con WireMock ya lo prueba su adaptador.
// Los errores operativos los anota RecordingPaymentIncidents en lugar del log. La espera de los bloqueos se baja a
// 2 s, como en la prueba de la tanda 4.
@SpringBootTest(properties = "payment.resolution.lock-timeout=2s")
@Import({TestcontainersConfiguration.class, ResolvePaymentIntegrationTest.Fakes.class})
class ResolvePaymentIntegrationTest {

    private static final String PROVIDER = "testpay";
    private static final String REFERENCE = "ORDTST01ABC";
    private static final String OTHER_REFERENCE = "ORDTST02DEF";
    private static final Instant NO_SLOT_SINCE = Instant.parse("2026-12-10T15:20:00Z");
    private static final Instant CLOSED_AT = Instant.parse("2026-12-10T15:15:00Z");
    private static final Instant PAID_AT = Instant.parse("2026-12-10T15:05:00Z");

    private static final GatewayStatus APPROVED = GatewayStatus.of(Outcome.APPROVED, "processed", "accredited");
    private static final GatewayStatus UNRECOGNIZED = GatewayStatus.unrecognized("action_required", "waiting_capture");
    private static final CancelResult CANCELLED_OK =
            new CancelResult(CancelResult.Outcome.CANCELLED, "cancel-key", 200, List.of());

    @TestConfiguration
    static class Fakes {

        @Bean
        FakeGateway fakeGateway() {
            return new FakeGateway();
        }

        @Bean
        @Primary
        RecordingPaymentIncidents recordingPaymentIncidents() {
            return new RecordingPaymentIncidents();
        }
    }

    @Autowired
    ResolvePaymentService coordinator;

    @Autowired
    FakeGateway gateway;

    @Autowired
    RecordingPaymentIncidents incidents;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PostgreSQLContainer postgres;

    private long slotId;
    private final List<Long> orders = new ArrayList<>();
    private final List<Long> orphanPayments = new ArrayList<>();

    @BeforeEach
    void setUp() {
        gateway.reset();
        incidents.clear();
        slotId = jdbc.queryForObject("insert into delivery_slot (slot_date, start_time, end_time, capacity, booked) "
                + "values (?, '14:00', '16:00', 4, 3) returning id", Long.class, LocalDate.of(2026, 12, 17));
    }

    @AfterEach
    void clean() {
        for (long order : orders) {
            jdbc.update("delete from payment where order_id = ?", order);
        }
        for (long payment : orphanPayments) {
            jdbc.update("delete from payment where id = ?", payment);
        }
        jdbc.update("delete from order_line");
        jdbc.update("delete from customer_order");
        jdbc.update("delete from delivery_slot where id = ?", slotId);
    }

    // ---- Unos datos ----

    private long insertOrder(OrderStatus status, Instant noSlotSince) {
        long id = jdbc.queryForObject("insert into customer_order (public_code, status, customer_name, "
                        + "customer_email, customer_phone, delivery_address, zone_id, zone_name, shipping_fee, slot_id, "
                        + "slot_date, slot_start, slot_end, crafting_hours, slot_units, subtotal, total, "
                        + "hold_expires_at, hold_limit_at, no_slot_since) values (?, ?, 'Ana', 'ana@example.com', "
                        + "'3000000000', 'Calle 1', 1, 'Centro', 8000, ?, '2026-12-17', '14:00', '16:00', 4, 1, "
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

    private long insertPayment(long orderId, PaymentStatus status, String reference) {
        Instant resolvedAt = switch (status) {
            case PENDING -> null;
            case PAID, REFUNDED -> PAID_AT;
            case FAILED, EXPIRED, CANCELLED -> CLOSED_AT;
        };
        return jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount, "
                        + "provider_reference, resolved_at) values (?, ?, 'CARD', ?, 68000, ?, ?) returning id",
                Long.class, orderId, PROVIDER, status.name(), reference,
                resolvedAt == null ? null : Timestamp.from(resolvedAt));
    }

    private String paymentStatus(long id) {
        return jdbc.queryForObject("select status from payment where id = ?", String.class, id);
    }

    private String providerStatus(long id) {
        return jdbc.queryForObject("select provider_status from payment where id = ?", String.class, id);
    }

    private String orderStatus(long id) {
        return jdbc.queryForObject("select status from customer_order where id = ?", String.class, id);
    }

    private UUID orderCode(long id) {
        return jdbc.queryForObject("select public_code from customer_order where id = ?", UUID.class, id);
    }

    private int paymentsWithReference(String reference) {
        return jdbc.queryForObject("select count(*) from payment where provider_reference = ?", Integer.class,
                reference);
    }

    // ---- D.4, paso 2: la referencia desconocida ----

    // Responde "desconocida", no consulta a la pasarela y no crea ningún pago (F, "Pruebas").
    @Test
    void anUnknownReferenceIsNotQueriedAndCreatesNothing() {
        Result result = coordinator.process(PROVIDER, "ORDTST99ZZZ");

        assertThat(result).isEqualTo(Result.UNKNOWN_REFERENCE);
        assertThat(gateway.queries).hasValue(0);
        assertThat(paymentsWithReference("ORDTST99ZZZ")).isZero();
        assertThat(incidents.calls).containsExactly("unknownReference testpay ORDTST99ZZZ");
    }

    // La pareja pasarela y referencia es la que identifica el cobro: la misma referencia de otra pasarela no es ese.
    @Test
    void theSameReferenceFromAnotherProviderIsUnknown() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);

        Result result = coordinator.process("mercadopago", REFERENCE);

        assertThat(result).isEqualTo(Result.UNKNOWN_REFERENCE);
        assertThat(gateway.queries).hasValue(0);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(incidents.calls).containsExactly("unknownReference mercadopago " + REFERENCE);
    }

    // ---- D.4, paso 3: la pasarela no responde ----

    @Test
    void aGatewayThatDoesNotAnswerChangesNothing() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> {
            throw new PaymentGatewayException("no respondió", null);
        };

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(providerStatus(id)).isNull();
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(gateway.cancels).isEmpty();
        // Decisión 4: el texto seguro que armó el adaptador llega al puerto tal cual.
        assertThat(incidents.calls).containsExactly("gatewayQueryFailed " + id + " " + REFERENCE + " no respondió");
    }

    // ---- Lo normal ----

    @Test
    void anApprovedPendingPaymentConfirmsTheOrder() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> APPROVED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(gateway.queriedReferences).containsExactly(REFERENCE);
        assertThat(paymentStatus(id)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(gateway.cancels).isEmpty();
        // D.4, paso 6 (decisión 5): una línea por el cambio de estado, y nada más.
        assertThat(incidents.calls).containsExactly(
                "paymentStatusChanged " + orderCode(order) + " " + id + " " + REFERENCE
                        + " PENDING PAID CONFIRMED null");
    }

    // El cierre también es un cambio de estado: una línea, con lo que pasó con el pedido (A.16).
    @Test
    void aClosedPendingPaymentIsReportedAsAChange() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT_NO_SLOT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> GatewayStatus.of(Outcome.EXPIRED, "canceled", "expired");

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("EXPIRED");
        assertThat(orderStatus(order)).isEqualTo("CANCELLED");
        assertThat(incidents.calls).containsExactly(
                "paymentStatusChanged " + orderCode(order) + " " + id + " " + REFERENCE
                        + " PENDING EXPIRED null CANCELLED");
    }

    // Un reembolso cambia el pago y no el pedido (A.4).
    @Test
    void aRefundIsReportedAsAChange() {
        long order = insertOrder(OrderStatus.CONFIRMED);
        long id = insertPayment(order, PaymentStatus.PAID, REFERENCE);
        gateway.answer = reference -> GatewayStatus.of(Outcome.REFUNDED, "refunded", "refunded");

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("REFUNDED");
        assertThat(incidents.calls).containsExactly(
                "paymentStatusChanged " + orderCode(order) + " " + id + " " + REFERENCE + " PAID REFUNDED null null");
    }

    // Guardar solo el estado del proveedor no es un cambio de estado: no hay línea (D.4, paso 6).
    @Test
    void anUnchangedResultIsNotReported() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> GatewayStatus.of(Outcome.UNCHANGED, "processing", "in_process");

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(providerStatus(id)).isEqualTo("processing");
        assertThat(incidents.calls).isEmpty();
    }

    // ---- No reconocido: no abre la transacción ----

    // Error operativo con el código público del pedido; no se guarda nada, ni el estado del proveedor. No espera
    // por el pedido ni por el pago bloqueados: no abre la transacción (D.4) y lee sin candado.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PENDING", "PAID"})
    void anUnrecognizedResultIsReportedWithoutWaitingForLocks(PaymentStatus ours) throws Exception {
        long order = insertOrder(ours == PaymentStatus.PAID ? OrderStatus.CONFIRMED : OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, ours, REFERENCE);
        gateway.answer = reference -> UNRECOGNIZED;

        Result result;
        long elapsed;
        try (RowLockHolder orderHolder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofSeconds(3));
             RowLockHolder paymentHolder = RowLockHolder.hold(postgres, "payment", id, Duration.ofSeconds(3))) {
            long start = System.nanoTime();
            result = coordinator.process(PROVIDER, REFERENCE);
            elapsed = System.nanoTime() - start;
        }

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(Duration.ofNanos(elapsed)).isLessThan(Duration.ofMillis(1500));
        assertThat(paymentStatus(id)).isEqualTo(ours.name());
        assertThat(providerStatus(id)).isNull();
        assertThat(incidents.calls).containsExactly(
                "unexpectedGatewayStatus " + orderCode(order) + " " + id + " " + REFERENCE + " " + ours
                        + " UNRECOGNIZED");
    }

    // D.4, tabla: con un intento cerrado o reembolsado, un resultado no reconocido no cambia nada y no se avisa.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"EXPIRED", "CANCELLED", "FAILED", "REFUNDED"})
    void anUnrecognizedResultOfAClosedPaymentIsIgnored(PaymentStatus ours) {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, ours, REFERENCE);
        gateway.answer = reference -> UNRECOGNIZED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo(ours.name());
        assertThat(incidents.calls).isEmpty();
    }

    // El pago guarda el id del pedido sin clave foránea (ADR 0013, punto 2): si el pedido no existe, no hay código
    // público que escribir. Error operativo con el tipo del error, y reintentar.
    @Test
    void anUnrecognizedResultOfAPaymentWithoutOrderIsAFailure() {
        long id = insertPayment(987_654_321L, PaymentStatus.PENDING, REFERENCE);
        orphanPayments.add(id);
        gateway.answer = reference -> UNRECOGNIZED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(incidents.calls).containsExactly(
                "resolutionFailed " + id + " " + REFERENCE + " OrderNotFoundException");
    }

    // ---- La transacción falla: reintentar, sin cambios (decisión 3) ----

    @Test
    void aLockedOrderMeansRetryLaterWithoutChanges() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> APPROVED;

        Result result;
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofSeconds(3))) {
            result = coordinator.process(PROVIDER, REFERENCE);
        }

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(incidents.calls).containsExactly("resolutionBusy " + id + " " + REFERENCE);
    }

    @Test
    void aLockedPaymentMeansRetryLaterWithoutChanges() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.PENDING, REFERENCE);
        gateway.answer = reference -> APPROVED;

        Result result;
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "payment", id, Duration.ofSeconds(3))) {
            result = coordinator.process(PROVIDER, REFERENCE);
        }

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(orderStatus(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(incidents.calls).containsExactly("resolutionBusy " + id + " " + REFERENCE);
    }

    // Dentro de la transacción, el pedido del pago no existe: error operativo y reintentar.
    @Test
    void anApprovalOfAPaymentWithoutOrderIsAFailure() {
        long id = insertPayment(987_654_321L, PaymentStatus.PENDING, REFERENCE);
        orphanPayments.add(id);
        gateway.answer = reference -> APPROVED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(paymentStatus(id)).isEqualTo("PENDING");
        assertThat(incidents.calls).containsExactly(
                "resolutionFailed " + id + " " + REFERENCE + " OrderNotFoundException");
    }

    // D.10: el pedido está inconsistente. No se guardó nada: reintentar, y no se cancela el otro intento.
    @Test
    void anInconsistentOrderMeansRetryLaterAndNoCancellation() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT, NO_SLOT_SINCE);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.RETRY_LATER);
        assertThat(paymentStatus(id)).isEqualTo("EXPIRED");
        assertThat(gateway.cancels).isEmpty();
        assertThat(incidents.calls).containsExactly(
                "orderSlotInconsistent " + orderCode(order) + " " + id + " " + REFERENCE);
    }

    // ---- A.21: la cancelación del otro intento abierto ----

    // Se pide DESPUÉS del commit: cuando la pasarela recibe el pedido, el pago y el pedido ya se ven guardados desde
    // otra conexión. La pide en la pasarela del otro intento, con su referencia, el código del pedido y su id.
    @Test
    void theOtherAttemptIsCancelledAfterTheCommit() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        List<String> seenWhenCancelling = new CopyOnWriteArrayList<>();
        gateway.cancelAnswer = request -> {
            seenWhenCancelling.add(paymentStatus(id) + " " + orderStatus(order));
            return CANCELLED_OK;
        };

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(seenWhenCancelling).containsExactly("PAID CONFIRMED");
        assertThat(gateway.cancels).containsExactly(
                new CancelRequest(OTHER_REFERENCE, orderCode(order).toString(), other));
        // La cancelación no cambia ningún estado: eso solo lo hace la consulta (D.2).
        assertThat(paymentStatus(other)).isEqualTo("PENDING");
        assertThat(incidents.calls).containsExactly(
                "paymentStatusChanged " + orderCode(order) + " " + id + " " + REFERENCE
                        + " EXPIRED PAID CONFIRMED null",
                "lateApproval " + orderCode(order) + " " + id + " " + REFERENCE + " EXPIRED CONFIRMED",
                "otherAttemptCancellation " + orderCode(order) + " " + other + " " + OTHER_REFERENCE + " CANCELLED");
    }

    // Si la cancelación no se confirma, lo guardado queda y la respuesta no cambia; queda la línea con el resultado.
    @ParameterizedTest
    @EnumSource(value = CancelResult.Outcome.class, names = {"UNCONFIRMED", "NOT_CANCELLABLE", "ALREADY_CLOSED"})
    void aCancellationThatDoesNotWorkKeepsWhatWasSaved(CancelResult.Outcome outcome) {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        gateway.cancelAnswer = request -> new CancelResult(outcome, "cancel-key", null, List.of());

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(incidents.calls).last().isEqualTo(
                "otherAttemptCancellation " + orderCode(order) + " " + other + " " + OTHER_REFERENCE + " " + outcome);
    }

    // Una falla que no debería pasar (la pasarela no debería lanzar al cancelar) tampoco deshace nada ni cambia la
    // respuesta: queda la línea sin resultado.
    @Test
    void aCancellationThatThrowsKeepsWhatWasSaved() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        gateway.cancelAnswer = request -> {
            throw new IllegalStateException("falla inesperada");
        };

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(incidents.calls).last().isEqualTo(
                "otherAttemptCancellation " + orderCode(order) + " " + other + " " + OTHER_REFERENCE + " null");
    }

    // Un otro intento sin referencia (D.3) no se puede cancelar: no se llama a la pasarela.
    @Test
    void anOtherAttemptWithoutReferenceIsNotCancelled() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, null);
        gateway.answer = reference -> APPROVED;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(gateway.cancels).isEmpty();
        assertThat(incidents.calls).last().isEqualTo(
                "otherAttemptCannotBeCancelled " + orderCode(order) + " " + other);
    }

    // Un reintento del aviso encuentra el pago PAID y no hace nada: no vuelve a pedir la cancelación (A.21).
    @Test
    void aRepeatedNoticeDoesNotCancelAgain() {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        gateway.cancelAnswer = request -> new CancelResult(CancelResult.Outcome.UNCONFIRMED, "cancel-key", null,
                List.of());

        assertThat(coordinator.process(PROVIDER, REFERENCE)).isEqualTo(Result.PROCESSED);
        assertThat(incidents.calls).filteredOn(call -> call.startsWith("paymentStatusChanged")).hasSize(1);
        incidents.clear();
        assertThat(coordinator.process(PROVIDER, REFERENCE)).isEqualTo(Result.PROCESSED);

        assertThat(gateway.cancels).hasSize(1);
        assertThat(incidents.calls).isEmpty();
    }

    // Opción B (2026-11-23): también con el pedido ya cancelado se pide cancelar el otro intento.
    @Test
    void theOtherAttemptIsCancelledAlsoWhenTheOrderWasCancelled() {
        long order = insertOrder(OrderStatus.CANCELLED);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        long other = insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        gateway.cancelAnswer = request -> CANCELLED_OK;

        Result result = coordinator.process(PROVIDER, REFERENCE);

        assertThat(result).isEqualTo(Result.PROCESSED);
        assertThat(paymentStatus(id)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CANCELLED");
        assertThat(gateway.cancels).hasSize(1);
        assertThat(incidents.calls).containsExactly(
                "paymentStatusChanged " + orderCode(order) + " " + id + " " + REFERENCE
                        + " EXPIRED PAID ORDER_CANCELLED null",
                "lateApproval " + orderCode(order) + " " + id + " " + REFERENCE + " EXPIRED ORDER_CANCELLED",
                "paidOnCancelledOrder " + orderCode(order) + " " + id + " " + REFERENCE,
                "otherAttemptCancellation " + orderCode(order) + " " + other + " " + OTHER_REFERENCE + " CANCELLED");
    }

    // D.4: dos avisos del mismo pago a la vez. Un solo cambio y una sola cancelación. Otro proceso retiene el pedido
    // hasta que los DOS esperan su bloqueo (1,2 s: menos que la espera máxima de 2 s).
    @Test
    void twoNoticesAtOnceCancelOnlyOnce() throws Exception {
        long order = insertOrder(OrderStatus.PENDING_PAYMENT);
        long id = insertPayment(order, PaymentStatus.EXPIRED, REFERENCE);
        insertPayment(order, PaymentStatus.PENDING, OTHER_REFERENCE);
        gateway.answer = reference -> APPROVED;
        gateway.cancelAnswer = request -> CANCELLED_OK;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (RowLockHolder holder = RowLockHolder.hold(postgres, "customer_order", order, Duration.ofMillis(1200))) {
            List<Future<Result>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> coordinator.process(PROVIDER, REFERENCE)));
            }
            assertThat(waitUntilBackendsWaitForALock(2)).isTrue();

            for (Future<Result> result : results) {
                assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(Result.PROCESSED);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(paymentStatus(id)).isEqualTo("PAID");
        assertThat(orderStatus(order)).isEqualTo("CONFIRMED");
        assertThat(gateway.cancels).hasSize(1);
        assertThat(incidents.calls).filteredOn(call -> call.startsWith("lateApproval")).hasSize(1);
        assertThat(incidents.calls).filteredOn(call -> call.startsWith("paymentStatusChanged")).hasSize(1);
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

    // ---- La pasarela simulada ----

    // Contesta lo que diga cada prueba y anota qué le pidieron. Por defecto, una consulta es un error de la prueba.
    static final class FakeGateway implements PaymentGateway {

        final AtomicInteger queries = new AtomicInteger();
        final List<String> queriedReferences = new CopyOnWriteArrayList<>();
        final List<CancelRequest> cancels = new CopyOnWriteArrayList<>();
        volatile Function<String, GatewayStatus> answer;
        volatile Function<CancelRequest, CancelResult> cancelAnswer;

        void reset() {
            queries.set(0);
            queriedReferences.clear();
            cancels.clear();
            answer = reference -> {
                throw new AssertionError("No debía consultar a la pasarela");
            };
            cancelAnswer = request -> {
                throw new AssertionError("No debía cancelar");
            };
        }

        @Override
        public String provider() {
            return PROVIDER;
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public CheckoutSession createCheckout(CheckoutRequest request) {
            throw new UnsupportedOperationException("No se usa en esta prueba");
        }

        @Override
        public GatewayStatus queryStatus(String providerReference) {
            queries.incrementAndGet();
            queriedReferences.add(providerReference);
            return answer.apply(providerReference);
        }

        @Override
        public CancelResult cancelCheckout(CancelRequest request) {
            cancels.add(request);
            return cancelAnswer.apply(request);
        }
    }
}
