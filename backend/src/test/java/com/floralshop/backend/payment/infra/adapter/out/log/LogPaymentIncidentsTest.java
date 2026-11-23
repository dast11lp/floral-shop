package com.floralshop.backend.payment.infra.adapter.out.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.floralshop.backend.ordering.application.service.OrderPaymentOutcomeService.ApprovalOutcome;
import com.floralshop.backend.payment.application.port.out.CancelResult;
import com.floralshop.backend.payment.application.port.out.GatewayStatus;
import com.floralshop.backend.payment.application.port.out.GatewayStatus.Outcome;
import com.floralshop.backend.payment.domain.model.PaymentStatus;

// Los errores operativos de los pagos, leídos del log real (ADR 0016, F, "El paso 3", decisión 1; tanda 3).
// Cada caso: el nivel, la marca de alerta, el pedido, el pago y el cobro. Los valores de fuera, recortados y
// escapados. Y nunca lanza, aunque falte un dato.
class LogPaymentIncidentsTest {

    private static final UUID ORDER = UUID.fromString("4f1c9a2e-0000-4000-8000-00000000b7d1");
    private static final long PAYMENT = 123;
    private static final String REFERENCE = "ORDTST01ABC";

    private final LogPaymentIncidents incidents = new LogPaymentIncidents();
    private final Logger logger = (Logger) LoggerFactory.getLogger(LogPaymentIncidents.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private ILoggingEvent only() {
        assertThat(logs.list).hasSize(1);
        return logs.list.get(0);
    }

    private void assertLine(Level level, String prefix, String... parts) {
        ILoggingEvent event = only();
        assertThat(event.getLevel()).isEqualTo(level);
        assertThat(event.getFormattedMessage()).startsWith(prefix).contains(parts).doesNotContain("\n", "\r");
    }

    @Test
    void anInconsistentOrderIsAnErrorWithoutAlert() {
        incidents.orderSlotInconsistent(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo: ", "el pedido " + ORDER + " está", "pago 123 (cobro " + REFERENCE + ")",
                "se reintentará", "D.10", "no_slot_since");
    }

    @Test
    void aPaymentOnACancelledOrderIsAnAlert() {
        incidents.paidOnCancelledOrder(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "pago 123 (cobro " + REFERENCE + ") del pedido " + ORDER, "A.21", "cancelado");
    }

    @Test
    void aSecondApprovedPaymentIsAnAlert() {
        incidents.secondPaymentApproved(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "pago 123 (cobro " + REFERENCE + ") del pedido " + ORDER, "A.22", "cobro doble");
    }

    @Test
    void severalApprovedTransactionsAreAnAlert() {
        incidents.severalApprovedTransactions(ORDER, PAYMENT, REFERENCE);

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "cobro " + REFERENCE + " del pago 123 (pedido " + ORDER + ")", "A.22");
    }

    @Test
    void anUnexpectedStatusIsAnAlertWithWhatArrived() {
        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, REFERENCE, PaymentStatus.PAID,
                GatewayStatus.unrecognized("processed", "partially_refunded"));

        assertLine(Level.ERROR, "Error operativo [alerta]: ",
                "cobro " + REFERENCE + " del pago 123 (pedido " + ORDER + ")", "pago PAID",
                "UNRECOGNIZED", "estado: processed", "detalle: partially_refunded");
    }

    // Lo que trae la pasarela con un resultado no reconocido llega sin comprobar: se escribe recortado y escapado.
    @Test
    void whatArrivedIsClippedAndEscaped() {
        String longDetail = "linea1\nlinea2" + "x".repeat(300);

        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, "ORD\r\nfalso", PaymentStatus.PENDING,
                GatewayStatus.unrecognized("x\u0000y", longDetail));

        assertLine(Level.ERROR, "Error operativo [alerta]: ", "ORD\\r\\nfalso", "x\\u0000y", "linea1\\nlinea2",
                "largo real: 313 caracteres");
    }

    // A.21: queda escrito cómo estaba el pago, porque resolved_at pasa a la hora de la aprobación.
    @Test
    void aLateApprovalIsAWarningWithThePreviousState() {
        incidents.lateApproval(ORDER, PAYMENT, REFERENCE, PaymentStatus.EXPIRED, ApprovalOutcome.CONFIRMED);

        assertLine(Level.WARN, "Aprobación tardía (ADR 0016, A.21): ",
                "pago 123 del pedido " + ORDER + " (cobro " + REFERENCE + ")",
                "estaba EXPIRED", "pasó a PAID", "quedó CONFIRMED");
    }

    // Cada resultado del pedido se describe; ninguno sale vacío ni rompe la línea.
    @ParameterizedTest
    @EnumSource(ApprovalOutcome.class)
    void everyOrderOutcomeIsDescribed(ApprovalOutcome outcome) {
        incidents.lateApproval(ORDER, PAYMENT, REFERENCE, PaymentStatus.CANCELLED, outcome);

        assertThat(only().getFormattedMessage()).contains("el pedido: ").doesNotContain("null");
    }

    // Una cancelación que salió bien, o que encontró el cobro ya cerrado, no es un error.
    @ParameterizedTest
    @EnumSource(value = CancelResult.Outcome.class, names = {"CANCELLED", "ALREADY_CLOSED"})
    void aCancellationThatWorkedIsInfo(CancelResult.Outcome outcome) {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(outcome, "cancel-" + ORDER + "-124-abc", 200, List.of()));

        assertLine(Level.INFO, "Cancelación del otro intento (pedida por: A.21, al aprobarse otro intento): ",
                "pedido " + ORDER + ", pago 124, cobro ORDTST02DEF, llave cancel-" + ORDER + "-124-abc: "
                        + outcome.name() + " (HTTP 200)");
    }

    // Si no se confirmó, es un error operativo, con el HTTP y los códigos (que ya llegan escapados).
    @ParameterizedTest
    @EnumSource(value = CancelResult.Outcome.class, names = {"NOT_CANCELLABLE", "UNCONFIRMED"})
    void aCancellationThatDidNotWorkIsAnError(CancelResult.Outcome outcome) {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(outcome, "cancel-key", 409, List.of("order_already_processed")));

        assertLine(Level.ERROR, "Error operativo: ",
                "pedido " + ORDER + ", pago 124, cobro ORDTST02DEF, llave cancel-key: " + outcome.name()
                        + " (HTTP 409, códigos [order_already_processed])");
    }

    @Test
    void aCancellationWithoutAnswerSaysSo() {
        incidents.otherAttemptCancellation(ORDER, 124, "ORDTST02DEF",
                new CancelResult(CancelResult.Outcome.UNCONFIRMED, "cancel-key", null, List.of()));

        assertLine(Level.ERROR, "Error operativo: ", "UNCONFIRMED", "sin respuesta");
    }

    @Test
    void anAttemptWithoutReferenceCannotBeCancelled() {
        incidents.otherAttemptCannotBeCancelled(ORDER, 124);

        assertLine(Level.ERROR, "Error operativo: ",
                "el pedido " + ORDER + " tiene otro intento abierto, el pago 124, sin referencia");
    }

    // En TODOS los casos la referencia del cobro pasa por LogSafe: una con saltos de línea no parte la línea del log
    // ni inventa una línea falsa.
    @Test
    void everyMethodEscapesTheReference() {
        String reference = "ORD\r\nError operativo: falso";

        incidents.orderSlotInconsistent(ORDER, PAYMENT, reference);
        incidents.paidOnCancelledOrder(ORDER, PAYMENT, reference);
        incidents.secondPaymentApproved(ORDER, PAYMENT, reference);
        incidents.severalApprovedTransactions(ORDER, PAYMENT, reference);
        incidents.unexpectedGatewayStatus(ORDER, PAYMENT, reference, PaymentStatus.PENDING,
                GatewayStatus.of(Outcome.REFUNDED, "refunded", "refunded"));
        incidents.lateApproval(ORDER, PAYMENT, reference, PaymentStatus.FAILED, ApprovalOutcome.CONFIRMED);
        incidents.otherAttemptCancellation(ORDER, PAYMENT, reference,
                new CancelResult(CancelResult.Outcome.CANCELLED, "cancel-key", 200, List.of()));
        incidents.otherAttemptCancellation(ORDER, PAYMENT, reference,
                new CancelResult(CancelResult.Outcome.UNCONFIRMED, "cancel-key", null, List.of()));

        assertThat(logs.list).hasSize(8).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("ORD\\r\\nError operativo: falso").doesNotContain("\n", "\r"));
    }

    // Se llama después de guardar: aunque falte un dato, escribe la línea y no lanza.
    @Test
    void aMissingValueNeverThrows() {
        assertThatCode(() -> {
            incidents.orderSlotInconsistent(null, PAYMENT, null);
            incidents.paidOnCancelledOrder(null, PAYMENT, null);
            incidents.secondPaymentApproved(null, PAYMENT, null);
            incidents.severalApprovedTransactions(null, PAYMENT, null);
            incidents.unexpectedGatewayStatus(null, PAYMENT, null, null, null);
            incidents.lateApproval(null, PAYMENT, null, null, null);
            incidents.otherAttemptCancellation(null, PAYMENT, null, null);
            incidents.otherAttemptCannotBeCancelled(null, PAYMENT);
        }).doesNotThrowAnyException();

        assertThat(logs.list).hasSize(8);
        assertThat(logs.list).allSatisfy(event -> assertThat(event.getFormattedMessage()).contains("123"));
    }
}
