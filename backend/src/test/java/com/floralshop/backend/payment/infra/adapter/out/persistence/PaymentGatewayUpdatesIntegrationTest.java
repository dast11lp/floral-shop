package com.floralshop.backend.payment.infra.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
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
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.application.port.out.PaymentRepositoryPort;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Los cambios del pago con lo que informó la pasarela (ADR 0016, D.4, tabla de decisión; D.8; parte 2, paso 3,
// tanda 2), contra PostgreSQL real. Cada operación: cambia cuando el pago está como se espera, no toca nada si no,
// y rechaza un resultado que no le corresponde, sobre todo UNRECOGNIZED, que nunca se guarda.
// Los pagos se preparan con un order_id negativo: no hay clave foránea hacia los pedidos (ADR 0013, punto 2).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PaymentGatewayUpdatesIntegrationTest {

    private static final Instant CLOSED_AT = Instant.parse("2026-12-10T15:15:00Z");
    private static final Instant NOW = Instant.parse("2026-12-10T15:40:00Z");

    private static final GatewayStatus APPROVED = GatewayStatus.of(Outcome.APPROVED, "processed", "accredited");
    private static final GatewayStatus EXPIRED = GatewayStatus.of(Outcome.EXPIRED, "canceled", "expired");
    private static final GatewayStatus CANCELLED = GatewayStatus.of(Outcome.CANCELLED, "canceled", "canceled");
    private static final GatewayStatus REFUNDED = GatewayStatus.of(Outcome.REFUNDED, "refunded", "refunded");
    private static final GatewayStatus UNCHANGED = GatewayStatus.of(Outcome.UNCHANGED, "processing", "in_process");
    // Lo que llega tal cual: incluso con caracteres que no cumplen el formato. Nunca debe llegar a la base.
    private static final GatewayStatus UNRECOGNIZED = GatewayStatus.unrecognized("Weird\u0000", "x");

    private static final List<GatewayStatus> EVERY_OUTCOME =
            List.of(APPROVED, EXPIRED, CANCELLED, REFUNDED, UNCHANGED, UNRECOGNIZED);

    @Autowired
    PaymentRepositoryPort payments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    private int nextReference;

    @AfterEach
    void clean() {
        jdbc.update("delete from payment where order_id < 0");
    }

    // Lo que importa de la fila, para comparar antes y después.
    record Row(String status, String reason, Instant resolvedAt, String providerStatus, String providerDetail) {
    }

    private Row row(long id) {
        return jdbc.queryForObject("select status, status_reason, resolved_at, provider_status, provider_status_detail "
                + "from payment where id = ?", (rs, n) -> new Row(rs.getString(1), rs.getString(2),
                rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(), rs.getString(4),
                rs.getString(5)), id);
    }

    // Un pago con referencia, en el estado pedido, con un estado del proveedor anterior. Los cerrados tienen la hora
    // del cierre; el FAILED, además, su motivo. Cada pago con su propio pedido: un pedido no puede tener dos pagos
    // pendientes (V8).
    private long payment(PaymentStatus status) {
        return insert(status, "ORD-UPD-" + (nextReference + 1));
    }

    private long paymentWithoutReference(PaymentStatus status) {
        return insert(status, null);
    }

    private long insert(PaymentStatus status, String reference) {
        nextReference++;
        boolean closed = status != PaymentStatus.PENDING;
        return jdbc.queryForObject("insert into payment (order_id, provider, method, status, amount, "
                        + "provider_reference, status_reason, resolved_at, provider_status, provider_status_detail) "
                        + "values (?, 'mercadopago', 'CARD', ?, 68000, ?, ?, ?, 'created', null) returning id",
                Long.class, -1000L - nextReference, status.name(), reference, status == PaymentStatus.FAILED ? "GATEWAY_REJECTED" : null,
                closed ? Timestamp.from(CLOSED_AT) : null);
    }

    private <T> T inTransaction(Function<PaymentRepositoryPort, T> action) {
        return transactions.execute(tx -> action.apply(payments));
    }

    // Si la operación cambió el pago, en su propia transacción.
    private boolean changed(Function<PaymentRepositoryPort, Boolean> operation) {
        return inTransaction(operation);
    }

    // --- A PAID ---

    @Test
    void aPendingPaymentBecomesPaidWithTheProviderStatusAndTheTime() {
        long id = payment(PaymentStatus.PENDING);

        assertThat(changed(p -> p.markPaidIf(id, PaymentStatus.PENDING, APPROVED, NOW))).isTrue();

        assertThat(row(id)).isEqualTo(new Row("PAID", null, NOW, "processed", "accredited"));
    }

    // A.21: un intento cerrado que la pasarela aprobó después. La hora pasa a la de la aprobación (decisión del
    // 2026-11-22) y el motivo de un FAILED se borra.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"EXPIRED", "CANCELLED", "FAILED"})
    void aClosedAttemptWithReferenceBecomesPaidAtTheTimeOfTheApproval(PaymentStatus closed) {
        long id = payment(closed);

        assertThat(changed(p -> p.markPaidIf(id, closed, APPROVED, NOW))).isTrue();

        assertThat(row(id)).isEqualTo(new Row("PAID", null, NOW, "processed", "accredited"));
    }

    // A.21: un FAILED sin referencia nunca pasa a PAID. Lo revisa la propia sentencia.
    @Test
    void aFailedAttemptWithoutReferenceDoesNotBecomePaid() {
        long id = paymentWithoutReference(PaymentStatus.FAILED);
        Row before = row(id);

        assertThat(changed(p -> p.markPaidIf(id, PaymentStatus.FAILED, APPROVED, NOW))).isFalse();

        assertThat(row(id)).isEqualTo(before);
    }

    // La marca de A.22 no cambia la decisión: el pago queda PAID igual.
    @Test
    void theMarkOfSeveralApprovedTransactionsStillPays() {
        long id = payment(PaymentStatus.PENDING);
        GatewayStatus withMark = new GatewayStatus(Outcome.APPROVED, "processed", "accredited", true);

        assertThat(changed(p -> p.markPaidIf(id, PaymentStatus.PENDING, withMark, NOW))).isTrue();

        assertThat(row(id).status()).isEqualTo("PAID");
    }

    // Si el pago ya no está en el estado esperado (otro proceso lo cambió), no se toca.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"EXPIRED", "CANCELLED", "FAILED", "PAID", "REFUNDED"})
    void ifThePaymentIsNoLongerPendingItIsNotPaid(PaymentStatus actual) {
        long id = payment(actual);
        Row before = row(id);

        assertThat(changed(p -> p.markPaidIf(id, PaymentStatus.PENDING, APPROVED, NOW))).isFalse();

        assertThat(row(id)).isEqualTo(before);
    }

    // PAID → PAID y REFUNDED → PAID no existen (sección B): es un error de quien llama.
    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PAID", "REFUNDED"})
    void expectingAStateThatCannotBecomePaidIsAnError(PaymentStatus expected) {
        long id = payment(expected);
        Row before = row(id);

        assertThatThrownBy(() -> inTransaction(p -> p.markPaidIf(id, expected, APPROVED, NOW)))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Un pago " + expected + " no puede pasar a PAID");
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void onlyAnApprovalPays() {
        assertRejectsAllBut(Set.of(Outcome.APPROVED), PaymentStatus.PENDING,
                (id, status) -> p -> p.markPaidIf(id, PaymentStatus.PENDING, status, NOW));
    }

    // --- A EXPIRED o CANCELLED ---

    // El estado sale del resultado: quien llama no lo elige.
    @Test
    void aPendingPaymentIsClosedAsExpiredOrCancelledAccordingToTheOutcome() {
        long expired = payment(PaymentStatus.PENDING);
        long cancelled = payment(PaymentStatus.PENDING);

        assertThat(changed(p -> p.closeIfPending(expired, EXPIRED, NOW))).isTrue();
        assertThat(changed(p -> p.closeIfPending(cancelled, CANCELLED, NOW))).isTrue();

        assertThat(row(expired)).isEqualTo(new Row("EXPIRED", null, NOW, "canceled", "expired"));
        assertThat(row(cancelled)).isEqualTo(new Row("CANCELLED", null, NOW, "canceled", "canceled"));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "PENDING", mode = EnumSource.Mode.EXCLUDE)
    void onlyAPendingPaymentIsClosed(PaymentStatus actual) {
        long id = payment(actual);
        Row before = row(id);

        assertThat(changed(p -> p.closeIfPending(id, EXPIRED, NOW))).isFalse();

        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void onlyAClosedOutcomeCloses() {
        assertRejectsAllBut(Set.of(Outcome.EXPIRED, Outcome.CANCELLED), PaymentStatus.PENDING,
                (id, status) -> p -> p.closeIfPending(id, status, NOW));
    }

    // --- A REFUNDED ---

    // A.4: la hora de resolución no cambia con el reembolso.
    @Test
    void aPaidPaymentIsRefundedKeepingItsResolutionTime() {
        long id = payment(PaymentStatus.PAID);

        assertThat(changed(p -> p.markRefundedIfPaid(id, REFUNDED))).isTrue();

        assertThat(row(id)).isEqualTo(new Row("REFUNDED", null, CLOSED_AT, "refunded", "refunded"));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "PAID", mode = EnumSource.Mode.EXCLUDE)
    void onlyAPaidPaymentIsRefunded(PaymentStatus actual) {
        long id = payment(actual);
        Row before = row(id);

        assertThat(changed(p -> p.markRefundedIfPaid(id, REFUNDED))).isFalse();

        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void onlyARefundRefunds() {
        assertRejectsAllBut(Set.of(Outcome.REFUNDED), PaymentStatus.PAID,
                (id, status) -> p -> p.markRefundedIfPaid(id, status));
    }

    // --- Solo el estado del proveedor ---

    @Test
    void aPendingPaymentKeepsItsStateAndSavesTheProviderStatus() {
        long id = payment(PaymentStatus.PENDING);

        assertThat(changed(p -> p.recordProviderStatusIfPending(id, UNCHANGED))).isTrue();

        assertThat(row(id)).isEqualTo(new Row("PENDING", null, null, "processing", "in_process"));
    }

    // Se guarda el último estado tal cual: si llega sin detalle (una order recién creada, ADR 0016, H), el detalle
    // anterior no se queda.
    @Test
    void aStatusWithoutDetailReplacesThePreviousDetail() {
        long id = payment(PaymentStatus.PENDING);
        inTransaction(p -> p.recordProviderStatusIfPending(id, UNCHANGED));

        assertThat(changed(p -> p.recordProviderStatusIfPending(id,
                GatewayStatus.of(Outcome.UNCHANGED, "created", null)))).isTrue();

        assertThat(row(id)).isEqualTo(new Row("PENDING", null, null, "created", null));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "PENDING", mode = EnumSource.Mode.EXCLUDE)
    void onlyAPendingPaymentSavesTheProviderStatus(PaymentStatus actual) {
        long id = payment(actual);
        Row before = row(id);

        assertThat(changed(p -> p.recordProviderStatusIfPending(id, UNCHANGED))).isFalse();

        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void onlyAnUnchangedOutcomeSavesTheProviderStatus() {
        assertRejectsAllBut(Set.of(Outcome.UNCHANGED), PaymentStatus.PENDING,
                (id, status) -> p -> p.recordProviderStatusIfPending(id, status));
    }

    // --- Para las cuatro ---

    // Sin transacción no hay bloqueos (D.7): falla.
    @Test
    void withoutATransactionTheyFail() {
        long id = payment(PaymentStatus.PENDING);

        assertThatThrownBy(() -> payments.markPaidIf(id, PaymentStatus.PENDING, APPROVED, NOW))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> payments.closeIfPending(id, EXPIRED, NOW))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> payments.markRefundedIfPaid(id, REFUNDED))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> payments.recordProviderStatusIfPending(id, UNCHANGED))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(row(id).status()).isEqualTo("PENDING");
    }

    // Cada sentencia cambia solo el pago pedido: otro pago en el mismo estado queda intacto. Sin esto, una sentencia
    // a la que le faltara el id cambiaría todos los pagos de la tienda en ese estado (revisión del 2026-11-22).
    @Test
    void markingPaidLeavesOtherPaymentsAlone() {
        assertNeighbourUntouched(PaymentStatus.PENDING,
                (id, status) -> p -> p.markPaidIf(id, PaymentStatus.PENDING, status, NOW), APPROVED);
    }

    @Test
    void closingLeavesOtherPaymentsAlone() {
        assertNeighbourUntouched(PaymentStatus.PENDING, (id, status) -> p -> p.closeIfPending(id, status, NOW),
                EXPIRED);
    }

    @Test
    void refundingLeavesOtherPaymentsAlone() {
        assertNeighbourUntouched(PaymentStatus.PAID, (id, status) -> p -> p.markRefundedIfPaid(id, status),
                REFUNDED);
    }

    @Test
    void savingTheProviderStatusLeavesOtherPaymentsAlone() {
        assertNeighbourUntouched(PaymentStatus.PENDING,
                (id, status) -> p -> p.recordProviderStatusIfPending(id, status), UNCHANGED);
    }

    private void assertNeighbourUntouched(PaymentStatus state, Operation operation, GatewayStatus status) {
        long target = payment(state);
        long neighbour = payment(state);
        Row neighbourBefore = row(neighbour);

        assertThat(changed(operation.on(target, status))).isTrue();

        assertThat(row(target)).isNotEqualTo(neighbourBefore);
        assertThat(row(neighbour)).isEqualTo(neighbourBefore);
    }

    // Después del cambio, el bloqueo de la tanda 1 ve el estado nuevo dentro de la misma transacción.
    @Test
    void theLockSeesTheChangeInsideTheSameTransaction() {
        long id = payment(PaymentStatus.PENDING);

        PaymentStatus seen = inTransaction(p -> {
            p.findByIdForUpdate(id, Duration.ofSeconds(5)).orElseThrow();
            p.markPaidIf(id, PaymentStatus.PENDING, APPROVED, NOW);
            return p.findByIdForUpdate(id, Duration.ofSeconds(5)).orElseThrow().status();
        });

        assertThat(seen).isEqualTo(PaymentStatus.PAID);
    }

    // Cada resultado que no está en `accepted` se rechaza antes de tocar la base, sobre todo UNRECOGNIZED.
    // La fila se lee DENTRO de la misma transacción, después del error y antes de deshacerla: una escritura sin
    // confirmar se vería ahí. Mirar solo después no basta, porque deshacer la transacción la borraría (revisión del
    // 2026-11-22). Quien llama recibe el error envuelto por Spring; la causa es IllegalArgumentException.
    private void assertRejectsAllBut(Set<Outcome> accepted, PaymentStatus state,
                                     Operation operation) {
        EnumSet<Outcome> tried = EnumSet.noneOf(Outcome.class);
        for (GatewayStatus status : EVERY_OUTCOME) {
            tried.add(status.outcome());
            if (accepted.contains(status.outcome())) {
                continue;
            }
            long id = payment(state);
            Row before = row(id);
            AtomicReference<RuntimeException> error = new AtomicReference<>();
            AtomicReference<Row> seenInside = new AtomicReference<>();

            transactions.executeWithoutResult(tx -> {
                try {
                    operation.on(id, status).apply(payments);
                } catch (RuntimeException ex) {
                    error.set(ex);
                }
                seenInside.set(row(id));
                tx.setRollbackOnly();
            });

            assertThat(error.get()).as("resultado %s", status.outcome())
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage("Esta operación no acepta un resultado " + status.outcome());
            assertThat(seenInside.get()).as("dentro de la transacción, resultado %s", status.outcome())
                    .isEqualTo(before);
            assertThat(row(id)).as("resultado %s", status.outcome()).isEqualTo(before);
        }
        assertThat(tried).as("se probaron todos los resultados").isEqualTo(EnumSet.allOf(Outcome.class));
    }

    @FunctionalInterface
    interface Operation {
        Function<PaymentRepositoryPort, Boolean> on(long paymentId, GatewayStatus status);
    }
}
